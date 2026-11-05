# 개발 환경 준비

팀원이 처음 한 번 하는 설정이다. macOS와 Windows(PowerShell) 명령을 함께 적었다. 끝나면 [dev-flow.md](dev-flow.md)의 순서대로 개발을 시작한다.

## 1. 폴더 배치

빌드 설정이 저장소 바로 옆의 `signing/`과 `1.4.1/`을 찾는다. 상위 폴더 이름은 달라도 되지만, 세 폴더는 반드시 같은 폴더 안에 나란히 둔다.

```
Project_3/            (Windows 예: C:\project\)
  1.4.1/              Samsung Health Sensor SDK (각자 가진 사본)
  signing/            safeshift.jks, key.properties (팀 채널로 받음)
  safe_shift/         git 저장소
  app/                기존 P-Safety 앱 (참고용, 선택)
```

## 2. 필요한 프로그램

| 프로그램 | 버전 | 확인 명령 |
| --- | --- | --- |
| Git | 아무 버전 | `git --version` |
| JDK | **21** (팀 통일) | `java -version` |
| Flutter | Dart `^3.9.0`과 호환되는 버전 | `flutter --version` |
| Android Studio | 최신 | Android SDK와 adb 포함 |
| Docker Desktop | 최신 | `docker --version`, 서버 MySQL을 띄울 때 실행해 둔다 |

빌드는 **JDK 21에서만** 한다. 워치·폰 빌드의 Gradle 8.x는 JDK 25에서 돌지 않는다. Android Studio에 들어 있는 JDK(JBR)는 버전이 25일 수 있으므로, 그렇다면 JDK 21을 따로 설치해 쓰고 `JAVA_HOME`과 Android Studio의 **Gradle JDK**를 21로 맞춘다. `Unsupported class file major version 69` 같은 오류가 나면 JDK 25로 빌드하고 있다는 뜻이다.

### Windows: JDK 21 설정

1. 설치되어 있는지 찾는다.

    ```powershell
    $roots = @("C:\Program Files\Java", "C:\Program Files\Eclipse Adoptium", "C:\Program Files\Microsoft",
      "C:\Program Files\Zulu", "C:\Program Files\Amazon Corretto", "$env:USERPROFILE\.jdks",
      "C:\Program Files\Android\Android Studio\jbr") | Where-Object { Test-Path $_ }
    Get-ChildItem $roots -Recurse -Depth 3 -Filter java.exe -ErrorAction SilentlyContinue |
      Where-Object { $_.Directory.Name -eq "bin" } |
      ForEach-Object { [pscustomobject]@{ Version = (& $_.FullName -version 2>&1 | Select-Object -First 1).ToString(); JAVA_HOME = $_.Directory.Parent.FullName } } |
      Format-Table -AutoSize -Wrap
    ```

2. `"21.`로 시작하는 줄이 없으면 설치한다: `winget install --id EclipseAdoptium.Temurin.21.JDK -e`
3. 찾은 경로로 `JAVA_HOME`과 사용자 PATH를 바꾼다. 첫 줄의 경로를 1번 결과로 바꿔 한 번에 실행한다.

    ```powershell
    $jdk = "C:\Program Files\Eclipse Adoptium\jdk-21.0.5.11-hotspot"
    [Environment]::SetEnvironmentVariable("JAVA_HOME", $jdk, "User")
    $userPath = [Environment]::GetEnvironmentVariable("Path", "User") -split ";" |
      Where-Object { $_ -and $_ -notlike "*Android Studio\jbr\bin*" -and $_ -notlike "*\jdk*\bin*" -and $_ -notlike "*\.jdks\*" }
    [Environment]::SetEnvironmentVariable("Path", (($userPath + "$jdk\bin") -join ";"), "User")
    ```

4. **VS Code를 완전히 종료했다가 다시 열고** `java -version`과 `echo $env:JAVA_HOME`으로 확인한다. VS Code 터미널은 VS Code가 켜질 때의 환경 변수를 물려받으므로 터미널 탭만 새로 열면 바뀌지 않는다.
5. Android Studio도 Settings → Build, Execution, Deployment → Build Tools → Gradle → **Gradle JDK**를 `JAVA_HOME`으로 바꾼다.

`setx PATH ...`는 쓰지 않는다. PATH가 길면 뒷부분이 잘린다.

## 3. 저장소 받기

GitHub로 온 저장소 초대를 먼저 수락한다. 그다음 `signing/`, `1.4.1/`이 있는 폴더에서 clone한다.

```bash
git config --global user.name "홍길동"
git config --global user.email "github계정@example.com"

cd ~/SMART_AI/Project_3          # Windows: cd C:\project
git clone https://github.com/StarBlossom99/safe_shift.git
cd safe_shift
git remote -v                    # origin이 github.com/StarBlossom99/safe_shift.git이면 정상
```

## 4. 서명 키

폰 앱과 워치 앱은 같은 패키지명(`com.safeshift.app`)과 같은 키로 서명해야 서로 통신한다. 키는 팀 공용 하나다(2026-11-04 생성).

- 팀 채널로 `safeshift.jks`와 `key.properties`를 받아 `signing/`에 둔다. 저장소에는 절대 넣지 않는다.
- `key.properties` 형식은 다음과 같다. `storeFile`은 파일 이름만 적는다. 빌드 설정이 `signing/` 폴더를 기준으로 찾는다.

    ```properties
    storeFile=safeshift.jks
    storePassword=...
    keyAlias=safeshift
    keyPassword=...
    ```

- 받은 키가 팀 키와 같은지 SHA256 지문으로 확인한다. 값은 팀 채널에 공유된 것과 비교한다. 비밀번호를 물으면 `storePassword`를 입력한다. 파이프 필터 때문에 입력 안내가 안 보일 수 있으니 화면이 멈춘 것 같으면 그대로 비밀번호를 입력한다.

    ```bash
    # macOS
    keytool -list -v -keystore safeshift.jks -alias safeshift | grep SHA256
    ```

    ```powershell
    # Windows PowerShell
    keytool "-J-Duser.language=en" -list -v -keystore safeshift.jks -alias safeshift | Select-String SHA256
    ```

- Windows에서 위 옵션이 필요한 이유는 두 가지다. JDK의 한국어 출력에 버그가 있어 `-v`로 출력하면 `IllegalFormatConversionException`이 나므로 영어로 출력한다. 그리고 PowerShell은 `-`로 시작하는 인자를 점(`.`)에서 쪼개므로 따옴표로 감싼다. 이 버그는 확인 화면에만 있고 빌드 서명에는 영향이 없다.

## 5. 기기

- 작업자용 Galaxy 폰+워치, 관리자용 Galaxy 폰+워치. 1인 1워치이고 관리자 폰도 Android다.
- 폰: 개발자 옵션, USB 디버깅.
- 워치: 개발자 옵션, ADB 디버깅, 무선 디버깅. Health Platform 개발자 모드(설정에서 Health Platform 버전 정보를 여러 번 탭).
- 워치는 Galaxy Wearable 앱으로 각자의 폰에 미리 페어링해 둔다.

## 6. 작업 시작

- VS Code와 Claude Code는 `safe_shift/` 폴더를 열어서 쓴다. 그래야 Claude가 CLAUDE.md를 자동으로 읽는다.
- [README.md](../README.md) → [CONTRIBUTING.md](../CONTRIBUTING.md) → [dev-flow.md](dev-flow.md) 순서로 읽는다.
