"""개인 기준선 이상 탐지 초안 (13단계 분석기 설계용).

1분 구간 요약(window_features) → 활동 등급별 마할라노비스 거리 / Isolation Forest → 위험 방향·지속 조건.
폰 Kotlin 이식의 기준이다. 하루 시간표는 phone/android/app/src/main/kotlin/com/safeshift/app/DayPlan.kt 와 같고,
폰 분석기(1분 요약·판정)는 아직 없다.
"""
