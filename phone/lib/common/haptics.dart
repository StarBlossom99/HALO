import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'watch/watch_link.dart';

/// 짧은 진동(9단계 SOS 버튼, 예전 앱 `utils/haptics.dart`를 옮김).
///
/// Flutter `HapticFeedback`은 많은 기기에서 '터치 진동' 설정이 꺼져 있으면 아무것도 하지 않는다(예전 앱 시험 폰에서 확인).
/// 그래서 예전 앱처럼 진동 서비스를 직접 부르되, `vibration` 패키지를 더하지 않고 네이티브 채널(`vibrate`)을 쓴다.
class Haptics {
  Haptics._();

  /// 누르기 시작할 때의 가벼운 진동.
  static Future<void> light() => _vibrate(ms: 20, amplitude: 90);

  /// SOS를 보냈을 때의 강한 진동.
  static Future<void> heavy() => _vibrate(ms: 80, amplitude: 255);

  static Future<void> _vibrate({required int ms, required int amplitude}) async {
    try {
      await WatchLink.instance.vibrate(ms: ms, amplitude: amplitude);
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트에서는 진동 없이 넘어간다.
    } on PlatformException catch (e) {
      debugPrint('진동 실패: $e');
    }
  }
}
