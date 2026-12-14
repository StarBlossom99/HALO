# 공용 서버 클라우드 배포

공용 서버는 **2026-11-25부터 클라우드 VM(AWS Lightsail 서울)에서 돈다.** 주소는 `https://54-116-227-19.sslip.io`이고, 폰 앱(release)과 관리자 웹이 이 주소로 붙는다. 그 전에는 팀원 PC 한 대에서 `bootRunShared`로 켜고 폰이 같은 Wi-Fi로 붙었다([setup.md](setup.md) "같은 Wi-Fi로 공용 서버에 붙기").

- **서버 코드를 바꿔 다시 배포할 때:** [7. 업데이트](#7-업데이트)의 `scripts/deploy-server.sh` 한 줄. 웹 콘솔에 들어갈 필요가 없다.
- **처음부터 다시 만들 때(VM을 잃었을 때 등):** [2. VM 준비](#2-vm-준비-처음-한-번)부터 차례로 한다. 2026-11-25에 이 순서로 만들었다.

## 한눈에 보기

```
폰 앱(release) ─┐
관리자 웹 ──────┼─ https://54-116-227-19.sslip.io ─ Caddy(443, 인증서 자동) ─ Spring 서버(localhost:8081) ─ 공용 DB(학원 MySQL 8.0)
                │                                                     └─ FCM ─ 관리자 폰
```

- **옮기는 것은 Spring 서버 하나다.** 공용 DB(MySQL 8.0.26)는 지금 학원 서버에 있고 그대로 쓴다.
- **관리자 웹도 함께 열린다.** `web/` 빌드 결과는 서버 jar 안(`static/`)에 들어가, API와 같은 주소로 열린다([web/README.md](../web/README.md)).
- **https가 꼭 필요하다.** 폰 앱은 debug 빌드만 http를 허용한다(`phone/android/app/src/debug/AndroidManifest.xml`의 `usesCleartextTraffic`). release 빌드는 https 서버가 없으면 접속하지 못한다([troubleshooting.md](troubleshooting.md) "남은 한계").
- **서버는 늘 켜져 있어야 한다.** `ops/OpsScheduler`가 30초마다 폰 끊김(`PHONE_OFFLINE`) 판정과 미확인 알림 재푸시를 한다. 서버가 잠들면 판정이 멈춘다. 같은 DB에 서버가 여러 대 붙어도 알림은 한 번만 간다(행을 잠근 뒤 조건을 다시 봄, `WorkerStatusService.markPhoneOffline`·`AlertRepushService.repushIfDue`). 그래도 공용 DB에 붙는 서버는 클라우드 한 대로 둔다([운영 규칙](#운영-규칙)).

## 왜 VM인가

| 방식 | 판단 |
| --- | --- |
| **VM 한 대 + Caddy (추천)** | 늘 켜져 있고 고정 IP가 있다. 학원 DB가 접속 IP를 제한해도 그 IP 하나만 허용받으면 된다. Caddy가 인증서를 자동으로 발급·갱신한다 |
| PaaS(Render, Railway, Fly.io 등) | https는 쉽지만 무료 요금제는 접속이 없으면 서버를 재워 30초 판정이 멈춘다. 나가는 IP가 고정되지 않아 DB IP 허용이 어렵다 |
| 서버리스(Cloud Run 등) | 요청이 없으면 꺼지거나 CPU가 멈춰 30초 스케줄러가 돌지 않는다 |

Lightsail·EC2·NCP 중 **Lightsail을 골랐다**(2026-11-25). 월 요금이 정해져 있고(트래픽 포함), 고정 IP와 방화벽을 웹 화면에서 바로 설정한다.

## 지금 서버

| 항목 | 값 |
| --- | --- |
| 클라우드 | AWS Lightsail, 서울(`ap-northeast-2`), 인스턴스 `HALO-server` |
| 요금제 | `small_3_0`(2 vCPU, 메모리 2GB, SSD 60GB), 월 약 12달러. 무료 크레딧·무료 기간이 남았는지는 콘솔 결제 화면에서 본다 |
| 고정 IP | `54.116.227.19`(Lightsail 고정 IP. 인스턴스에 붙어 있는 동안 무료) |
| 도메인 | `54-116-227-19.sslip.io`(sslip.io: 주소 안의 IP로 바로 연결되는 무료 도메인, 가입 없음) |
| OS·프로그램 | Ubuntu 24.04, Java 21, Caddy 2.11(https 인증서 자동 발급·갱신) |
| 방화벽 | 22(SSH), 80, 443만 열림. 8081은 닫힘 |
| SSH | 사용자 `ubuntu`, Lightsail 기본 키(`LightsailDefaultKey-ap-northeast-2.pem`). 비밀번호 로그인은 꺼져 있다(Ubuntu 이미지 기본값) |
| 배포한 커밋 | VM의 `/opt/safeshift/DEPLOYED_COMMIT`(배포 스크립트가 적음) |

**SSH 키는 저장소와 팀 채널에 올리지 않는다.** 키가 있으면 서버 전체(DB 비밀번호, JWT 키 포함)를 볼 수 있다. 키는 배포 담당이 저장소 밖(예: `~/keys/`, 권한 `chmod 400`)에 둔다. 다른 팀원이 배포해야 하면 Lightsail 콘솔 → 계정 → SSH 키에서 배포 담당이 직접 전한다.

### AWS 계정 구성

- **결제·서버 계정:** 조직(AWS Organizations)의 관리 계정에 Lightsail 서버가 있다. 새로 만든 AWS 계정은 무료 요금제라 Lightsail 리전을 시드니만 고를 수 있어서, **유료 요금제로 올렸다**(콘솔 → 결제 → "Upgrade plan"). 올려도 무료 크레딧은 남고, 쓴 만큼만 청구된다.
- **예산 알림:** 관리 계정에 월 5달러 예산(실제 85%·100%, 예측 100%에서 이메일)을 걸었다. 서버 요금(약 12달러)보다 낮아, 실제 요금이 나가기 시작하면 알림이 온다. 그때 계속 쓸지 정한다.
- **로그인:** IAM Identity Center로 로그인한다. Identity Center는 **`us-east-1`(버지니아)에 만들어져 있다.** AWS CLI의 `aws configure sso`에서 SSO region은 `us-east-1`, 기본 region은 `ap-northeast-2`로 넣는다. 서울에 Identity Center를 새로 만들지 않는다(계정마다 하나만 둘 수 있음).
- 계정 번호와 로그인 주소는 저장소에 적지 않는다. 팀 채널에서 받는다.

## 준비물

| 항목 | 내용 | 비고 |
| --- | --- | --- |
| 클라우드 VM | Ubuntu 24.04, 서울 리전, 메모리 2GB 이상(1GB면 스왑 2GB 추가), 고정 IP | 방화벽은 22, 80, 443만 연다. **8081은 열지 않는다** |
| 도메인 | VM 고정 IP를 가리키는 주소 | `<IP를 -로 이은 값>.sslip.io`. 고정 IP가 바뀌면 도메인도 바뀌어 앱을 다시 빌드한다 |
| 학원 DB 접속 허용 | VM 고정 IP에서 공용 DB 포트로 접속 가능해야 함 | **확인함(2026-11-25): 요청할 것 없음.** 학원 밖(휴대폰 핫스팟)에서 포트 접속과 로그인이 됐고 DB 계정이 `@%`라 접속 IP를 제한하지 않는다. TLS(TLSv1.3)를 지원해 `prod` 프로필은 `sslMode=REQUIRED`로 암호화를 강제한다. 인증서는 MySQL 자동 생성 자체 서명이라 검사하지 않는다([남은 한계](#남은-한계)) |
| 공용 DB 값 | `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` | 지금 `server/.env.shared`와 같다. 팀 채널로만 주고받는다 |
| `JWT_SECRET` | 32바이트 이상 | 지금 공용 서버 키를 그대로 쓰면 폰 로그인이 유지된다 |
| Firebase 서비스 계정 키 | FCM 발송용 json 파일 | 저장소 밖 `safe_shift_secret/`에 있는 파일. 내용은 어디에도 붙이지 않는다 |
| 빌드 PC | JDK 21, Node.js 20 이상 | 최신 `main`에서 빌드한다 |

## 1. 코드 준비 (끝남)

`prod` 프로필(`server/src/main/resources/application-prod.properties`)로 켠다. 클라우드 VM에서 systemd로만 켜고(아래 `safeshift.service`), 팀원 PC의 `bootRun`에 `prod`를 넘기면 거부한다.

- **환경 변수만 읽는다.** `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`, `JWT_SECRET`에 기본값이 없어 하나라도 빠지면 시작을 멈춘다. `local` 프로필(개발용 키, 공개됨)은 켜지 않는다. 기본 설정은 작업 폴더의 `.env`도 읽으므로, `prod`는 작업 폴더에 `.env`가 있으면 시작을 멈춘다(빠진 값이 그 파일로 조용히 채워지지 않게, PR #169 리뷰). systemd의 작업 폴더는 `/`다.
- **`SharedDbGuard`의 `prod` 조건:** 아래가 모두 맞을 때만 공용 DB에 붙는다.
  - systemd 실행 명령에만 있는 시스템 속성 `-Dsafeshift.cloud-vm=true`가 있다. 팀원 PC에서 IDE나 `java -jar`로 `prod`를 켜 최신 `main` 검사 없이 공용 DB에 붙지 못하게 한다(PR #169 리뷰). 이 속성을 팀원 PC에서 쓰지 않는다.
  - `local`·`shared`와 함께 켜지 않았다(`local`의 개발용 JWT 키가 섞이지 않게).
  - 작업 폴더에 `.env`가 없다.
  - 최종 DB 접속 주소의 `sslMode`가 `REQUIRED`·`VERIFY_CA`·`VERIFY_IDENTITY` 중 하나다. `SPRING_DATASOURCE_URL` 환경 변수가 주소를 덮어써 TLS 강제가 빠지는 것을 막는다.
  - `-Dsafeshift.shared-db-approved=true`로 우회하지 않는다. 최신 `main` 검사를 건너뛰는 표시라 뜻이 맞지 않는다.
- **시험 계정을 그대로 쓴다**(2026-11-25 팀 결정). `prod`도 `spring.flyway.locations`에 `db/seed-local`을 넣어, 공용 DB에 이미 적용된 시드(`R__local_seed`)를 Flyway가 검증하고 시드 파일이 바뀌면 다시 실행한다(`bootRunShared`와 같음). 시드 파일 첫 줄 주석의 "운영 DB에는 들어가지 않는다"는 이 결정 전 문구다. 주석만 고쳐도 모든 DB에서 시드가 다시 실행되므로 다음에 시드를 고칠 때 함께 고친다.
- **DB 연결은 TLS를 강제한다**(`sslMode=REQUIRED`). 학원 DB가 TLS를 지원하지 않게 바뀌면 시작을 멈춘다.
- Caddy 뒤에서 돌므로 `server.forward-headers-strategy=framework`를 둔다.
- 로컬 확인(2026-11-25): 로컬 MySQL에 `local`로 켜 V12와 시드를 넣은 뒤, `prod`로 다시 켜자 Flyway 검증 15개 통과, `/api/health` 200, 접속 주소에 `sslMode=REQUIRED`. 시스템 속성이 없을 때, `prod,local`, `.env`가 있는 폴더, `SPRING_DATASOURCE_URL`로 `sslMode`를 뺐을 때는 시작을 멈췄고, `prod`로 원격 주소를 주면 guard를 지나 DB 연결 단계까지 갔다.

## 배포 전 시험 계정 비밀번호

시험 계정 10개는 처음 비밀번호가 모두 같고, 그 비밀번호는 팀 채널에 있다. **서버는 비밀번호 변경을 강제하지 않는다.** `must_change_password`는 `/api/me`로 폰 앱에 알려 줄 뿐이라, 처음 비밀번호 그대로인 계정도 모든 API를 쓸 수 있다. 서버가 인터넷에 열리면 이 비밀번호를 아는 사람은 누구나 관리자로 로그인해 작업자 현황·위치·SOS를 보고 알림을 처리할 수 있으므로, **배포 전에 처음 비밀번호인 계정을 모두 바꾼다**(PR #169 리뷰).

1. 공용 DB에서 아직 바꾸지 않은 계정을 본다(조회만 함).
   ```sql
   SELECT login_id, role FROM users WHERE must_change_password = TRUE;
   ```
   2026-11-25에는 `worker02`, `manager02`~`manager05` 5개였고, 11-26까지 모두 바꿨다.
2. 클라우드 주소로 빌드한 폰 앱([6. 앱 주소 바꾸기](#6-앱-주소-바꾸기))으로 그 계정에 로그인하면 첫 로그인 화면에서 새 비밀번호를 정한다(관리자 웹에는 비밀번호 변경 화면이 없다). 쓰는 사람이 없는 계정도 한 사람이 바꾸고 새 비밀번호를 팀 채널에 남긴다.
3. 1번을 다시 실행해 0행인지 본다.

이 확인은 시드가 다시 실행돼도 바뀌지 않는다(시드는 이미 있는 계정의 비밀번호를 덮어쓰지 않음). 새 시험 계정을 시드에 더하면 다시 확인한다.


## 2. VM 준비 (처음 한 번)

**Lightsail 인스턴스(웹 콘솔, 2026-11-25에 한 순서):**

1. 콘솔 위쪽 검색에서 Lightsail을 연다. 리전이 "서울"인지 본다. 서울을 고를 수 없으면(403, 시드니만 보임) 계정이 무료 요금제다([AWS 계정 구성](#aws-계정-구성)).
2. 인스턴스 생성: 위치 서울, Linux/Unix → OS 전용 → Ubuntu 24.04 LTS, 요금제 2GB, 이름 `HALO-server`. SSH 키는 기본 키를 그대로 둔다.
3. 기본 키 받기: 계정 → SSH 키 → 서울의 기본 키 다운로드. 저장소 밖에 두고 `chmod 400`.
4. 네트워킹 → 고정 IP 생성 → `HALO-server`에 붙인다.
5. 네트워킹 → IPv4 방화벽: SSH(22), HTTP(80), HTTPS(443). IPv6 방화벽도 같게 둔다. 8081은 더하지 않는다.
6. 접속: `ssh -i <키 파일> ubuntu@<고정 IP>`.

**VM 안:**

```bash
# JDK 21(Temurin)
sudo apt update && sudo apt install -y wget apt-transport-https gpg
wget -qO - https://packages.adoptium.net/artifactory/api/gpg/key/public | sudo gpg --dearmor -o /usr/share/keyrings/adoptium.gpg
echo "deb [signed-by=/usr/share/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $(. /etc/os-release; echo $VERSION_CODENAME) main" | sudo tee /etc/apt/sources.list.d/adoptium.list
sudo apt update && sudo apt install -y temurin-21-jre

# Caddy
sudo apt install -y debian-keyring debian-archive-keyring
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | sudo gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' | sudo tee /etc/apt/sources.list.d/caddy-stable.list
sudo apt update && sudo apt install -y caddy

# 서버 전용 계정과 폴더
sudo useradd --system --no-create-home --shell /usr/sbin/nologin safeshift
sudo mkdir -p /opt/safeshift /etc/safeshift
```

학원 DB 접속을 먼저 확인한다. `nc -vz <DB_HOST> <DB_PORT>`가 `succeeded`로 나와야 한다.

## 3. 빌드 (팀원 PC, 최신 `main`)

```bash
git switch main && git pull
cd web && npm ci && npm run build      # 관리자 웹 → server/src/main/resources/static/
cd ../server && ./gradlew bootJar      # → server/build/libs/server-*.jar (plain이 붙지 않은 파일)
```

`bootRunShared`와 같은 규칙이다. 다른 브랜치나 커밋하지 않은 V 파일로 만든 jar는 올리지 않는다. 업데이트 때는 이 빌드를 [배포 스크립트](#7-업데이트)가 검사와 함께 한다.

## 4. 올리기와 설정

```bash
scp server/build/libs/server-<버전>.jar <VM>:/tmp/server.jar
scp <safe_shift_secret의 Firebase 키>.json <VM>:/tmp/firebase.json
```

VM에서:

```bash
sudo mv /tmp/server.jar /opt/safeshift/server.jar
sudo mv /tmp/firebase.json /etc/safeshift/firebase.json
sudo nano /etc/safeshift/env           # 아래 내용
sudo chown -R safeshift:safeshift /opt/safeshift /etc/safeshift
sudo chmod 600 /etc/safeshift/env /etc/safeshift/firebase.json
```

`/etc/safeshift/env`(줄 맨 앞에만 `#` 주석을 쓴다):

```properties
SPRING_PROFILES_ACTIVE=prod
DB_HOST=
DB_PORT=
DB_NAME=
DB_USER=
DB_PASSWORD=
JWT_SECRET=
FIREBASE_CREDENTIALS=/etc/safeshift/firebase.json
```

`/etc/systemd/system/safeshift.service`:

```ini
[Unit]
Description=HALO server
After=network-online.target
Wants=network-online.target

[Service]
User=safeshift
EnvironmentFile=/etc/safeshift/env
ExecStart=/usr/bin/java -Xmx768m -Duser.timezone=Asia/Seoul -Dsafeshift.cloud-vm=true -jar /opt/safeshift/server.jar
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
```

`-Xmx`는 VM 메모리에 맞춘다(2GB VM 기준 768m~1g). `-Dsafeshift.cloud-vm=true`가 없으면 `prod`가 시작을 멈춘다([1. 코드 준비](#1-코드-준비-끝남)). `WorkingDirectory`는 두지 않는다(기본값 `/`, `.env`가 없는 폴더). DB 시각은 시간대 설정과 상관없이 UTC로 저장된다([guide.md](guide.md) "DB 시각은 UTC다").

`/etc/caddy/Caddyfile`:

```
54-116-227-19.sslip.io {
    reverse_proxy localhost:8081
}
```

Caddy 설치 때 들어 있던 기본 파일은 `/etc/caddy/Caddyfile.default`로 옮겨 두었다. Caddy를 처음 켜면 로그에 `default.json: no such file`이 나오는데, 인증서 기록 파일이 아직 없다는 뜻이라 무시한다. 바로 뒤에 `certificate obtained successfully`가 나오면 된다.

켜기:

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now safeshift
sudo systemctl reload caddy
journalctl -u safeshift -f             # "FCM 발송을 켭니다", Flyway 적용 로그 확인
```

## 5. 확인

| 확인 | 기대 결과 |
| --- | --- |
| `curl https://<도메인>/api/health` | 200 `{"success":true,"message":"OK","data":{"db":"UP"}}` |
| `curl http://<VM IP>:8081/api/health` (밖에서) | 접속 안 됨(방화벽) |
| 브라우저 `https://<도메인>/` | 관리자 웹 로그인 화면, 관리자 계정으로 로그인 |
| 서버 로그 | `FCM 발송을 켭니다(Firebase 프로젝트 safe-shift-78307)` |
| 폰 앱 로그인 → 근무 시작 → SOS | 관리자 폰 푸시 도착, 웹 '확인 필요'에 보임 |
| 작업자 폰 Wi-Fi 끄기 3분 이상 | 관리자에게 폰 끊김 알림 1번 |

2026-11-25 첫 배포(`main` `45c7f01`)에서 확인한 것: https health 200(`db` UP), 서버 로그의 `prod` 프로필·`sslMode=REQUIRED`·Flyway 검증 통과(공용 DB는 V12, 새로 적용한 것 없음)·FCM 켜짐, 관리자 웹 로그인 화면 200, 틀린 비밀번호와 토큰 없는 관리자 API는 401, 밖에서 8081은 닫힘. Java 메모리 약 380MB, VM에서 학원 DB 연결 약 10ms. 폰 앱(release)으로 하는 시험은 2026-11-26에 했다([progress-log.md](progress-log.md) "release APK 실기기 시험", 작업자·관리자 모두 통과).

서버가 켜진 뒤 3분 동안은 폰 끊김 판정을 하지 않는다(서버가 꺼져 있던 시간을 폰이 끊긴 시간으로 세지 않게, PR #84 리뷰). 근거는 [`WorkerStatusService.java`](../server/src/main/java/com/safeshift/server/status/WorkerStatusService.java) 62행 주석이다. 배포 직후 폰 끊김 시험은 3분 뒤에 한다.

## 6. 앱 주소 바꾸기

현장 폰에 나눠 줄 release APK는 저장소에서 스크립트로 만든다(2026-12-02, macOS·Linux 터미널, Windows는 Git Bash).

```bash
git switch main && git pull
scripts/build-release-apk.sh
```

- 커밋하지 않은 변경이 있으면 멈추고, `flutter analyze`·`flutter test`를 돌린 뒤 `flutter build apk --release --dart-define=API_BASE_URL=https://54-116-227-19.sslip.io`로 빌드한다.
- 결과는 저장소 옆 `Project_3/repo_밖_보관/HALO-release-<짧은 커밋>.apk`에 복사한다. 같은 이름이 이미 있으면 덮어쓰지 않고 멈춘다. 보관 폴더는 `SAFESHIFT_APK_DIR`, 서버 주소는 `SAFESHIFT_DOMAIN`으로 바꿀 수 있다.
- 마지막에 크기·SHA-256·`libapp.so`의 서버 주소·서명 인증서(팀 키 `013f471a…0e24e8`)·debuggable 여부를 보이고, [progress-log.md](progress-log.md)에 붙일 줄을 출력한다.
- **빌드는 저장소가 아닌 고정 폴더에서 한다**(2026-12-02). 지금 커밋을 git worktree로 `/tmp/safeshift-build/HALO`(Windows Git Bash는 `C:/safeshift-build/HALO`)에 꺼내 빌드하고 끝나면 지운다. Dart 컴파일 결과 `libapp.so`에 빌드 폴더의 절대 경로가 들어가서, 저장소에서 빌드하면 빌드한 사람의 PC 경로(사용자 이름 포함)가 배포 APK에 남기 때문이다. 스크립트는 `libapp.so`의 경로가 모두 빌드 폴더 것인지 확인해 보인다. 그 폴더에 이 스크립트가 만들지 않은 것이 있으면 손대지 않고 멈춘다.
- 팀 키는 빌드 폴더에 복사하지 않고 원본(`Project_3/signing`)을 가리키게 한다(macOS·Linux 심볼릭 링크, Windows 디렉터리 정션). 창을 닫는 등으로 중간에 끊겨 빌드 폴더가 남아도 키 사본은 생기지 않고, 다음 실행이 지난 빌드 폴더를 지우고 시작한다. 직접 지울 때는 Windows에서 `rmdir C:\safeshift-build\signing`으로 정션을 먼저 끊고(원본 키는 그대로) `C:\safeshift-build`를 지운다.
- **같은 커밋이면 같은 APK가 나온다**(2026-12-02, macOS에서 두 번, Windows Git Bash에서 서로 다른 worktree 폴더로 세 번 빌드해 각각 SHA-256 같음). 폰 Gradle에서 Play 스토어용 의존성 정보(`dependenciesInfo`)를 끈 덕분이다. 이 정보는 서명 블록에 매번 새로 암호화되어 들어가 빌드마다 SHA-256을 바꿨다. 그래서 배포 APK를 다시 만들어 SHA-256으로 맞춰 볼 수 있다. Windows는 빌드 폴더 경로(`C:/safeshift-build`)가 달라 macOS·Linux와 SHA-256이 같지 않으므로, 맞춰 볼 때는 같은 OS에서 만든다. 다른 macOS PC에서도 같은 값이 나오는지는 아직 확인하지 않았다(Flutter 3.47.9·JDK 21 같은 버전이 필요).

시험용 debug는 직접 같은 주소로 만든다.

```bash
cd phone
flutter build apk --debug --dart-define=API_BASE_URL=https://54-116-227-19.sslip.io
```

- release APK는 팀 키(`signing/safeshift.jks`)로 서명되므로 debug 앱 위에 지우지 않고 덮어 설치된다(`adb install -r`, 로그인과 폰 DB 유지). 설치한 뒤 앱을 한 번 연다(네이티브 쪽이 새 주소를 받고, 삼성 폰이 업데이트 방송을 건너뛰는 문제도 피함).
- 2026-11-25에 이 팀의 첫 release APK를 만들었다(`main` `c3cdb12`). release는 코드 축소(R8)가 켜져 debug에서 되던 네이티브 기능이 깨질 수 있으므로, 나눠 주기 전에 폰 한 대로 로그인·워치 연결·근무 시작과 종료·SOS 푸시를 먼저 본다. 11-26 작업자 폰과 관리자 폰에서 모두 통과했다(R8 예외 규칙 없이). 같은 날 PR #175·#184를 넣어 `e3e3c35`로 다시 만들었고, SM-S931N에서 덮어 설치·근무 시작과 종료·SOS 푸시·작업자 취소를 확인했다(크래시·release 전용 오류 0건, [progress-log.md](progress-log.md) "공용 서버 재배포와 release APK 다시 빌드"). 서버 코드나 폰 코드가 바뀌면 서버를 먼저 다시 배포하고, 최신 `main`으로 APK를 다시 만들어 폰 한 대로 확인한 뒤 나눠 준다.
- **작업자·수집 참가자 폰에는 release만 깐다**(2026-11-27). `--dart-define` 없이 만든 debug는 주소가 `localhost:8081`이라 `adb reverse`가 풀리면 공용 서버에 닿지 않는다. 폰은 '근무 중'으로 보이지만 서버는 근무 시작 보고를 받지 못해 '대기'로 두고, 근무 중이 아니라서 폰 끊김 알림도 나지 않는다([troubleshooting.md](troubleshooting.md) "공용 서버 클라우드 배포"). debug는 시험 폰에만 쓰고, 공용 서버에 붙일 때는 위처럼 주소를 넘긴다. 11-27 `fbc18ec`로 release APK를 다시 빌드했다(60.9MB, SHA-256 `73c4fe11…e7e8b9`, 팀 키 인증서 `013f471a…0e24e8`, 서버 주소 포함 확인, 실기기 확인 전). 11-30 PR #199(기준선 학습의 알림 제외를 근무 단위로, 앱을 켤 때 기준선 다시 학습)를 넣어 `main` `6ca1dd9`로 다시 빌드했다(60.9MB, SHA-256 `78381c9d…f78c36`, 같은 팀 키 인증서, 서버 주소와 `learned on load` 코드 포함 확인). `fbc18ec` 뒤 서버·웹·워치 코드는 바뀌지 않아 서버는 다시 배포하지 않았다. SM-S931N(작업자 4 폰)에 덮어 설치해 실행까지 봤다(크래시 없음). 작업자 5 폰(SM-S931N, 앱 코드가 같은 `d6992cc` 빌드)과 관리자 폰(SM-A908N)에서 로그인·워치 수신·근무 시작과 종료·SOS 푸시·작업자 취소를 확인했다(크래시·release 전용 오류 0건). 관리자 확인·대응 완료는 이 APK로 아직 보지 않았다([progress-log.md](progress-log.md) "release APK 다시 빌드(11-30)"). 같은 날 PR #210(근무 종료를 오늘보다 앞선 날에 한 작업자를 근무 전으로 보임)을 넣어 서버를 `f4e518f`로 다시 배포했고(V 파일 변경 없음), 같은 커밋으로 release APK를 다시 빌드했다(60.9MB, SHA-256 `4e33882e…5e4980`, 같은 팀 키 인증서, 서버 주소 포함 확인, 실기기 확인 전, [progress-log.md](progress-log.md) "서버 재배포와 release APK 다시 빌드(`f4e518f`)").
- **설치 기록에는 작업자 이름을 확인해 적는다**(2026-11-30). 작업자 4·5는 폰 기종이 같다(SM-S931N). 기종만 보고 적지 말고 앱 홈에 뜨는 작업자 이름을 확인해 적는다.
- release 앱은 자체 로그를 거의 남기지 않고 서버도 요청마다 기록하지 않는다. 시험할 때는 `adb logcat`의 네이티브 로그(`WatchLink`, `WatchSos`, `StatusEngine`, `ShiftSchedule`)와 `journalctl -u safeshift`의 알림·푸시 줄을 맞춰 본다.

**서버를 먼저 배포하고 폰 앱을 나중에 배포한다.** 새 앱이 새 API를 부르는데 서버가 옛 버전이면 오류가 난다.

### 발표·시연용 시연판(폰 + 워치)

발표·시연회에 쓸 폰·워치는 아래 두 스크립트로 만든다(2026-12-14). 최신 `main`에서 누가 만들어도 같은 방식으로 나온다.

```bash
git switch main && git pull
scripts/build-release-apk.sh --demo          # 폰 시연판 → repo_밖_보관/HALO-demo-<커밋>.apk
scripts/build-watch-release-apk.sh           # 워치 release → repo_밖_보관/HALO-watch-<버전>-<커밋>.apk (JAVA_HOME = JDK 21)
```

- **폰 시연판**은 위 release에 `--dart-define=DEMO_BUILD=true`를 더한 것이다. '내 정보'의 「시험용 (팀 내부)」 메뉴(CSV 내보내기·수집 기록·상태 엔진 디버그·워치 디버그)와 개인정보 안내의 CSV 문구가 빠진다(C-16). 스크립트는 숨긴 화면에만 있는 글자 '디버그'가 `libapp.so`에 없는지 보고 `시연판 시험용 메뉴 빠짐('디버그' 0곳)`을 출력한다(Dart는 한글 문자열을 UTF-16LE로 넣어 그 바이트로 찾음. 일반 release `e327c44`에는 2곳). `--skip-tests`와 함께 쓸 수 있다. 시연판에는 CSV 내보내기가 없으므로 회복탄력성 수집 참가자 폰에는 깔지 않는다.
- **워치**에는 `DEMO_BUILD` 같은 스위치가 없다. release면 디버그 빌드에서만 보이는 화면 미리보기(홈 맨 뒤 쪽·설정 화면 버튼, `HaloFeatures.isDebuggable`)가 빠지므로 일반 release를 그대로 쓴다. 스크립트는 JDK 21인지 먼저 보고(이 팀 PC 중 기본 `JAVA_HOME`이 JDK 17인 곳이 있음), 팀 키 서명과 debuggable 없음을 확인해 출력한다. 워치는 서버 주소를 넣지 않고 Dart가 없어 PC 경로가 남지 않으므로 저장소의 `watch/`에서 바로 빌드한다.
- 설치는 둘 다 지우지 않고 덮어 설치한다(팀 키 서명이라 로그인·폰 DB·기준선 유지). 폰: `adb -s <시리얼> install -r HALO-demo-<커밋>.apk` 뒤 앱을 한 번 연다. 워치: 무선 디버깅으로 `adb pair <IP>:<페어링 포트> <코드>` → `adb connect <IP>:<포트>` → `adb -s <IP>:<포트> install -r --no-incremental HALO-watch-<버전>-<커밋>.apk`.
- 설치 뒤 확인: 폰 '내 정보'가 로그아웃에서 끝나는지, 워치 홈이 SOS·워치 설정 두 쪽(점 2개)이고 설정 화면에 미리보기 버튼이 없는지 본다. 관리자 폰은 같은 폰 시연판을 깔고 관리자 계정으로 로그인한다(작업자 계정이 남아 근무 중이면 알림이 계속 가므로 먼저 근무를 끝내고 로그아웃). 시연 직전에 관리자 폰 알림창을 비운다([이슈 #270](https://github.com/StarBlossom99/HALO/issues/270)).
- 시연이 끝난 폰에 다시 CSV 내보내기가 필요하면 같은 커밋 이상의 일반 release를 덮어 설치한다(DB 암호화 뒤 옛 빌드를 덮으면 DB가 지워질 수 있으므로 더 옛 커밋은 깔지 않는다).

## 7. 업데이트

`server/`나 `web/`이 바뀌었을 때만 한다. 폰·워치 코드만 바뀌면 서버는 그대로 두고 앱만 다시 빌드한다. 배포는 SSH 키를 가진 배포 담당이 한다.

1. 팀 채널에 배포 시각을 알린다. 새 V 파일이 있으면 서버가 켜질 때 공용 DB에 바로 적용되므로, 수집 시험과 겹치지 않게 맞춘다([server/README.md](../server/README.md) "공용 DB 규칙").
2. 저장소에서 배포 스크립트를 실행한다(macOS·Linux 터미널, Windows는 Git Bash).
   ```bash
   git switch main && git pull
   scripts/deploy-server.sh --dry-run   # 검사와 빌드, 배포된 커밋과의 차이만 본다(VM은 읽기만 함)
   scripts/deploy-server.sh             # 실제 배포. 올리기 전에 한 번 묻는다
   ```
   스크립트가 하는 일:
   - `bootRunShared`와 같은 검사: 브랜치가 `main`이고 `origin/main`과 같음, 커밋하지 않은 변경·새 파일 없음, `server/src` 안에 git이 관리하지 않는 파일 없음(웹 빌드 결과 `static/`은 빼고 새로 만듦).
   - VM의 `DEPLOYED_COMMIT`과 비교해 새 커밋 목록과 **바뀐 V 파일·시드**를 보인다. 처음 한 번은 기록이 없어 비교하지 못한다고 나온다.
   - 웹 빌드, 서버 테스트와 `bootJar`, jar 안에 관리자 웹이 있는지 확인(`unzip`이 없으면 JDK의 `jar`로 보고, 둘 다 없으면 경고).
   - 확인 질문(`y`) 뒤에 jar를 올리고 `server.prev.jar`로 백업한 뒤 재시작, `DEPLOYED_COMMIT` 기록. 이미 배포된 커밋을 다시 배포할 때는 백업을 덮어쓰지 않는다(덮어쓰면 바로 전 버전으로 되돌릴 수 없음).
   - https health가 `db` UP이 될 때까지 최대 2분 기다린다. 안 되면 서버 로그 60줄을 보이고 멈춘다.
   - 확인 질문은 표준 입력으로 받는다. 터미널 없이 `echo y |`로 넘기면 앞의 빌드(npm·Gradle)가 그 입력을 먼저 읽어, 질문에는 빈 답이 가서 '아니오'로 멈춘다(2026-12-01, 아무것도 바꾸지 않음). 터미널에서 직접 `y`를 누른다.
   - SSH 대상과 키는 환경 변수 `SAFESHIFT_SSH`(기본 `ubuntu@54.116.227.19`), `SAFESHIFT_SSH_KEY`(기본 `~/keys/LightsailDefaultKey-ap-northeast-2.pem`, 없으면 ssh 설정을 따름)로 바꾼다.
3. 폰 앱으로 로그인과 SOS를 한 번 본다. 폰 끊김 시험은 서버가 켜지고 3분 뒤에 한다([5. 확인](#5-확인)).
4. 문제가 있으면 `scripts/deploy-server.sh --rollback`으로 바로 전 jar로 되돌린다. 두 커밋 사이에 V 파일이 바뀌었으면 경고를 보이고 다시 묻는다. **새 V 파일이 적용된 뒤에는 옛 jar로 되돌리지 않는다.** 옛 코드는 새 스키마에서 켜지지 않거나 오동작할 수 있다(V12 이전 코드로 켜면 로그인 오류). 그때는 고친 코드로 다시 배포한다.

**스크립트 없이 할 때:** 최신 `main`에서 [3. 빌드](#3-빌드-팀원-pc-최신-main)를 하고 `scp`로 jar를 VM의 `/tmp/server.jar`에 올린 뒤, VM에서 바꾼다.

```bash
sudo cp /opt/safeshift/server.jar /opt/safeshift/server.prev.jar
sudo mv /tmp/server.jar /opt/safeshift/server.jar && sudo chown safeshift:safeshift /opt/safeshift/server.jar
sudo systemctl restart safeshift
```

그 뒤 [5. 확인](#5-확인)의 health를 본다. 이렇게 배포하면 `DEPLOYED_COMMIT`이 옛 값으로 남으므로 `echo <커밋> | sudo tee /opt/safeshift/DEPLOYED_COMMIT`으로 고친다.

**자동 배포(GitHub Actions)는 쓰지 않는다.** `main`에 병합될 때마다 배포하면 새 V 파일이 병합 즉시 공용 DB에 적용돼 수집 시험 중에 스키마가 바뀔 수 있고, VM 접속 키를 GitHub에 넣어야 한다. 배포 시각은 사람이 정한다.

## 운영 규칙

- **팀원 PC의 `bootRunShared`는 쓰지 않는다**(2026-11-25 클라우드 서버를 켠 뒤). 팀원 PC가 더 새로운 `main`으로 켜면 새 V 파일이 공용 DB에 먼저 적용되고, 클라우드에서 도는 옛 jar가 새 스키마에서 멈추거나 오동작할 수 있다. 새 V 파일은 [7. 업데이트](#7-업데이트)로 클라우드 서버를 바꿀 때만 적용한다. 브랜치 시험은 계속 로컬 DB(`bootRun`)로 한다.
- 비밀 값(`JWT_SECRET`, DB 비밀번호, Firebase 키)은 VM의 `/etc/safeshift/`에만 둔다. 저장소, 문서, 채널 메시지에 값을 붙이지 않는다.
- VM에 접속할 수 있는 사람(배포 담당)은 팀 채널에 적어 둔다. SSH 키 파일은 채널에 올리지 않는다([지금 서버](#지금-서버)). 비밀번호 로그인은 꺼져 있다.
- VM을 크게 바꾸기 전(OS 업데이트, Caddy·Java 설정 변경)에는 Lightsail 콘솔에서 스냅샷을 만든다. 스냅샷은 저장 용량만큼 요금이 붙으니 다 쓴 것은 지운다.
- 서버 로그는 `journalctl -u safeshift`로 본다. 생체 신호는 서버에 오지 않으므로([guide.md](guide.md)) 로그에도 없어야 한다.

## 남은 한계

- **시험 계정이 인터넷에 열린다.** 팀 결정으로 시연에도 시험 계정을 쓴다. 처음 비밀번호는 [배포 전](#배포-전-시험-계정-비밀번호)에 모두 바꾸지만, 로그인 시도 횟수 제한은 없다. 바꾼 비밀번호는 짐작하기 어려운 값으로 한다.
- **DB 인증서를 검사하지 않는다.** 학원 DB 인증서는 MySQL이 자동으로 만든 자체 서명(`MySQL_Server_8.0.26_Auto_Generated_Server_Certificate`, 2033년까지)이라, 검사하려면 학원 DB 서버의 CA 파일(`ca.pem`)을 받아야 한다. 지금은 암호화만 하므로 지나가는 통신을 엿보는 것은 막지만, VM과 학원 DB 사이 경로에서 DB인 척하는 공격(중간자)은 막지 못한다. CA 파일을 받으면 `sslMode=VERIFY_CA`와 `trustCertificateKeyStoreUrl`로 바꾼다.

## 팀이 정할 것

| 항목 | 선택지 | 영향 |
| --- | --- | --- |
| ~~시연 때 시험 계정(`worker01`·`manager01` 등)~~ | **그대로 쓴다**(2026-11-25 결정) | [1. 코드 준비](#1-코드-준비-끝남) |
| ~~클라우드~~ | **Lightsail 서울**(2026-11-25) | [지금 서버](#지금-서버) |
| ~~도메인~~ | **sslip.io**(2026-11-25) | 앱에 들어가는 주소. 바꾸면 앱을 다시 빌드한다 |
| 요금이 나가기 시작한 뒤 | 계속 쓴다(월 약 12달러) / 끈다 | 예산 알림이 오면 정한다 |
| 공용 DB 시험 기록 | 이어 쓴다 / 새 DB로 시작 | 새 DB면 학원 DB에 새 스키마를 만들고 `DB_NAME`만 바꾼다([step-plan.md](step-plan.md) 6단계) |
| 배포 담당 | 한 사람 | 업데이트·되돌리기·VM 접근 |
