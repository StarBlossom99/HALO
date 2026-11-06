import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/worker/worker_status_tab.dart';
import 'package:safe_shift/worker/worker_vitals_controller.dart';

// 네이티브 값을 읽는 방법과 카드 표시 규칙을 검사한다. 특히 EDA 미지원 기기는 '-'만 보여야 한다.
void main() {
  final now = DateTime(2026, 11, 6, 9, 0, 0);
  final recent = now.subtract(const Duration(seconds: 5));

  /// [overrides]를 덮어쓴 네이티브 최신값을 읽는다.
  WorkerVitals vitalsOf(Map<Object?, Object?> overrides) {
    return WorkerVitals.fromMap({'lastReceivedAt': recent.millisecondsSinceEpoch, 'worn': true, ...overrides});
  }

  group('네이티브 값 읽기', () {
    test('측정 시각이 있어야 신호로 읽는다', () {
      final vitals = vitalsOf({'hr': 80.0, 'hrAt': recent.millisecondsSinceEpoch, 'hrValid': true, 'temperature': 33.5});

      expect(vitals.hr?.value, 80);
      expect(vitals.hr?.measuredAt, recent);
      expect(vitals.temperature, isNull);
    });

    test('유효한 값을 받은 적 없는 무효 표본은 신호 약함으로 읽는다', () {
      final vitals = vitalsOf({'hrAt': recent.millisecondsSinceEpoch, 'hrValid': false});

      expect(readingCard(vitals.hr, unit: 'bpm', decimals: 0).detail, '신호 약함');
    });

    test('빈 값은 아직 받지 못한 상태다', () {
      final vitals = WorkerVitals.fromMap({});

      expect(vitals.hr, isNull);
      expect(vitals.edaSupported, isNull);
      expect(vitals.lastReceivedAt, isNull);
    });
  });

  group('연결 상태', () {
    test('아무것도 받지 못했으면 수신 대기 중이다', () {
      expect(problemOf(const WorkerVitals(), now), '수신 대기 중');
    });

    test('측정 휴식 15초로는 끊김이 되지 않고 60초를 넘으면 끊김이다', () {
      WorkerVitals receivedAgo(int seconds) =>
          WorkerVitals(worn: true, lastReceivedAt: now.subtract(Duration(seconds: seconds)));

      expect(problemOf(receivedAgo(15), now), isNull);
      expect(problemOf(receivedAgo(61), now), '연결 끊김');
    });

    test('벗으면 미착용이다', () {
      expect(problemOf(vitalsOf({'worn': false}), now), '미착용');
    });
  });

  group('심박 카드', () {
    final valid = VitalReading(value: 79.6, measuredAt: recent, valid: true);

    test('유효한 값은 반올림해 측정 시각과 함께 보여 준다', () {
      final card = readingCard(valid, unit: 'bpm', decimals: 0);

      expect(card.value, '80');
      expect(card.unit, 'bpm');
      expect(card.detail, '측정 08:59:55');
    });

    test('상태 코드가 무효면 값을 숨기고 신호 약함을 보여 준다', () {
      final card = readingCard(
        VitalReading(value: 0, measuredAt: recent, valid: false),
        unit: 'bpm',
        decimals: 0,
      );

      expect(card.value, noValueText);
      expect(card.detail, '신호 약함');
      expect(card.warning, isTrue);
    });

    test('연결 문제가 있으면 마지막 값 대신 사유를 보여 준다', () {
      final card = readingCard(valid, unit: 'bpm', decimals: 0, problem: '연결 끊김');

      expect(card.value, noValueText);
      expect(card.detail, '연결 끊김');
    });
  });

  group('EDA 카드', () {
    test('미지원 기기는 연결 상태와 상관없이 - 만 보여 준다', () {
      for (final problem in [null, '연결 끊김']) {
        final card = edaCard(vitalsOf({'edaSupported': false}), problem);

        expect(card.value, '-');
        expect(card.detail, isEmpty);
        expect(card.warning, isFalse);
      }
    });

    test('지원 여부를 모르면 확인 중이다', () {
      expect(edaCard(vitalsOf({}), null).detail, '확인 중');
    });

    test('지원하지만 값이 없으면 측정 전이다', () {
      expect(edaCard(vitalsOf({'edaSupported': true}), null).detail, '측정 전');
    });

    test('값이 들어오면 지원 여부를 몰라도 보여 준다', () {
      final card = edaCard(
        vitalsOf({'eda': 1.234, 'edaAt': recent.millisecondsSinceEpoch, 'edaValid': true}),
        null,
      );

      expect(card.value, '1.23');
      expect(card.unit, 'µS');
    });
  });
}
