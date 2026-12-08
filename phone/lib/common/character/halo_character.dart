import 'package:flutter/foundation.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';

// 작업자 캐릭터(2026-12-07). '내 기록' 휴식 줄의 캐릭터 칸에 고른 캐릭터가 회복 상태별 모습으로 나온다.
// 고른 값은 이 폰에만 저장하고 서버로 보내지 않는다(폰마다 다를 수 있다). 고르지 않았으면 새싹이다.
// 그림은 assets/characters/<이름>/<상태>.png(192px 정사각형, 원 바탕과 상태 배지가 그림에 들어 있음).

/// 고를 수 있는 캐릭터. [name]이 그림 폴더 이름이자 저장 값이다.
enum HaloCharacter {
  sprout('새싹이'),
  chick('흰 병아리'),
  puppy('파란 강아지'),
  bear('보라 곰'),
  cat('크림 고양이');

  const HaloCharacter(this.label);

  /// 화면에 보이는 이름.
  final String label;

  /// 고르지 않았거나 저장 값을 모를 때.
  static const fallback = HaloCharacter.sprout;

  /// 저장 값 → 캐릭터. 모르는 값이면 [fallback].
  static HaloCharacter parse(String? value) =>
      HaloCharacter.values.firstWhere((c) => c.name == value, orElse: () => fallback);
}

/// 캐릭터 그림의 상태(파일 이름).
enum CharacterMood { ok, slow, hold, learning }

/// [character]의 [mood] 그림 경로.
String characterAsset(HaloCharacter character, CharacterMood mood) => 'assets/characters/${character.name}/${mood.name}.png';

/// 이 폰에서 고른 캐릭터. 앱 시작 때 [load]로 읽고, [choose]로 바꾸면 듣는 화면이 다시 그린다.
class CharacterStore extends ValueNotifier<HaloCharacter> {
  CharacterStore._() : super(HaloCharacter.fallback);

  /// 앱 전체에서 하나만 쓰는 인스턴스.
  static final CharacterStore instance = CharacterStore._();

  // 앱의 FlutterSecureStorage는 모두 같은 기본 옵션을 쓴다(AuthService 주석).
  static const _storage = FlutterSecureStorage();
  static const _key = 'halo_character';

  // [load]가 끝나기 전에 [choose]가 불렸는지. 그러면 늦게 끝난 [load]가 고른 값을 예전 저장 값으로 덮지 않는다(PR #266 리뷰).
  bool _chosen = false;

  /// 저장된 값을 읽는다. 기기에 따라 저장소 읽기가 멈출 수 있어 시간 제한을 두고, 실패하면 새싹이 그대로다.
  Future<void> load() async {
    try {
      final saved = await _storage.read(key: _key).timeout(const Duration(seconds: 5));
      if (!_chosen) value = HaloCharacter.parse(saved);
    } catch (_) {
      // 기본값 유지.
    }
  }

  /// 캐릭터를 바꾸고 저장한다. 저장에 실패해도 이번 실행 동안은 바뀐 캐릭터가 보인다.
  Future<void> choose(HaloCharacter character) async {
    _chosen = true;
    value = character;
    try {
      await _storage.write(key: _key, value: character.name).timeout(const Duration(seconds: 5));
    } catch (_) {
      // 다음 실행에서 예전 값이 보일 수 있다.
    }
  }
}
