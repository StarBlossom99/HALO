"""13단계 분석기의 Python 버전 (step-plan 13단계, 2026-11-13 측정 사양). 폰 Kotlin 이식의 기준이다.

  schedule.py   하루 시간표 → 측정 모드(segment)·시간대 칸(slot) 구간. 폰 DayPlan.kt 와 같은 규칙
  features.py   원시 CSV → 1분 구간 요약(window_features)
  recovery.py   휴식 요약(recovery_events): 회복 지표·품질·13-A 판정·학습 기간
  baseline.py   13-B 개인 기준선 학습: 지표별 평소 값·칸별 δ, 부하 보정 β, 마할라노비스 Σ(휴식 1회 단위,
                회복 특징 3개의 잔차), 활동 등급별 Isolation Forest 3개(작업 중 감시, 혼자서는 알림 없음)
  monitor.py    상시 감시: 최소 안전선(180 − 나이 10분, 정지·가벼움 1분)·맥박 신호 소실. 후보 난 날은 학습에서 뺌
  measurement_poor.py  연속 품질 보류: 2번째 착용 안내, 3번째 MEASUREMENT_POOR, 판정 휴식·다시 착용 1분으로 닫음
  reference.py  직업군 기준값 계산과 검증 (지금은 판정에 쓰지 않음, 2026-11-16 결정)

판정의 메인은 회복 규칙이고, 개인 기준선이 생긴 뒤에는 마할라노비스·추세 규칙과 Isolation Forest '주의'(다음 휴식
기준 10%)를 더한다(baseline.judge_personal). schedule·features·recovery·baseline·monitor·measurement_poor 는 폰 Kotlin 으로 옮겼다
(quality·hr_fallback·reference 는 판정에 안 써서 옮기지 않음)
(phone/android/app/src/main/kotlin/com/safeshift/app/analysis/, 2026-11-20). 여기 정의를 바꾸면 ../kotlin_fixture.py 로
비교 기준값을 다시 만들고 Kotlin 테스트를 돌린다 (README "Kotlin 이식 비교").
"""
