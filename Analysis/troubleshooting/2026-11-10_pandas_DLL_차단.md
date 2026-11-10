# 스마트 앱 컨트롤이 pandas DLL을 막아 분석 실행 실패

11-10 오전 계단 세트 분석을 돌리려는데 `import pandas`에서 멈췄다. 같은 날 09:05 자전거 분석 때는 같은 venv, 같은 파일로 문제없이 돌았다.

| 증상 | 원인 | 해결 | 재발 방지 |
| --- | --- | --- | --- |
| `ImportError: DLL load failed while importing timedeltas: 애플리케이션 제어 정책에서 이 파일을 차단했습니다.` Bash와 PowerShell 모두 같고, 다시 실행해도 같음 | Windows 11 스마트 앱 컨트롤(강제 모드, `HKLM:\SYSTEM\CurrentControlSet\Control\CI\Policy` `VerifiedAndReputablePolicyState = 1`)이 `.venv\...\pandas\_libs\tslibs\timedeltas.cp314-win_amd64.pyd`(pandas 3.1.1) 로드를 막음. CodeIntegrity 로그 이벤트 3077·3033. 파일 해시는 wheel `RECORD`와 같아 손상이 아님. 09:05에는 통과했다가 10:08부터 막힌 이유(클라우드 평판 판정이 바뀐 것으로 추정)는 확인하지 못함 | (우회) scratchpad에 임시 venv를 만들고 `requirements.txt`에서 pandas만 3.1.0으로 바꿔 설치 → 3.1.0의 같은 파일은 통과. 그 venv의 python으로 `analyze.py`를 실행. 프로젝트 `.venv`와 `requirements.txt`는 그대로 둠 | 분석 전에 `.\.venv\Scripts\python -c "import pandas"`가 되는지 먼저 본다. 막히면 같은 wheel을 다시 설치해도 파일이 같아 소용없다. 다른 패치 버전을 임시 venv에 깔아 돌린다. 스마트 앱 컨트롤 끄기는 PC 보안 설정이라 PC 주인이 정한다. 같은 일이 반복되면 `requirements.txt`의 pandas 고정 버전을 팀이 같이 바꾼다 |

## 확인한 방법

- `Get-WinEvent -LogName 'Microsoft-Windows-CodeIntegrity/Operational'`에서 python.exe가 timedeltas `.pyd`를 로드하려다 "did not meet the Enterprise signing level requirements or violated code integrity policy"로 막힌 기록(10:08:37, 10:08:43)
- 파일 SHA-256을 `pandas-3.1.1.dist-info/RECORD`의 값과 비교해 일치 확인
- 임시 venv(pandas 3.1.0)에서 `python -I -c "import pandas, pandas._libs.tslibs.timedeltas"` 통과. 처음에는 작업 폴더가 프로젝트 `site-packages`라 프로젝트 쪽 pandas를 불러와 실패한 것처럼 보였다. `-I`로 실행하고 작업 폴더를 옮겨야 정확히 확인된다
- 11-10 D1_1 4세트를 임시 venv로 분석해 현황판에 기입함. 3.1.0과 3.1.1은 패치 버전 하나 차이
- **같은 날 14:15 다시 해 보니 프로젝트 `.venv`(pandas 3.1.1)가 아무것도 바꾸지 않았는데 정상으로 불러와짐.** pandas·numpy·matplotlib·openpyxl·yaml 모두 통과. 막혔다 풀린 이유는 확인하지 못함(평판 판정이 다시 바뀐 것으로 추정). 일시적으로 막힐 수 있으니 분석 전 `import pandas` 확인은 계속한다

## 관련

- [README "환경"](../README.md), `requirements.txt` `pandas==3.1.1`
