"""개인 기준선 이상 탐지 초안 (13단계 분석기 설계용).

1분 구간 요약(window_features) → 활동 등급별 마할라노비스 거리 / Isolation Forest → 위험 방향·지속 조건.
폰 Kotlin 구현(phone/android/app/src/main/kotlin/com/safeshift/app/analysis/)과 같은 정의를 쓴다.
"""
