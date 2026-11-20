import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import '../common/ui/ss.dart';
import 'work_controller.dart';

// 작업자 화면의 바닥 시트(시안 v8 sheetHtml의 작업자 몫, 2026-11-17).
//
// - 내 데이터는 어디에 있나요?(privacy): 14단계 개인정보 화면. 보존 기간과 '서버로 보냄' 목록은 동의서(V10)와 guide.md 표대로다.
// - 수집 동의 관리·철회 확인(consentManage, withdrawConfirm): 14단계 2차 동의 철회. 지울 테이블을 13단계 담당과 정하는 중이라
//   철회 버튼은 화면만 있고 실제 철회는 아직 하지 않는다(누르면 준비 중 안내).
// - 기준선 학습(baseline): 13단계. 판정 가능한 휴식 수는 네이티브 분석기가 센 값이다(상태 엔진 상태의 `analysis`).

/// 기준선 학습에 필요한 판정 가능한 휴식 수. 네이티브 분석기가 보낸 값(`RecoverySettings.learningRests`)을 쓰고, 아직 모르면
/// 임시 12번(2026-11-16 팀 결정)이다.
int get baselineLearnRests => WorkController.instance.state.learningRests ?? 12;

/// 기준선 학습 중인지. 판정 가능한 휴식이 다 쌓이고 개인 기준선까지 학습해야 끝난다(PR #132 리뷰: 휴식 수만 보면 기준선 학습이
/// 실패해도 '완료'로 보였다).
bool baselineLearning() => !WorkController.instance.state.baselineReady;

/// 판정 가능한 휴식 수. 네이티브 분석기(13단계 `AnalysisRunner`)가 센 값을 상태 엔진 상태로 받는다. 아직 모르면 0이다.
int baselineRestCount() => WorkController.instance.state.learnedRests ?? 0;

/// '내 데이터는 어디에 있나요?' 시트. [consentText]는 '11월 3일 동의함'처럼 지금 동의 상태다.
Future<void> showPrivacySheet(BuildContext context, {required String consentText}) {
  return showSsSheet<void>(
    context,
    title: '내 데이터는 어디에 있나요?',
    builder: (sheet) => Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const SizedBox(height: 4),
        SsCard(flat: true, padding: const EdgeInsets.symmetric(horizontal: 16), child: SsKv('수집 동의', consentText)),
        const _SheetSection(pill: SsPill('이 폰에만', tone: SsTone.ok), text: '서버로 보내지 않아요'),
        const SsCard(
          flat: true,
          padding: EdgeInsets.symmetric(horizontal: 16),
          child: SsKvList([
            SsKv('심박·박동 간격·맥파 원본·피부 온도·움직임', '3일 뒤 자동 삭제'),
            SsKv('1분 요약·개인 기준선·판정 근거·근무·휴게 시각', '철회·앱 삭제·과제 종료 때 삭제'),
            SsKv('근무 시작 설문 답변·반응 검사 결과', '철회·앱 삭제·과제 종료 때 삭제'),
          ]),
        ),
        const _SheetSection(pill: SsPill('서버로 보냄', tone: SsTone.brand), text: '관리자가 볼 수 있어요'),
        const SsCard(
          flat: true,
          padding: EdgeInsets.symmetric(horizontal: 16),
          child: SsKvList([
            SsKv('상태(정상/경고)와 알림 사유', ''),
            SsKv('근무 단계, 근무 기록(구역·시작·종료·휴게 합계)', ''),
            SsKv('워치 착용·배터리·충전, 마지막으로 받은 시각', ''),
            SsKv('알림 기록(발생·확인·처리 시각, 처리 결과·메모)', ''),
            SsKv('SOS를 누른 때의 위치(위도·경도)', ''),
            SsKv('계정 정보(이름·사번·아이디·전화번호·출생연도)', ''),
            SsKv('등록한 워치 식별값, 알림용 기기 토큰', ''),
          ]),
        ),
        Text(
          '서버로 보낸 정보는 과제가 끝나면(최종 시연 뒤) 모두 지워요. 심박 같은 측정값은 이 폰을 떠나지 않아요. '
          "'CSV 내보내기'를 누를 때만 이 폰의 Download 폴더에 파일로 저장돼요.",
          style: AppTextStyles.caption,
        ),
        const SizedBox(height: 20),
        SsButton(
          '수집 동의 관리',
          kind: SsButtonKind.line,
          onPressed: () {
            Navigator.of(sheet).pop();
            showConsentManageSheet(context, consentText: consentText);
          },
        ),
        const SizedBox(height: 10),
        SsButton('알겠어요', onPressed: () => Navigator.of(sheet).pop()),
      ],
    ),
  );
}

/// '수집 동의 관리' 시트. 철회는 14단계 2차에서 연결한다.
Future<void> showConsentManageSheet(BuildContext context, {required String consentText}) {
  return showSsSheet<void>(
    context,
    title: '수집 동의 관리',
    builder: (sheet) => Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text('개인정보·민감정보 수집 동의를 확인하고 철회할 수 있어요.', style: AppTextStyles.caption),
        const SizedBox(height: 16),
        SsCard(flat: true, padding: const EdgeInsets.symmetric(horizontal: 16), child: SsKv('동의 상태', consentText)),
        Padding(
          padding: EdgeInsets.fromLTRB(4, 2, 0, 14),
          child: Text(
            '• 철회하면 생체정보 수집과 안전 모니터링을 중단해요.\n'
            '• 이 폰의 건강 설문·반응 검사·개인 기준 기록을 삭제해요.\n'
            '• 다시 동의하기 전에는 근무를 시작할 수 없어요.\n'
            '• 근무 중에는 근무를 종료한 뒤 철회해요.',
            style: TextStyle(fontSize: 14, height: 1.8, color: AppColors.sub),
          ),
        ),
        SsButton(
          '동의 철회',
          kind: SsButtonKind.withdraw,
          // 14단계 2차(동의 철회): 지울 폰 테이블을 13단계 담당과 정한 뒤 연결한다(2026-11-17).
          onPressed: () => ssToast(sheet, '동의 철회는 준비 중이에요. 철회가 필요하면 관리자에게 알려 주세요.'),
        ),
        const SizedBox(height: 10),
        SsButton('닫기', kind: SsButtonKind.ghost, onPressed: () => Navigator.of(sheet).pop()),
      ],
    ),
  );
}

/// 기준선 학습 시트(시안 baseline). 판정 가능한 휴식 수와 학습 단계.
Future<void> showBaselineSheet(BuildContext context) {
  final count = baselineRestCount();
  final learning = baselineLearning();
  return showSsSheet<void>(
    context,
    title: '쓸수록 나에게 맞춰져요',
    builder: (sheet) => Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text(
          '판정할 수 있는 휴식이 $baselineLearnRests번 쌓이면 내 몸 기준으로 회복을 판정해요. 그전(학습 중)에는 회복 판정을 '
          '기록만 하고, 최소 안전선·맥박 신호 소실·SOS·기기 상태만 알려요.',
          style: AppTextStyles.caption,
        ),
        const SizedBox(height: 16),
        SsCard(
          flat: true,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(learning ? '기준선 학습 중' : '학습 끝',
                        style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: AppColors.ink)),
                  ),
                  Text('${count.clamp(0, baselineLearnRests)} / $baselineLearnRests번',
                      style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: AppColors.brand)),
                ],
              ),
              const SizedBox(height: 10),
              ClipRRect(
                borderRadius: BorderRadius.circular(6),
                child: LinearProgressIndicator(
                  value: (count / baselineLearnRests).clamp(0.0, 1.0),
                  minHeight: 12,
                  color: AppColors.brand,
                  backgroundColor: AppColors.line,
                ),
              ),
              const SizedBox(height: 6),
              SsSteps(
                labels: ['시작\n0번', '절반\n${baselineLearnRests ~/ 2}번', '학습 끝\n$baselineLearnRests번'],
                reached: count >= baselineLearnRests ? 2 : (count >= baselineLearnRests / 2 ? 1 : 0),
              ),
            ],
          ),
        ),
        Text(
          '휴식 미확인·신호 보류·부하 미달인 휴식은 세지 않고, 기본 안전 감시 알림이 난 날의 휴식도 빼요. '
          '$baselineLearnRests번은 임시 값이에요.',
          style: AppTextStyles.caption,
        ),
        const SizedBox(height: 16),
        SsButton('확인', onPressed: () => Navigator.of(sheet).pop()),
      ],
    ),
  );
}

/// 시트 안 단락 머리(.sec + 알약).
class _SheetSection extends StatelessWidget {
  const _SheetSection({required this.pill, required this.text});

  final Widget pill;
  final String text;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 6, 4, 8),
      child: Row(children: [pill, const SizedBox(width: 6), Text(text, style: AppTextStyles.section)]),
    );
  }
}
