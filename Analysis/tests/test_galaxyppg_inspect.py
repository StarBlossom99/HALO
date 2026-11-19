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
