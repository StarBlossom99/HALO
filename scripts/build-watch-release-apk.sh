#!/usr/bin/env bash
# 워치에 깔 release APK를 만들어 저장소 밖에 보관한다(docs/deploy.md "6. 앱 주소 바꾸기" 시연판).
#
#   scripts/build-watch-release-apk.sh   검사 → assembleRelease → 보관 폴더로 복사 → 버전·크기·SHA-256·서명·debuggable 출력
#
# 결과: <보관 폴더>/HALO-watch-<버전>-<짧은 커밋>.apk. 같은 이름이 이미 있으면 덮어쓰지 않고 멈춘다.
#
# 워치에는 폰의 DEMO_BUILD 같은 스위치가 없다. release면 디버그 빌드에서만 보이는 '화면 미리보기'
# (홈 맨 뒤 쪽, 설정 화면 버튼, HaloFeatures.isDebuggable)가 빠지므로 시연에도 이 APK를 그대로 쓴다.
# 워치는 서버 주소를 넣지 않고(폰과만 통신) Dart가 없어 PC 경로가 APK에 남지 않으므로 저장소에서 바로 빌드한다.
#
# 환경 변수(없으면 기본값):
#   SAFESHIFT_APK_DIR  보관 폴더(기본 저장소 옆 ../repo_밖_보관, 폰 스크립트와 같음)
#   JAVA_HOME          JDK 21이어야 한다(팀 표준, CLAUDE.md "빌드와 실행"). 다른 버전이면 멈춘다.
#
# macOS·Linux 터미널이나 Windows의 Git Bash에서 실행한다. 팀 키(../signing/)와 watch/local.properties(sdk.dir)가 있어야 한다.
# 커밋하지 않은 변경이 있으면 멈춘다(이름의 커밋과 내용이 어긋나지 않게).
set -euo pipefail

case "${1:-}" in
  "") ;;
  -h|--help) sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
  *) echo "모르는 옵션: $1 (--help)" >&2; exit 2 ;;
esac

fail() { echo "✗ $*" >&2; exit 1; }
step() { echo; echo "▶ $*"; }

# 저장소 안 어느 폴더에서 실행해도 저장소 맨 위에서 작업한다.
REPO_DIR="$(git rev-parse --show-toplevel 2>/dev/null)" || fail "저장소 폴더 안에서 실행하세요."
cd "$REPO_DIR"

APK_DIR="${SAFESHIFT_APK_DIR:-$REPO_DIR/../repo_밖_보관}"
SIGNING_DIR="$REPO_DIR/../signing"
BUILT_APK="$REPO_DIR/watch/app/build/outputs/apk/release/app-release.apk"

# Windows Git Bash에서는 gradlew.bat을 쓴다(gradlew도 돌지만 줄 끝 문자 문제를 피하려고).
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) GRADLEW="./gradlew.bat" ;;
  *) GRADLEW="./gradlew" ;;
esac

sha256_of() {
  if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1
  else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

# Android SDK build-tools에서 가장 높은 버전의 도구를 찾는다(apksigner, aapt2). 없으면 빈 값.
# watch/local.properties의 sdk.dir을 먼저 본다(워치 빌드는 그 값을 쓰므로).
find_build_tool() {
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}" dir name
  if [[ -z "$sdk" && -f watch/local.properties ]]; then
    # local.properties는 Windows 경로를 C\:\\Users\\… 처럼 이스케이프해 적으므로 풀어서 쓴다.
    sdk="$(sed -n 's/^sdk\.dir=//p' watch/local.properties | sed 's#\\:#:#g; s#\\\\#/#g' | tr -d '\r')"
  fi
  [[ -n "$sdk" && -d "$sdk/build-tools" ]] || return 0
  for dir in $(ls -1 "$sdk/build-tools" | sort -t. -k1,1nr -k2,2nr -k3,3nr); do
    for name in "$1" "$1.bat" "$1.exe"; do
      [[ -f "$sdk/build-tools/$dir/$name" ]] && { echo "$sdk/build-tools/$dir/$name"; return 0; }
    done
  done
  # 못 찾아도 성공으로 끝낸다(set -e에 걸려 확인 단계 중간에 끝나지 않게, 폰 스크립트와 같음).
  return 0
}

step "저장소 상태 확인"
if [[ -n "$(git status --porcelain --untracked-files=no)" ]]; then
  git status --short --untracked-files=no
  fail "커밋하지 않은 변경이 있습니다. 커밋하거나 되돌린 뒤 다시 실행하세요."
fi
[[ -f "$SIGNING_DIR/key.properties" ]] || fail "팀 키가 없습니다: $SIGNING_DIR/key.properties (docs/setup.md)"
[[ -f watch/local.properties ]] || fail "watch/local.properties(sdk.dir)가 없습니다. Android Studio로 한 번 열거나 직접 만드세요(CLAUDE.md)."
COMMIT="$(git rev-parse --short HEAD)"
BRANCH="$(git rev-parse --abbrev-ref HEAD)"
echo "커밋 $COMMIT ($BRANCH)"
[[ "$BRANCH" == "main" ]] || echo "※ main이 아닙니다. 나눠 줄 APK는 최신 main으로 만드세요."

# JDK 21인지 본다. 이 팀 PC 중에는 기본 JAVA_HOME이 JDK 17인 곳이 있어 Gradle이 엉뚱한 JDK로 돌 수 있다.
JAVA_BIN="java"
[[ -n "${JAVA_HOME:-}" ]] && JAVA_BIN="$JAVA_HOME/bin/java"
JAVA_VER="$("$JAVA_BIN" -version 2>&1 | head -1 || true)"
[[ "$JAVA_VER" == *'"21'* ]] || fail "JDK 21이 아닙니다($JAVA_VER). JAVA_HOME을 JDK 21로 두고 다시 실행하세요."
echo "JDK      $JAVA_VER"

# 버전은 build.gradle.kts의 versionName을 읽는다(워치 버전은 폰과 따로 올린다).
VERSION="$(sed -n 's/^[[:space:]]*versionName = "\(.*\)"/\1/p' watch/app/build.gradle.kts | head -1)"
[[ -n "$VERSION" ]] || fail "watch/app/build.gradle.kts에서 versionName을 읽지 못했습니다."

OUT_APK="$APK_DIR/HALO-watch-$VERSION-$COMMIT.apk"
[[ -e "$OUT_APK" ]] && fail "이미 있습니다: $OUT_APK (같은 커밋을 다시 만들려면 그 파일을 직접 옮기거나 지운 뒤 실행하세요)"

step "워치 release 빌드 (versionName $VERSION)"
( cd watch && "$GRADLEW" :app:assembleRelease )
[[ -f "$BUILT_APK" ]] || fail "빌드는 끝났지만 $BUILT_APK 가 없습니다."

step "보관 폴더로 복사"
mkdir -p "$APK_DIR"
cp "$BUILT_APK" "$OUT_APK"
echo "✓ $OUT_APK"

step "확인"
SIZE="$(wc -c < "$OUT_APK" | tr -d ' ')"
SHA="$(sha256_of "$OUT_APK")"
echo "크기     $SIZE 바이트"
echo "SHA-256  $SHA"

APKSIGNER="$(find_build_tool apksigner)"
if [[ -n "$APKSIGNER" ]]; then
  CERT="$("$APKSIGNER" verify --print-certs "$OUT_APK" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')"
  echo "서명     인증서 SHA-256 ${CERT:-확인 실패} (팀 키는 013f471a…0e24e8, 폰과 같아야 워치↔폰 통신이 된다)"
else
  echo "서명     apksigner가 없어 확인하지 못함(Android SDK build-tools 필요)"
fi

# debuggable이 없어야 화면 미리보기가 빠진다(HaloFeatures.isDebuggable).
AAPT2="$(find_build_tool aapt2)"
if [[ -n "$AAPT2" ]]; then
  if [[ "$("$AAPT2" dump badging "$OUT_APK" 2>/dev/null | grep -c "application-debuggable" || true)" -gt 0 ]]; then
    echo "✗ debuggable이 켜져 있습니다. 화면 미리보기가 보이는 APK입니다." >&2
  else
    echo "debuggable 없음(화면 미리보기 빠짐)"
  fi
else
  echo "debuggable aapt2가 없어 확인하지 못함"
fi

if [[ -z "${SAFESHIFT_APK_DIR:-}" ]]; then SHOWN_APK="Project_3/repo_밖_보관/HALO-watch-$VERSION-$COMMIT.apk"; else SHOWN_APK="$OUT_APK"; fi
echo
echo "progress-log에 붙일 줄:"
echo "  \`$COMMIT\`에서 워치 \`:app:assembleRelease\`(versionName $VERSION, ${SIZE}바이트, SHA-256 \`$SHA\`). 보관: \`$SHOWN_APK\`"
