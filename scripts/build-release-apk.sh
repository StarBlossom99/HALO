#!/usr/bin/env bash
# 현장 폰에 깔 release APK를 만들어 저장소 밖에 보관한다(docs/deploy.md "6. 앱 주소 바꾸기").
#
#   scripts/build-release-apk.sh              검사 → analyze·test → release 빌드 → 보관 폴더로 복사 → 크기·SHA-256·서명 출력
#   scripts/build-release-apk.sh --skip-tests analyze·test를 건너뛴다(같은 커밋에서 이미 통과했을 때만)
#   scripts/build-release-apk.sh --demo       발표·시연용 시연판(DEMO_BUILD=true, '내 정보' 시험용 메뉴 숨김, C-16)
#                                             --skip-tests와 함께 쓸 수 있다
#
# 결과: <보관 폴더>/HALO-release-<짧은 커밋>.apk(시연판은 HALO-demo-<짧은 커밋>.apk).
# 같은 이름이 이미 있으면 덮어쓰지 않고 멈춘다.
#
# 빌드는 저장소가 아닌 고정 폴더(macOS·Linux /tmp/safeshift-build, Windows C:/safeshift-build)에 지금 커밋을
# git worktree로 꺼내서 한다. Dart 컴파일 결과(libapp.so)에 빌드 폴더의 절대 경로가 들어가므로, 저장소에서 빌드하면
# 빌드한 사람의 PC 경로(사용자 이름 포함)가 배포 APK에 남기 때문이다. 모든 PC가 같은 경로를 쓰니 같은 커밋·같은
# Flutter 버전이면 같은 libapp.so가 나오기를 기대할 수 있다. 끝나면 그 폴더를 지운다.
#
# 환경 변수(없으면 기본값):
#   SAFESHIFT_DOMAIN   앱에 넣을 서버 주소(기본 54-116-227-19.sslip.io, https로 붙음)
#   SAFESHIFT_APK_DIR  보관 폴더(기본 저장소 옆 ../repo_밖_보관, 없으면 만든다)
#
# macOS·Linux 터미널이나 Windows의 Git Bash에서 실행한다. 팀 키(../signing/)가 있어야 빌드된다.
# 커밋하지 않은 변경이 있으면 멈춘다. 빌드에는 커밋된 코드만 들어가므로 이름과 내용이 어긋나지 않게 한다.
set -euo pipefail

DOMAIN="${SAFESHIFT_DOMAIN:-54-116-227-19.sslip.io}"
API_BASE_URL="https://$DOMAIN"
SKIP_TESTS=0
# 1이면 시연판: --dart-define=DEMO_BUILD=true를 더해 '내 정보'의 시험용 메뉴(CSV 내보내기 등)를 뺀다.
DEMO=0

# 옵션은 순서와 상관없이 여러 개 받는다(예: --demo --skip-tests).
for arg in "$@"; do
  case "$arg" in
    --skip-tests) SKIP_TESTS=1 ;;
    --demo) DEMO=1 ;;
    -h|--help) sed -n '2,22p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "모르는 옵션: $arg (--skip-tests, --demo, --help)" >&2; exit 2 ;;
  esac
done

# flutter build에 넘길 값과 결과 파일 이름 앞부분. 시연판은 이름부터 달라 일반 배포 APK와 섞이지 않는다.
DEFINES=(--dart-define=API_BASE_URL="$API_BASE_URL")
APK_KIND="release"
if (( DEMO )); then
  DEFINES+=(--dart-define=DEMO_BUILD=true)
  APK_KIND="demo"
fi

fail() { echo "✗ $*" >&2; exit 1; }
step() { echo; echo "▶ $*"; }

# 저장소 안 어느 폴더에서 실행해도 저장소 맨 위에서 작업한다.
REPO_DIR="$(git rev-parse --show-toplevel 2>/dev/null)" || fail "저장소 폴더 안에서 실행하세요."
cd "$REPO_DIR"

APK_DIR="${SAFESHIFT_APK_DIR:-$REPO_DIR/../repo_밖_보관}"
SIGNING_DIR="$REPO_DIR/../signing"

# 빌드 폴더는 팀 모두 같은 경로를 쓴다(PC 경로가 APK에 남지 않고, 같은 커밋이면 같은 결과를 기대할 수 있게). 바꾸지 않는다.
IS_WINDOWS=0
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) IS_WINDOWS=1; BUILD_ROOT="/c/safeshift-build" ;;
  *) BUILD_ROOT="/tmp/safeshift-build" ;;
esac
BUILD_REPO="$BUILD_ROOT/HALO"
BUILD_MARK="$BUILD_ROOT/.made-by-build-release-apk"
BUILT_APK="$BUILD_REPO/phone/build/app/outputs/flutter-apk/app-release.apk"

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
  # 못 찾아도 성공으로 끝낸다. 마지막 [[ -f ]]의 실패를 돌려주면 호출한 줄이 set -e에 걸려 확인 단계 중간에 끝난다(PR #250 리뷰).
  return 0
}

step "저장소 상태 확인"
if [[ -n "$(git status --porcelain --untracked-files=no)" ]]; then
  git status --short --untracked-files=no
  fail "커밋하지 않은 변경이 있습니다. 커밋하거나 되돌린 뒤 다시 실행하세요."
fi
[[ -f "$SIGNING_DIR/key.properties" ]] || fail "팀 키가 없습니다: $SIGNING_DIR/key.properties (docs/setup.md)"
COMMIT="$(git rev-parse --short HEAD)"
BRANCH="$(git rev-parse --abbrev-ref HEAD)"
echo "커밋 $COMMIT ($BRANCH)"
[[ "$BRANCH" == "main" ]] || echo "※ main이 아닙니다. 현장 폰에 나눠 줄 APK는 최신 main으로 만드세요."

OUT_APK="$APK_DIR/HALO-$APK_KIND-$COMMIT.apk"
[[ -e "$OUT_APK" ]] && fail "이미 있습니다: $OUT_APK (같은 커밋을 다시 만들려면 그 파일을 직접 옮기거나 지운 뒤 실행하세요)"

# 이 스크립트가 만든 빌드 폴더만 지운다. 다른 것이 있으면 손대지 않고 멈춘다.
remove_build_root() {
  git -C "$REPO_DIR" worktree remove --force "$BUILD_REPO" >/dev/null 2>&1 || true
  # Windows의 signing은 정션이다. rm -rf가 정션 안(팀 키 원본)까지 지우지 않게 먼저 rmdir로 정션만 끊고, 실패하면 지우지 않는다.
  if (( IS_WINDOWS )) && [[ -e "$BUILD_ROOT/signing" ]]; then
    cmd //c rmdir "$(cygpath -w "$BUILD_ROOT/signing")" >/dev/null 2>&1 || {
      echo "✗ $BUILD_ROOT/signing 정션을 끊지 못해 빌드 폴더를 지우지 않았습니다. 탐색기에서 $BUILD_ROOT 를 지우세요." >&2
      return 0
    }
  fi
  rm -rf "$BUILD_ROOT"
  git -C "$REPO_DIR" worktree prune
}
if [[ -e "$BUILD_ROOT" ]]; then
  [[ -f "$BUILD_MARK" ]] || fail "$BUILD_ROOT 가 이미 있고 이 스크립트가 만든 폴더가 아닙니다. 확인하고 옮긴 뒤 다시 실행하세요."
  remove_build_root
  [[ ! -e "$BUILD_ROOT" ]] || fail "지난 빌드 폴더 $BUILD_ROOT 를 지우지 못했습니다."
fi

step "빌드 폴더 준비 ($BUILD_REPO)"
mkdir -p "$BUILD_ROOT"
touch "$BUILD_MARK"
trap remove_build_root EXIT
git worktree add --detach "$BUILD_REPO" HEAD
# Gradle은 phone/android 기준 ../../../signing에서 팀 키를 찾는다. 팀 키를 복사하지 않고 원본을 가리키게 한다.
# Windows Git Bash의 ln -s는 복사가 되어, 창을 닫는 등으로 정리가 안 되면 키 사본이 남으므로 디렉터리 정션을 쓴다.
if (( IS_WINDOWS )); then
  # Git Bash는 /로 시작하는 인자를 경로로 바꿔 /J가 J:\가 되므로 //J로 쓴다(PR #250 Windows 시험).
  cmd //c mklink //J "$(cygpath -w "$BUILD_ROOT/signing")" "$(cygpath -w "$(cd "$SIGNING_DIR" && pwd)")" >/dev/null \
    || fail "팀 키 정션을 만들지 못했습니다($BUILD_ROOT/signing)."
else
  ln -s "$(cd "$SIGNING_DIR" && pwd)" "$BUILD_ROOT/signing"
fi

cd "$BUILD_REPO/phone"
flutter pub get

if (( SKIP_TESTS )); then
  step "analyze·test 건너뜀(--skip-tests)"
else
  step "flutter analyze"
  flutter analyze
  step "flutter test"
  flutter test
fi

step "release 빌드 (${DEFINES[*]})"
flutter build apk --release "${DEFINES[@]}"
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
  # libapp.so에 남은 파일 경로가 모두 빌드 폴더 것인지 본다(PC 경로·사용자 이름이 없어야 함).
  PATHS="$(for abi in arm64-v8a armeabi-v7a x86_64; do
    unzip -p "$OUT_APK" "lib/$abi/libapp.so" 2>/dev/null | LC_ALL=C grep -ao 'file:///[[:graph:]]\{2,\}' || true
  done | sort -u)"
  OTHER="$(grep -v 'safeshift-build/HALO/' <<< "$PATHS" || true)"
  if [[ -z "$OTHER" ]]; then
    echo "PC 경로  없음(libapp.so 경로 $(grep -c . <<< "$PATHS" || true)개 모두 빌드 폴더)"
  else
    echo "✗ libapp.so에 빌드 폴더가 아닌 경로가 있습니다. 나눠 주기 전에 확인하세요:" >&2
    echo "$OTHER" >&2
  fi
  # 시연판이 맞는지 본다. 숨긴 시험용 화면(상태 엔진 디버그·워치 디버그)에만 있는 글자 '디버그'는 DEMO_BUILD면
  # 컴파일 때 통째로 빠진다. Dart는 한글 문자열을 UTF-16LE로 넣으므로 그 바이트(14 b5 84 bc f8 ad)로 찾는다.
  # 2026-12-14 확인: 일반 release(e327c44)에는 2곳, 시연판(ca858c5)에는 0곳.
  DEBUG_TEXT="$(printf '\x14\xb5\x84\xbc\xf8\xad')"
  DEBUG_HITS="$(unzip -p "$OUT_APK" lib/arm64-v8a/libapp.so 2>/dev/null | LC_ALL=C grep -ac "$DEBUG_TEXT" || true)"
  if (( DEMO )); then
    if [[ "$DEBUG_HITS" -eq 0 ]]; then echo "시연판   시험용 메뉴 빠짐('디버그' 0곳)"
    else echo "✗ 시연판인데 시험용 메뉴 글자('디버그')가 ${DEBUG_HITS}곳 남아 있습니다. 나눠 주기 전에 확인하세요." >&2; fi
  else
    echo "시연판   아님(시험용 메뉴 있음, '디버그' ${DEBUG_HITS}곳)"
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

# 기본 보관 폴더면 PC마다 다른 앞부분을 빼고 적는다. SAFESHIFT_APK_DIR로 바꿨으면 실제 위치를 적는다.
if [[ -z "${SAFESHIFT_APK_DIR:-}" ]]; then SHOWN_APK="Project_3/repo_밖_보관/HALO-$APK_KIND-$COMMIT.apk"; else SHOWN_APK="$OUT_APK"; fi
echo
echo "progress-log에 붙일 줄:"
echo "  \`$COMMIT\`에서 \`flutter build apk --release ${DEFINES[*]}\`(${SIZE}바이트, SHA-256 \`$SHA\`). 보관: \`$SHOWN_APK\`"
