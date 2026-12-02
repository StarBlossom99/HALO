#!/usr/bin/env bash
# 현장 폰에 깔 release APK를 만들어 저장소 밖에 보관한다(docs/deploy.md "6. 앱 주소 바꾸기").
#
#   scripts/build-release-apk.sh              검사 → analyze·test → release 빌드 → 보관 폴더로 복사 → 크기·SHA-256·서명 출력
#   scripts/build-release-apk.sh --skip-tests analyze·test를 건너뛴다(같은 커밋에서 이미 통과했을 때만)
#
# 결과: <보관 폴더>/HALO-release-<짧은 커밋>.apk. 같은 이름이 이미 있으면 덮어쓰지 않고 멈춘다.
#
# 환경 변수(없으면 기본값):
#   SAFESHIFT_DOMAIN   앱에 넣을 서버 주소(기본 54-116-227-19.sslip.io, https로 붙음)
#   SAFESHIFT_APK_DIR  보관 폴더(기본 저장소 옆 ../repo_밖_보관, 없으면 만든다)
#
# macOS·Linux 터미널이나 Windows의 Git Bash에서 실행한다. 팀 키(../signing/)가 있어야 빌드된다.
# 커밋하지 않은 변경이 있으면 멈춘다. APK 이름의 커밋과 실제 코드가 같아야 하기 때문이다.
set -euo pipefail

DOMAIN="${SAFESHIFT_DOMAIN:-54-116-227-19.sslip.io}"
API_BASE_URL="https://$DOMAIN"
SKIP_TESTS=0

case "${1:-}" in
  "") ;;
  --skip-tests) SKIP_TESTS=1 ;;
  -h|--help) sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
  *) echo "모르는 옵션: $1 (--skip-tests, --help)" >&2; exit 2 ;;
esac

fail() { echo "✗ $*" >&2; exit 1; }
step() { echo; echo "▶ $*"; }

# 저장소 안 어느 폴더에서 실행해도 저장소 맨 위에서 작업한다.
REPO_DIR="$(git rev-parse --show-toplevel 2>/dev/null)" || fail "저장소 폴더 안에서 실행하세요."
cd "$REPO_DIR"

APK_DIR="${SAFESHIFT_APK_DIR:-$REPO_DIR/../repo_밖_보관}"
BUILT_APK="phone/build/app/outputs/flutter-apk/app-release.apk"

command -v flutter >/dev/null || fail "flutter를 찾지 못했습니다. Flutter SDK의 bin을 PATH에 넣으세요(docs/setup.md 2절)."

sha256_of() {
  if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1
  else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

# Android SDK build-tools에서 가장 높은 버전의 도구를 찾는다(apksigner, aapt2). 없으면 빈 값.
find_build_tool() {
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}" dir name
  if [[ -z "$sdk" ]]; then
    for dir in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" "${LOCALAPPDATA:-}/Android/Sdk"; do
      [[ -d "$dir" ]] && { sdk="$dir"; break; }
    done
  fi
  [[ -n "$sdk" && -d "$sdk/build-tools" ]] || return 0
  for dir in $(ls -1 "$sdk/build-tools" | sort -t. -k1,1nr -k2,2nr -k3,3nr); do
    for name in "$1" "$1.bat" "$1.exe"; do
      [[ -f "$sdk/build-tools/$dir/$name" ]] && { echo "$sdk/build-tools/$dir/$name"; return 0; }
    done
  done
}

step "저장소 상태 확인"
if [[ -n "$(git status --porcelain --untracked-files=no)" ]]; then
  git status --short --untracked-files=no
  fail "커밋하지 않은 변경이 있습니다. 커밋하거나 되돌린 뒤 다시 실행하세요."
fi
if [[ -n "$(git status --porcelain -- phone)" ]]; then
  git status --short -- phone
  fail "phone/ 안에 추적하지 않는 파일이 있습니다. APK에 들어갈 수 있으니 정리한 뒤 다시 실행하세요."
fi
COMMIT="$(git rev-parse --short HEAD)"
BRANCH="$(git rev-parse --abbrev-ref HEAD)"
echo "커밋 $COMMIT ($BRANCH)"
[[ "$BRANCH" == "main" ]] || echo "※ main이 아닙니다. 현장 폰에 나눠 줄 APK는 최신 main으로 만드세요."

OUT_APK="$APK_DIR/HALO-release-$COMMIT.apk"
[[ -e "$OUT_APK" ]] && fail "이미 있습니다: $OUT_APK (같은 커밋을 다시 만들려면 그 파일을 직접 옮기거나 지운 뒤 실행하세요)"

cd phone
flutter pub get

if (( SKIP_TESTS )); then
  step "analyze·test 건너뜀(--skip-tests)"
else
  step "flutter analyze"
  flutter analyze
  step "flutter test"
  flutter test
fi

step "release 빌드 (API_BASE_URL=$API_BASE_URL)"
rm -f "$REPO_DIR/$BUILT_APK"
flutter build apk --release --dart-define=API_BASE_URL="$API_BASE_URL"
cd "$REPO_DIR"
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

# 서버 주소가 Dart 코드(libapp.so)에 들어갔는지 본다.
if command -v unzip >/dev/null; then
  # grep -q는 찾자마자 끝나 unzip이 SIGPIPE로 실패하고 pipefail에 걸리므로, 끝까지 읽고 개수를 센다.
  if [[ "$(unzip -p "$OUT_APK" lib/arm64-v8a/libapp.so 2>/dev/null | LC_ALL=C grep -ac "$DOMAIN" || true)" -gt 0 ]]; then
    echo "서버 주소 libapp.so에 $DOMAIN 있음"
  else
    echo "✗ libapp.so에서 $DOMAIN 을 찾지 못했습니다. 나눠 주기 전에 확인하세요." >&2
  fi
else
  echo "서버 주소 unzip이 없어 확인하지 못함"
fi

APKSIGNER="$(find_build_tool apksigner)"
if [[ -n "$APKSIGNER" ]]; then
  CERT="$("$APKSIGNER" verify --print-certs "$OUT_APK" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')"
  echo "서명     인증서 SHA-256 ${CERT:-확인 실패} (팀 키는 013f471a…0e24e8)"
else
  echo "서명     apksigner가 없어 확인하지 못함(Android SDK build-tools 필요)"
fi

AAPT2="$(find_build_tool aapt2)"
if [[ -n "$AAPT2" ]]; then
  if [[ "$("$AAPT2" dump badging "$OUT_APK" 2>/dev/null | grep -c "application-debuggable" || true)" -gt 0 ]]; then
    echo "✗ debuggable이 켜져 있습니다. release APK가 아닙니다." >&2
  else
    echo "debuggable 없음"
  fi
fi

echo
echo "progress-log에 붙일 줄:"
echo "  \`$COMMIT\`에서 \`flutter build apk --release --dart-define=API_BASE_URL=$API_BASE_URL\`(${SIZE}바이트, SHA-256 \`$SHA\`). 보관: \`Project_3/repo_밖_보관/HALO-release-$COMMIT.apk\`"
