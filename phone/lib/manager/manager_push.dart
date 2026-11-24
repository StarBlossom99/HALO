import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'manager_controller.dart';

/// 관리자 푸시(8단계)와 Flutter 화면을 잇는다. 알림 수신·표시·서버 보고는 네이티브(`AlertNotifier.kt`)가 앱이 꺼져 있어도 하고,
/// 여기서는 앱이 열려 있을 때의 일만 한다.
/// - 푸시를 받으면(`alertPushed`) 관리자 화면을 바로 다시 읽는다. 7단계의 15초 조회를 대신한다.
/// - 알림을 눌러 앱을 열면 그 알림 상세로 보낸다. 네이티브가 번호를 보관하고(`takeLaunchAlert`로 가져감), 관리자 화면이
///   떠 있으면 `alertOpened`로 바로, 아니면 관리자 화면이 뜰 때 연다.
/// - 관리자 화면이 뜰 때 알림 권한(Android 13+)을 요청한다. 권한이 없으면 진동·알림이 뜨지 않는다.
class ManagerPush {
  ManagerPush._();

  /// 앱 전체에서 하나만 쓰는 인스턴스.
  static final ManagerPush instance = ManagerPush._();

  /// 네이티브와 연결하는 채널. 이름은 `MainActivity.kt`의 `PUSH_CHANNEL`과 같아야 한다.
  static const MethodChannel _channel = MethodChannel('com.safeshift.app/push');

  // 알림 상세를 여는 함수. 관리자 화면이 [start]로 넣고 [stop]으로 뺀다.
  void Function(int alertId)? _onOpenAlert;

  /// 관리자 화면이 뜰 때 부른다. 알림 권한을 요청하고, 알림을 눌러 앱을 열었으면 그 알림을 연다.
  Future<void> start({required void Function(int alertId) onOpenAlert}) async {
    _onOpenAlert = onOpenAlert;
    _channel.setMethodCallHandler(_handle);
    try {
      final granted = await _channel.invokeMethod<bool>('requestNotificationPermission') ?? false;
      if (!granted) debugPrint('관리자 알림 권한이 없어 푸시 알림이 뜨지 않습니다');
      final launchAlertId = await _channel.invokeMethod<int>('takeLaunchAlert');
      if (launchAlertId != null) _onOpenAlert?.call(launchAlertId);
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트에서는 푸시 없이 화면만 그린다.
    }
  }

  /// 관리자가 알림 [alertId]를 확인하거나 대응 완료했다(SOS 2차). 네이티브가 울리던 SOS 알람을 멈추고 관리자 워치 화면을 닫는다.
  Future<void> alertHandled(int alertId) async {
    try {
      await _channel.invokeMethod<void>('alertHandled', {'alertId': alertId});
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트.
    } on PlatformException catch (e) {
      debugPrint('알람을 멈추지 못했습니다: ${e.message}');
    }
  }

  /// 이 폰에서 울린 SOS를 네이티브가 서버에 하나씩 물어, 더는 '확인 필요'가 아니면(다른 관리자가 먼저 처리했거나 작업자가
  /// 취소함) 알람을 멈추고 관리자 워치 화면도 닫게 한다(PR #139 리뷰). 관리자 화면이 알림을 새로 읽을 때 부른다.
  Future<void> checkRingingAlerts() async {
    try {
      await _channel.invokeMethod<void>('checkRingingAlerts');
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트.
    } on PlatformException catch (e) {
      debugPrint('열린 알림을 맞추지 못했습니다: ${e.message}');
    }
  }

  /// 관리자 화면이 사라질 때(로그아웃) 부른다. 다음 계정 화면에 앞 계정의 이동이 남지 않게 뺀다.
  void stop() {
    _onOpenAlert = null;
    _channel.setMethodCallHandler(null);
  }

  /// 네이티브가 보낸 푸시 이벤트를 처리한다.
  Future<void> _handle(MethodCall call) async {
    final alertId = (call.arguments as Map?)?['alertId'] as int?;
    switch (call.method) {
      case 'alertPushed':
        // 새 알림이 왔으니 현황·작업자·알림 목록을 바로 다시 읽는다.
        await ManagerController.instance.refresh();
      case 'alertOpened':
        // 네이티브가 보관한 번호를 가져가 연다. 관리자 화면이 아니라 이 처리기가 없을 때는 번호가 남아 다음 [start]에서 연다.
        final pending = await _channel.invokeMethod<int>('takeLaunchAlert');
        final open = pending ?? alertId;
        if (open != null) _onOpenAlert?.call(open);
    }
  }
}
