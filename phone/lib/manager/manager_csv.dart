import 'package:flutter/services.dart';

import '../common/auth/auth_service.dart';
import 'manager_api.dart';
import 'manager_widgets.dart';

// 관리자 CSV 저장(7단계). 서버에 CSV API를 따로 두지 않고, 목록 API를 기간으로 끝까지 받아 폰에서 CSV를 만든 뒤
// 네이티브가 `Download/`에 저장한다(docs/guide.md "서버 API" CSV 저장). 생체 수치는 서버에 없으므로 들어가지 않는다.
// 저장한 파일은 작업자 개인정보가 든 앱 밖 사본이라 팀 밖으로 보내지 않고 과제가 끝나면 지운다(운영 규칙, PR #41 리뷰).

/// 저장 화면에 한 줄로 보이는 운영 규칙.
const csvRetentionRule = '저장한 CSV에는 작업자 이름이 들어 있습니다. 팀 밖으로 보내지 말고, 과제가 끝나면 지워 주세요.';

// 한 번에 받는 개수. 서버 최대값과 같다.
const int _pageSize = 200;

const MethodChannel _channel = MethodChannel('com.safeshift.app/watch');

/// CSV 한 칸. 쉼표·따옴표·줄바꿈이 있으면 따옴표로 감싼다.
String _cell(Object? value) {
  final text = value?.toString() ?? '';
  if (text.contains(RegExp('[",\r\n]'))) return '"${text.replaceAll('"', '""')}"';
  return text;
}

/// 표를 CSV 글로 바꾼다. 엑셀이 한글을 UTF-8로 읽도록 BOM을 붙인다.
String _csv(List<String> header, Iterable<List<Object?>> rows) {
  final buffer = StringBuffer('﻿')..writeln(header.map(_cell).join(','));
  for (final row in rows) {
    buffer.writeln(row.map(_cell).join(','));
  }
  return buffer.toString();
}

/// 'yyyy-MM-dd HH:mm' (폰 시간대). 없으면 빈칸.
String _when(DateTime? time) => time == null ? '' : '${ymd(time)} ${hm(time)}';

/// 파일 이름. `HALO_<관리자 계정>_<종류>_<시작일>_<끝일>.csv`(폰 시간대, 작업자 측정값 CSV와 같은 `HALO_` 형식).
/// [to]는 끝 날 다음 날 0시라 하루 빼서 적는다. 계정명의 밑줄·공백과 파일 이름에 못 쓰는 글자는 뺀다.
String _fileName(String kind, DateTime from, DateTime to) {
  final account = (AuthService.instance.loginId ?? '').replaceAll(RegExp(r'[\\/:*?"<>|_\s]'), '');
  final end = to.subtract(const Duration(days: 1));
  return 'HALO_${account.isEmpty ? 'unknown' : account}_${kind}_${ymd(from)}_${ymd(end)}.csv';
}

/// [from] 이상 [to] 미만에 시작한 근무 기록을 모두 받아 CSV로 저장하고 저장 경로를 돌려준다. [zoneId]가 있으면 그 구역만이다.
Future<String> saveShiftsCsv({required DateTime from, required DateTime to, int? zoneId, int? userId}) async {
  final items = <ShiftItem>[];
  for (var page = 0;; page++) {
    final result = await ManagerApi.instance
        .shifts(from: from, to: to, zoneId: zoneId, userId: userId, page: page, size: _pageSize);
    items.addAll(result.items);
    if (!result.hasNext) break;
  }
  final text = _csv(
    ['작업자', '사번', '구역', '근무 시작', '근무 종료', '휴게(분)', '근무 시간(분, 휴게 포함)'],
    items.map((shift) => [
          shift.workerName,
          shift.employeeNo,
          shift.zoneName ?? '',
          _when(shift.startedAt),
          shift.endedAt == null ? '진행 중 또는 종료 미수신' : _when(shift.endedAt),
          shift.breakSeconds ~/ 60,
          shift.endedAt == null ? '' : shift.endedAt!.difference(shift.startedAt).inMinutes,
        ]),
  );
  return _save(_fileName('shifts', from, to), text);
}

/// [from] 이상 [to] 미만에 서버가 받은 알림과 처리 기록을 모두 받아 CSV로 저장하고 저장 경로를 돌려준다.
/// [userId]를 주면 그 작업자의 알림만 저장한다(시안 v8 근무 기록의 작업자 필터, 2026-11-17).
Future<String> saveAlertsCsv({required DateTime from, required DateTime to, int? userId}) async {
  final items = <AlertItem>[];
  int? cursor;
  do {
    final page =
        await ManagerApi.instance.alerts(from: from, to: to, cursor: cursor, size: _pageSize, userId: userId);
    items.addAll(page.items);
    cursor = page.nextCursor;
  } while (cursor != null);
  final text = _csv(
    ['알림 번호', '작업자', '사유', '구분', '발생(작업자 폰)', '수신(서버)', '처리 단계', '확인 시각', '확인자', '완료 시각', '완료자', '처리 결과', '처리 메모', '작업자 취소 시각', '위도', '경도'],
    items.map((alert) => [
          alert.id,
          alert.workerName,
          alert.message,
          alert.urgent ? '긴급' : '일반',
          _when(alert.occurredAt),
          _when(alert.receivedAt),
          alert.state.label,
          _when(alert.acknowledgedAt),
          alert.acknowledgedByName ?? '',
          _when(alert.resolvedAt),
          alert.resolvedByName ?? '',
          alert.resolution?.label ?? '',
          alert.note ?? '',
          // 9단계 SOS: 작업자 취소 시각과 누른 때의 위치(위도·경도, 소수 6자리).
          _when(alert.cancelledAt),
          alert.latitude?.toStringAsFixed(6) ?? '',
          alert.longitude?.toStringAsFixed(6) ?? '',
        ]),
  );
  return _save(_fileName('alerts', from, to), text);
}

/// 네이티브에 저장을 맡기고 `Download/파일명`을 돌려준다.
Future<String> _save(String fileName, String text) async {
  final path = await _channel.invokeMethod<String>('saveDownloadText', {'fileName': fileName, 'text': text});
  return path ?? 'Download/$fileName';
}
