import 'dart:io';

import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/character/halo_character.dart';
import 'package:safe_shift/worker/shift_detail_screen.dart';

// 작업자 캐릭터(2026-12-07): 저장 값 읽기, 휴식 갈래 → 그림 상태, 그림 파일·pubspec 등록.

void main() {
  test('a character chosen before load finishes is not overwritten by the saved value', () async {
    // PR #266 리뷰: 늦게 끝난 load()가 고른 값을 예전 저장 값으로 덮지 않는다.
    FlutterSecureStorage.setMockInitialValues({'halo_character': 'cat'});
    final store = CharacterStore.instance;
    final pending = store.load();
    await store.choose(HaloCharacter.bear);
    await pending;
    expect(store.value, HaloCharacter.bear);
    await store.load();
    expect(store.value, HaloCharacter.bear);
  });

  test('saved value parses, unknown or missing falls back to sprout', () {
    expect(HaloCharacter.parse('cat'), HaloCharacter.cat);
    expect(HaloCharacter.parse('bear'), HaloCharacter.bear);
    expect(HaloCharacter.parse(null), HaloCharacter.sprout);
    expect(HaloCharacter.parse('dragon'), HaloCharacter.sprout);
    expect(HaloCharacter.fallback, HaloCharacter.sprout);
  });

  test('rest kinds map to character moods', () {
    expect(restMood(RestKind.ok), CharacterMood.ok);
    expect(restMood(RestKind.slow), CharacterMood.slow);
    expect(restMood(RestKind.notJudged), CharacterMood.hold);
    expect(restMood(RestKind.learning), CharacterMood.learning);
    expect(characterAsset(HaloCharacter.sprout, CharacterMood.slow), 'assets/characters/sprout/slow.png');
  });

  test('every character has all four mood pictures and its folder is in pubspec', () {
    // flutter test는 phone/에서 돈다. 폴더를 pubspec에 적지 않으면 그림이 APK에 들어가지 않는다(하위 폴더는 자동으로 안 들어감).
    final pubspec = File('pubspec.yaml').readAsStringSync();
    for (final c in HaloCharacter.values) {
      expect(pubspec.contains('- assets/characters/${c.name}/'), isTrue, reason: '${c.name} 폴더가 pubspec에 없음');
      for (final m in CharacterMood.values) {
        expect(File(characterAsset(c, m)).existsSync(), isTrue, reason: '${characterAsset(c, m)} 없음');
      }
    }
  });
}
