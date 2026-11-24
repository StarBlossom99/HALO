# 개발 환경 준비

팀원이 처음 한 번 하는 설정이다. macOS와 Windows(PowerShell) 명령을 함께 적었다. 끝나면 [dev-flow.md](dev-flow.md)의 순서대로 개발을 시작한다.

## 1. 폴더 배치

빌드 설정이 저장소 바로 옆의 `signing/`과 `1.4.1/`을 찾는다. 상위 폴더 이름은 달라도 되지만, 세 폴더는 반드시 같은 폴더 안에 나란히 둔다.

```
Project_3/            (Windows 예: C:\project\)
  1.4.1/              Samsung Health Sensor SDK (각자 가진 사본)
  signing/            safeshift.jks, key.properties (팀 채널로 받음)
  safe_shift_secret/  Firebase 서비스 계정 키 (팀 채널로 받음, 8단계부터 서버 FCM 발송용)
  safe_shift/         git 저장소
  app/                기존 P-Safety 앱 (참고용, 선택)
```

## 2. 필요한 프로그램

| 프로그램 | 버전 | 확인 명령 |
| --- | --- | --- |
| Git | 아무 버전 | `git --version` |
| JDK | **21** (팀 통일) | `java -version` |
| Flutter | **3.47.9** (팀 통일, Dart 3.13.7) | `flutter --version` |
| Android Studio | 최신 | Android SDK와 adb 포함 |
| Docker Desktop | 최신 | `docker --version`, 평소 서버 개발에 쓰는 로컬 MySQL 8.0(`server/compose.yaml`)을 켠다 |

팀원마다 빌드 결과가 같도록 **JDK는 21, Flutter는 3.47.9로 통일**한다. 버전이 다르면 내 PC에서는 되는 빌드가 다른 팀원 PC에서 깨질 수 있다.

### 빌드 도구 버전 (2026-11-05 기준)

Gradle과 AGP는 저장소 설정 파일에 고정되어 있어 따로 설치하지 않는다. `gradlew`(폰은 `flutter` 명령)가 처음 실행될 때 적힌 버전을 자동으로 내려받는다. 아래 버전은 팀 합의 없이 바꾸지 않는다. Android Studio가 "AGP 업그레이드"나 "Gradle 업그레이드"를 제안해도 수락하지 않는다.

| 프로젝트 | Gradle | AGP | Kotlin | 기타 | 정해진 파일 |
| --- | --- | --- | --- | --- | --- |
| 폰(`phone/android`) | 9.3.1 | 9.1.0 | 2.4.0 | Flutter 3.47.9가 만든 기본값 | `gradle/wrapper/gradle-wrapper.properties`, `settings.gradle.kts` |
| 워치(`watch`) | 8.12 | 8.9.1 | 2.4.10 | 기존 워치 앱 0.1.12와 같음 | `gradle/wrapper/gradle-wrapper.properties`, `build.gradle.kts` |
| 서버(`server`) | 9.8.2 | - | - | Spring Boot 4.1.2 | `gradle/wrapper/gradle-wrapper.properties`, `build.gradle.kts` |

프로젝트마다 Gradle 버전이 달라도 각자 자기 wrapper 버전을 따로 내려받아 쓰므로 서로 부딪히지 않는다. 폰 빌드는 Flutter SDK 안의 Gradle 플러그인을 쓰므로 Flutter 버전이 다르면 AGP 9.1.0과 맞지 않아 빌드가 깨질 수 있다. 그래서 Flutter 버전을 고정한다.

### Flutter 3.47.9 맞추기

`flutter --version`의 첫 줄이 `Flutter 3.47.9`가 아니면 Flutter SDK를 그 버전으로 바꾼다. `flutter upgrade`는 최신 stable로 올라가 버전이 달라지므로 쓰지 않는다. 명령은 macOS와 Windows(PowerShell)가 같다.

```
cd (flutter --version에 나온 Flutter 설치 폴더)
git fetch --tags
git checkout 3.47.9
flutter --version
```

`flutter --version`이 처음 실행될 때 해당 버전의 엔진을 내려받는다. 폰 앱의 `pubspec.yaml`에 `flutter: ">=3.47.9"`를 적어 두어, 이보다 낮은 버전이면 `flutter pub get`이 실패한다.

### JDK 21 맞추기

빌드는 **JDK 21에서만** 한다. 워치 빌드의 Gradle 8.12는 JDK 25에서 돌지 않고, 폰·서버도 같은 JDK로 빌드해야 결과가 같다. Android Studio에 들어 있는 JDK(JBR)는 버전이 25일 수 있으므로, 그렇다면 JDK 21을 따로 설치해 쓰고 `JAVA_HOME`과 Android Studio의 **Gradle JDK**를 21로 맞춘다. `Unsupported class file major version 69` 같은 오류가 나면 JDK 25로 빌드하고 있다는 뜻이다.

폰(`phone/android/settings.gradle.kts`)과 워치(`watch/settings.gradle.kts`) 빌드는 시작할 때 Gradle이 실행 중인 JDK를 검사해, 21이 아니면 지금 JDK 버전과 경로를 알리고 멈춘다(2026-11-09). 한국어 Windows의 JDK 17은 한글 메시지가 깨져 보이므로 맨 앞의 영어 줄 `JDK 21 required (current: ...)`을 본다. 워치는 JDK 25에서 이 검사 전에 위 오류로 먼저 멈출 수 있다. 서버는 `build.gradle.kts`의 toolchain이 JDK 21로 컴파일·실행하므로 따로 검사하지 않는다. Flutter가 쓰는 JDK는 `flutter doctor -v`의 `Java binary at`으로 확인하고, 21이 아니면 `flutter config --jdk-dir <JDK 21 경로>`로 바꾼다.

#### Windows: JDK 21 설정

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

### Firebase (8단계부터)

관리자 푸시(FCM)는 팀 공용 Firebase 프로젝트 `safe-shift-78307` 하나를 쓴다(2026-11-11 생성, Google Analytics 끔). 콘솔 접근이 필요하면 프로젝트 소유자에게 팀원 추가를 부탁한다.

- **폰 `google-services.json`:** 저장소의 `phone/android/app/google-services.json`을 그대로 쓴다. 패키지명 `com.safeshift.app` 앱 하나로 등록했다(debug·release 같은 패키지라 하나로 충분하고, FCM만 쓰므로 SHA-1은 등록하지 않았다). 비밀 키가 아니고 팀원 모두 같은 파일로 빌드해야 해서 저장소에 둔다. 콘솔에서 다시 받으면 이 파일을 바꿔 커밋한다.
- **서버 서비스 계정 키:** 서버가 FCM을 보낼 때 쓰는 비밀 키다(`safe-shift-78307-firebase-adminsdk-....json`). 이 파일만 있으면 누구나 우리 프로젝트 이름으로 푸시를 보낼 수 있다.
    - 팀 채널로 받아 저장소 옆 `safe_shift_secret/`에 둔다. 저장소 안에는 두지 않는다(`.gitignore`에 `*firebase-adminsdk*.json`을 넣어 두었다).
    - macOS는 본인만 읽게 권한을 좁힌다: `chmod 700 ../safe_shift_secret; chmod 600 ../safe_shift_secret/*.json`
    - 서버는 이 파일의 경로를 `server/.env`·`server/.env.shared`의 `FIREBASE_CREDENTIALS`로 읽는다(8단계에서 만든다, [server/README.md](../server/README.md)).
    - 키가 밖으로 나갔으면 콘솔 프로젝트 설정 → 서비스 계정에서 그 키를 지우고 새로 만들어 팀 채널로 다시 나눈다. 키는 팀이 하나를 같이 쓴다.

## 5. 기기

- 작업자용 Galaxy 폰+워치, 관리자용 Galaxy 폰+워치. 1인 1워치이고 관리자 폰도 Android다.
- 폰: 개발자 옵션, USB 디버깅.
- 워치: 개발자 옵션, ADB 디버깅, 무선 디버깅. Health Platform 개발자 모드(설정에서 Health Platform 버전 정보를 여러 번 탭).
- 워치는 Galaxy Wearable 앱으로 각자의 폰에 미리 페어링해 둔다.
- PC에서 워치에 설치하려면 워치와 PC를 같은 Wi-Fi에 두고 무선으로 연결한다. 포트는 페어링 화면과 무선 디버깅 메인 화면이 서로 다르다. 페어링은 PC마다 처음 한 번만 하고, 다시 연결할 때는 `adb connect`만 쓴다. 메인 화면 포트는 바뀔 수 있으니 그때마다 확인한다.

    ```bash
    adb pair <IP>:<페어링-포트> <6자리-코드>   # 워치: 무선 디버깅 → 새 기기 페어링 화면의 값
    adb connect <IP>:<메인-포트>               # 워치: 무선 디버깅 메인 화면의 값
    adb devices                                # 워치가 device 상태로 나오면 연결된 것이다
    ```

- USB로 연결한 폰이 `adb devices`에 안 나오면 `adb kill-server`, `adb start-server` 후 다시 확인한다. 이렇게 하면 워치의 무선 연결과 아래 `adb reverse`도 끊기므로 `adb connect`와 `adb reverse`를 다시 한다.

### 폰에서 PC 서버에 붙기

개발 중에는 앱의 서버 주소를 **`http://localhost:8081`로 통일**한다(2026-11-09). 앱 기본값(`phone/lib/common/config/app_config.dart`)과 서버 기본 포트(`server.port`)가 모두 8081이라 `--dart-define` 없이 빌드하면 된다. 폰의 `localhost:8081`은 `adb reverse`로 PC의 서버로 이어진다. 주소에 PC의 IP가 들어가지 않으므로 누가 빌드한 APK든 폰을 연결한 그 PC의 서버로 가고, Wi-Fi·방화벽과 상관없다.

```bash
adb devices                                  # 폰의 시리얼 확인(워치도 연결돼 있으면 둘 다 나온다)
adb -s <폰-시리얼> reverse tcp:8081 tcp:8081  # 기기가 폰 하나뿐이면 -s 생략
adb -s <폰-시리얼> reverse --list             # 연결 확인
```

- 폰을 다시 꽂거나 재부팅하거나 `adb kill-server`를 하면 풀린다. 앱이 '서버에 연결할 수 없습니다'를 보이면 이 명령부터 다시 한다. 무선 디버깅으로 연결한 폰에서도 동작한다. macOS와 Windows(PowerShell) 명령이 같다.
- PC에서 8081을 다른 프로그램이 쓰면 `server/.env`에 다른 `SERVER_PORT`(예: 8082)를 적고 `adb reverse tcp:8081 tcp:8082`로 잇는다. 앱 주소는 그대로 8081이다.
- 이 방식은 PC에 연결된 폰만 서버에 붙는다. 작업자 폰과 관리자 폰을 함께 쓰는 통합 시험(6단계부터)은 아래 "같은 Wi-Fi로 공용 서버에 붙기"를 따른다.

### 같은 Wi-Fi로 공용 서버에 붙기 (통합 시험, 6단계부터)

작업자 폰과 관리자 폰이 같은 서버에 붙어야 하는 시험은 **팀원 PC 한 대에서 `bootRunShared`로 공용 서버를 켜고, 폰들이 같은 Wi-Fi로 그 PC에 접속**한다(2026-11-09 결정). 학교·클라우드 서버 배포는 최종 시연 방식을 정할 때(13단계 무렵) 다시 본다.

**지금 공용 서버(2026-11-24부터):** 공용 서버는 한성화 PC(macOS) 한 대에서만 켠다. 다른 팀원은 공용 서버를 켜지 않고 아래 주소로 붙는다.

| 항목 | 값 |
| --- | --- |
| 서버 주소 | `http://192.168.219.51:8081` |
| 통하는 곳 | 학원 강의실 공유기 Wi-Fi(다른 Wi-Fi·핫스팟에서는 이 주소가 닿지 않음) |
| 연결 확인 | 폰 브라우저에서 `http://192.168.219.51:8081/api/health` → `"db":"UP"` |
| 폰 앱 빌드 | `flutter build apk --debug --dart-define=API_BASE_URL=http://192.168.219.51:8081` |

- 이 주소는 공유기 안에서만 쓰는 사설 주소라 저장소에 적는다. `server/.env.shared`의 DB 비밀번호와 `JWT_SECRET`, Wi-Fi 이름·비밀번호는 여기에 적지 않고 팀 채널로만 공유한다.
- 공유기가 주소를 자동으로 나눠 주므로 PC를 재부팅하거나 오래 끄면 주소가 바뀔 수 있다. 공유기에 이 PC의 고정 주소(DHCP 예약)는 아직 걸지 않았다. 바뀌면 서버 PC 담당이 이 표와 팀 채널을 고치고, 모두 새 주소로 다시 빌드해 설치한다.
- 붙지 않으면 순서대로 본다: 폰이 강의실 공유기 Wi-Fi에 붙어 있는지 → 위 연결 확인 주소가 열리는지(안 열리면 서버 PC가 꺼졌거나 주소가 바뀐 것, 서버 PC 담당에게 묻기) → 폰 앱이 이 주소로 빌드됐는지(`shared_prefs/auth_session.xml`의 `base_url`, [troubleshooting.md](troubleshooting.md) "14단계").
- 장소를 옮기거나 서버 PC를 바꾸면 이 표를 먼저 고친다.

1. **Wi-Fi 확인(장소마다 처음 한 번):** PC와 폰을 같은 Wi-Fi에 연결하고 서버를 켠 뒤, 폰 브라우저에서 `http://<PC 주소>:8081/api/health`를 연다. `"db":"UP"`이 나오면 된다.
    - 학교·카페 같은 공용 Wi-Fi는 기기끼리 접속을 막는 경우가 많다(클라이언트 격리). 페이지가 열리지 않으면 팀 전용 휴대폰 핫스팟이나 공유기를 쓴다.
    - 8단계 FCM 알림을 받으려면 그 Wi-Fi로 인터넷도 돼야 한다(핫스팟이면 된다).
2. **서버 PC 준비**
    - PC 주소: macOS `ipconfig getifaddr en0`, Windows `ipconfig`의 IPv4 주소.
    - 방화벽: 8081로 들어오는 연결을 허용한다. Windows는 서버를 처음 켤 때 뜨는 Java 허용 창에서 "개인 네트워크"를 허용한다. 창을 놓쳤으면 Windows Defender 방화벽 > 고급 설정 > 인바운드 규칙에서 TCP 8081을 허용한다. macOS는 시스템 설정 > 네트워크 > 방화벽이 켜져 있으면 java를 허용한다.
    - 시험하는 동안 PC가 잠들지 않게 한다.
    - 서버는 최신 `main`에서 `gradlew bootRunShared`로 켠다. `server/.env.shared`에 `JWT_SECRET`이 있어야 켜진다([server/README.md](../server/README.md)). 같은 Wi-Fi의 다른 기기도 서버에 닿으므로, 저장소에 공개된 개발용 키로는 켜지지 않게 막았다.
3. **폰 앱:** PC 주소를 넣어 debug 빌드로 만든다. http 주소라 release 빌드는 로그인되지 않는다(`phone/README.md`).

    ```bash
    flutter build apk --debug --dart-define=API_BASE_URL=http://<PC 주소>:8081
    ```

    - PC 주소가 바뀌면 다시 빌드해 모든 폰에 다시 설치해야 한다. 공유기나 핫스팟에서 그 PC에 고정 주소를 지정해 두면 줄일 수 있다. 자주 바뀌어 번거로우면 debug 빌드의 서버 주소 변경 메뉴를 만든다(아직 없음).
    - 이 APK는 `adb reverse`가 필요 없다. USB가 꽂혀 있어도 서버에는 Wi-Fi로 붙는다.
4. **통신 끊김 시험:** 비행기 모드(또는 Wi-Fi 끄기)를 켜면 서버 연결이 실제로 끊긴다. `localhost:8081` APK(`adb reverse`)로는 이 시험을 하지 않는다. USB 터널은 비행기 모드에서도 끊기지 않아 시험이 통과해도 의미가 없다. 서버 연결만 끊으려면 Wi-Fi만 끈다. 삼성 폰은 비행기 모드에서 블루투스까지 꺼질 수 있어 워치 연결도 함께 끊긴다. LTE가 켜져 있어도 서버가 같은 Wi-Fi 안의 주소라 닿지 않는다(2026-11-11).

## 6. 작업 시작

- VS Code와 Claude Code는 `safe_shift/` 폴더를 열어서 쓴다. 그래야 Claude가 CLAUDE.md를 자동으로 읽는다.
- [README.md](../README.md) → [CONTRIBUTING.md](../CONTRIBUTING.md) → [dev-flow.md](dev-flow.md) 순서로 읽는다.
