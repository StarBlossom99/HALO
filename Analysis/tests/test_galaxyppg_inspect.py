"""GalaxyPPG 구조 확인(galaxyppg_inspect.py) 테스트. 데이터셋 없이 돈다."""
from __future__ import annotations

import pandas as pd

from galaxyppg_inspect import sessions


def _ev(rows):
    return pd.DataFrame(rows, columns=["timestamp", "session", "status"])


def test_sessions_pair_enter_with_next_exit():
    ses, issues = sessions(_ev([(1000, "baseline", "ENTER"), (4000, "baseline", "EXIt"),      # 대소문자 오타
                                (5000, "rest-1", "ENTER"), (7000, "rest-2", "EXIT"),          # 끝 이름이 다음 세션
                                (8000, "rest-2", "ENTER"), (9000, "rest-2", "EXIT")]))
    assert ses == {"baseline": (1000, 4000), "rest-1": (5000, 7000), "rest-2": (8000, 9000)}
    assert any("rest-1" in i for i in issues) and any("대소문자" in i for i in issues)


def test_sessions_clean_log_has_no_issues():
    ses, issues = sessions(_ev([(1, "walking", "ENTER"), (2, "walking", "EXIT")]))
    assert ses == {"walking": (1, 2)} and issues == []


def test_sessions_reports_open_last_session_and_orphan_exit():
    # PR #136 리뷰: 기록이 ENTER 로 끝나거나 짝 없는 EXIT 가 있으면 소리 없이 빠졌다
    ses, issues = sessions(_ev([(1, "walking", "EXIT"), (2, "walking", "ENTER"), (3, "walking", "EXIT"),
                                (4, "running", "ENTER")]))
    assert ses == {"walking": (2, 3)}
    assert "walking 시작 없이 끝만 있음" in issues and "running 끝 없음" in issues


def test_seated_valid_ratio_uses_beat_times():
    # PR #136 리뷰: rest 끝 5초 전 줄에 60초 묶음(앞 5박 상태 0, 뒤 55박 상태 −1) → 박동 시각으로 자르면 rest 안 5박만
    from galaxyppg_inspect import seated_valid_ratio
    t0 = 1_700_000_000_000
    hr = pd.DataFrame({"timestamp": [t0 + 55_000], "ibi": [str([1000] * 60)], "ibiStatus": [str([0] * 5 + [-1] * 55)]})
    ses = {"rest-1": (t0, t0 + 60_000)}
    assert seated_valid_ratio(hr, ses) == 1.0          # 줄 시각으로 자르면 60박 중 5박 = 8%
