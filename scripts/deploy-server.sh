#!/usr/bin/env bash
# 클라우드 VM의 공용 서버를 최신 main으로 바꾼다(docs/deploy.md "7. 업데이트").
#
#   scripts/deploy-server.sh             검사 → 빌드(웹+서버, 테스트 포함) → 확인 질문 → 올리기 → 재시작 → health 확인
#   scripts/deploy-server.sh --dry-run   검사와 빌드, 배포된 커밋과 비교까지만 한다(VM은 읽기만 함)
#   scripts/deploy-server.sh --rollback  바로 전 jar(server.prev.jar)로 되돌린다
#
# 환경 변수(없으면 기본값):
#   SAFESHIFT_DOMAIN   서버 주소(기본 54-116-227-19.sslip.io)
#   SAFESHIFT_SSH      SSH 대상(기본 ubuntu@54.116.227.19)
#   SAFESHIFT_SSH_KEY  SSH 키 파일(기본 ~/keys/LightsailDefaultKey-ap-northeast-2.pem, 없으면 ssh 설정을 따름)
#
# macOS·Linux 터미널이나 Windows의 Git Bash에서 실행한다. 비밀 값(DB, JWT_SECRET, Firebase 키)은 다루지 않는다.
# 그 값은 VM의 /etc/safeshift/에만 있고, 이 스크립트는 jar만 바꾼다.
set -euo pipefail

DOMAIN="${SAFESHIFT_DOMAIN:-54-116-227-19.sslip.io}"
SSH_TARGET="${SAFESHIFT_SSH:-ubuntu@54.116.227.19}"
SSH_KEY="${SAFESHIFT_SSH_KEY:-$HOME/keys/LightsailDefaultKey-ap-northeast-2.pem}"
MIGRATIONS="server/src/main/resources/db"   # V 파일(migration)과 시드(seed-local)
HEALTH_URL="https://$DOMAIN/api/health"
HEALTH_WAIT_SECONDS=120

MODE="deploy"
case "${1:-}" in
  "") ;;
  --dry-run) MODE="dry-run" ;;
  --rollback) MODE="rollback" ;;
  -h|--help) sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
  *) echo "모르는 옵션: $1 (--dry-run, --rollback, --help)" >&2; exit 2 ;;
esac

SSH_OPTS=(-o BatchMode=yes -o ConnectTimeout=10)
if [[ -f "$SSH_KEY" ]]; then
  SSH_OPTS+=(-i "$SSH_KEY")
fi

fail() { echo "✗ $*" >&2; exit 1; }
step() { echo; echo "▶ $*"; }
remote() { ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "$@"; }

# 저장소 안 어느 폴더에서 실행해도 저장소 맨 위에서 작업한다.
REPO_DIR="$(git rev-parse --show-toplevel 2>/dev/null)" || fail "저장소 폴더 안에서 실행하세요."
cd "$REPO_DIR"

confirm() {
  local answer=""
  # 입력이 없으면(터미널이 아닌 곳에서 실행) 아니오로 본다.
  read -r -p "$1 [y/N] " answer || true
  [[ "$answer" == "y" || "$answer" == "Y" ]] || fail "멈췄습니다. 아무것도 바꾸지 않았습니다."
}

# 배포된 서버가 응답하고 DB가 붙었는지 본다. 켜지는 데 20~40초 걸린다.
wait_for_health() {
  local waited=0 body
  while (( waited < HEALTH_WAIT_SECONDS )); do
    body="$(curl -fsS --max-time 5 "$HEALTH_URL" 2>/dev/null || true)"
    if [[ "$body" == *'"db":"UP"'* ]]; then
      echo "✓ $HEALTH_URL → $body (${waited}초)"
      return 0
    fi
    sleep 5
    waited=$((waited + 5))
  done
  return 1
}

show_failure_log() {
  echo
  echo "서버 로그(마지막 60줄):"
  remote "sudo journalctl -u safeshift -n 60 --no-pager" || true
}

# 두 커밋 사이에 바뀐 V 파일·시드를 보인다. 서버가 켜질 때 공용 DB에 바로 적용된다.
migration_changes() {
  local from="$1" to="$2"
  git diff --name-status "$from" "$to" -- "$MIGRATIONS"
}

step "VM 접속 확인 ($SSH_TARGET)"
remote "test -f /opt/safeshift/server.jar" || fail "VM에 접속하지 못했거나 /opt/safeshift/server.jar가 없습니다. SAFESHIFT_SSH, SAFESHIFT_SSH_KEY를 확인하세요."
DEPLOYED="$(remote "cat /opt/safeshift/DEPLOYED_COMMIT 2>/dev/null" || true)"
echo "지금 배포된 커밋: ${DEPLOYED:-(기록 없음)}"

if [[ "$MODE" == "rollback" ]]; then
  PREVIOUS="$(remote "cat /opt/safeshift/DEPLOYED_COMMIT.prev 2>/dev/null" || true)"
  remote "test -f /opt/safeshift/server.prev.jar" || fail "되돌릴 server.prev.jar가 없습니다."
  echo "되돌릴 커밋: ${PREVIOUS:-(기록 없음)}"
  if [[ -n "$DEPLOYED" && -n "$PREVIOUS" ]]; then
    git fetch -q origin main || true
    CHANGES="$(migration_changes "$PREVIOUS" "$DEPLOYED" 2>/dev/null || echo "(비교 못 함: 커밋을 찾지 못했습니다)")"
    if [[ -n "$CHANGES" ]]; then
      echo
      echo "⚠ 두 커밋 사이에 V 파일·시드가 바뀌었습니다:"
      echo "$CHANGES"
      echo "새 V 파일이 이미 공용 DB에 적용됐다면 옛 jar는 켜지지 않거나 오동작합니다(docs/deploy.md \"7. 업데이트\")."
      echo "그때는 되돌리지 말고 고친 코드로 다시 배포하세요."
    fi
  else
    echo "⚠ 커밋 기록이 없어 V 파일 변경을 확인하지 못했습니다."
  fi
  confirm "server.prev.jar로 되돌리고 서버를 다시 켤까요?"
  step "되돌리기"
  remote "set -e
    cd /opt/safeshift
    sudo mv server.jar server.failed.jar
    sudo cp server.prev.jar server.jar
    sudo chown safeshift:safeshift server.jar
    if [ -f DEPLOYED_COMMIT.prev ]; then sudo cp DEPLOYED_COMMIT.prev DEPLOYED_COMMIT; else sudo rm -f DEPLOYED_COMMIT; fi
    sudo systemctl restart safeshift"
  wait_for_health || { show_failure_log; fail "되돌린 서버도 health가 200이 아닙니다."; }
  echo "되돌렸습니다. 실패한 jar는 VM의 /opt/safeshift/server.failed.jar에 남아 있습니다. 팀 채널에 알려 주세요."
  exit 0
fi

step "최신 main인지 확인 (bootRunShared와 같은 조건)"
BRANCH="$(git rev-parse --abbrev-ref HEAD)"
[[ "$BRANCH" == "main" ]] || fail "main에서만 배포합니다. 지금 브랜치: $BRANCH"
git fetch -q origin main || fail "origin/main을 받지 못했습니다. 네트워크를 확인하세요."
HEAD_COMMIT="$(git rev-parse HEAD)"
[[ "$HEAD_COMMIT" == "$(git rev-parse origin/main)" ]] || fail "로컬 main이 origin/main과 다릅니다. git pull 후 다시 실행하세요."
CHANGES_IN_TREE="$(git status --porcelain --untracked-files=all)"
[[ -z "$CHANGES_IN_TREE" ]] || fail "커밋하지 않은 변경이나 새 파일이 있습니다.
$CHANGES_IN_TREE"
# .gitignore에 걸린 파일도 server/src 안에 있으면 jar에 실린다. 웹 빌드 결과(static/)는 아래에서 새로 만들므로 뺀다.
IGNORED="$(git status --porcelain --ignored --untracked-files=all -- server/src | grep -v '^!! server/src/main/resources/static/' || true)"
[[ -z "$IGNORED" ]] || fail "server/src 안에 git이 관리하지 않는 파일이 있습니다.
$IGNORED"
echo "✓ main $(git log -1 --format='%h %s')"

# 같은 커밋을 다시 배포할 때는 백업을 덮어쓰지 않는다. 덮어쓰면 server.prev.jar도 지금 jar가 되어
# 진짜 바로 전 버전으로 되돌릴 수 없다(PR #176 리뷰).
KEEP_BACKUP=0
if [[ "$DEPLOYED" == "$HEAD_COMMIT" ]]; then
  echo "이미 이 커밋이 배포돼 있습니다."
  [[ "$MODE" == "dry-run" ]] && exit 0
  confirm "그래도 다시 배포할까요? (바로 전 버전 백업은 그대로 둡니다)"
  KEEP_BACKUP=1
fi

step "배포된 커밋과 비교"
if [[ -n "$DEPLOYED" ]] && git cat-file -e "$DEPLOYED^{commit}" 2>/dev/null; then
  git log --oneline "$DEPLOYED..$HEAD_COMMIT" | sed 's/^/  /'
  CHANGES="$(migration_changes "$DEPLOYED" "$HEAD_COMMIT")"
  if [[ -n "$CHANGES" ]]; then
    echo
    echo "⚠ V 파일·시드가 바뀌었습니다. 서버가 켜질 때 공용 DB에 바로 적용되고, 적용한 뒤에는 옛 jar로 되돌릴 수 없습니다:"
    echo "$CHANGES" | sed 's/^/  /'
    echo "수집 시험과 겹치지 않게 팀 채널에 배포 시각을 알렸는지 확인하세요(server/README.md \"공용 DB 규칙\")."
  else
    echo "V 파일·시드 변경 없음(jar만 바뀜)."
  fi
else
  echo "⚠ 배포된 커밋 기록이 없거나(${DEPLOYED:-기록 없음}) 이 저장소에 그 커밋이 없어 V 파일 변경을 비교하지 못했습니다."
  echo "  처음 쓰는 경우라면 스크립트 없이 배포했던 서버입니다. 그 뒤에 V 파일이 추가됐는지 직접 확인하세요."
  echo "  최근 V 파일: $(ls "$MIGRATIONS/migration" | sort -V | tail -1)"
fi

step "빌드: 관리자 웹"
(cd web && npm ci --silent && npm run build --silent)

step "빌드: 서버(테스트 포함)"
rm -f server/build/libs/*.jar
(cd server && ./gradlew --quiet test bootJar)
JAR="$(ls server/build/libs/*.jar | grep -v -- '-plain\.jar$' | head -1)"
[[ -f "$JAR" ]] || fail "jar를 찾지 못했습니다(server/build/libs)."
# jar 안의 파일 목록. Windows Git Bash에는 보통 unzip이 없어 JDK의 jar 명령을 쓴다(PR #176 리뷰).
list_jar() {
  if command -v unzip > /dev/null; then
    unzip -l "$1"
  elif command -v jar > /dev/null; then
    jar tf "$1"
  elif [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/jar" ]]; then
    "$JAVA_HOME/bin/jar" tf "$1"
  else
    return 1
  fi
}
if JAR_FILES="$(list_jar "$JAR")"; then
  # grep -q는 먼저 끝나 앞 명령이 SIGPIPE로 실패할 수 있어(pipefail) 변수에 담아 본다.
  grep "BOOT-INF/classes/static/index.html" <<< "$JAR_FILES" > /dev/null || fail "jar에 관리자 웹(static/index.html)이 없습니다."
else
  echo "⚠ unzip과 jar 명령이 없어 jar 안의 관리자 웹을 확인하지 못했습니다. 배포 뒤 https://$DOMAIN/ 이 열리는지 직접 보세요."
fi
echo "✓ $JAR ($(du -h "$JAR" | cut -f1))"

if [[ "$MODE" == "dry-run" ]]; then
  echo
  echo "--dry-run: 여기서 멈춥니다. VM은 바꾸지 않았습니다."
  exit 0
fi

echo
# 변수 바로 뒤에 한글이 오면 bash가 이름의 일부로 읽으므로(UTF-8 로케일, "DOMAIN에: unbound variable") 중괄호로 감싼다.
confirm "$(git rev-parse --short HEAD)를 ${DOMAIN}에 배포하고 서버를 다시 켤까요? (켜지는 동안 30초쯤 접속이 끊깁니다)"

step "올리기"
scp "${SSH_OPTS[@]}" -q "$JAR" "$SSH_TARGET:/tmp/server.jar"

step "바꾸기와 재시작"
remote "set -e
  cd /opt/safeshift
  if [ '$KEEP_BACKUP' != 1 ]; then
    sudo cp server.jar server.prev.jar
    if [ -f DEPLOYED_COMMIT ]; then sudo cp DEPLOYED_COMMIT DEPLOYED_COMMIT.prev; else sudo rm -f DEPLOYED_COMMIT.prev; fi
  fi
  sudo mv /tmp/server.jar server.jar
  echo '$HEAD_COMMIT' | sudo tee DEPLOYED_COMMIT > /dev/null
  sudo chown safeshift:safeshift server.jar server.prev.jar DEPLOYED_COMMIT
  sudo systemctl restart safeshift"

step "health 확인 (최대 ${HEALTH_WAIT_SECONDS}초)"
if ! wait_for_health; then
  show_failure_log
  fail "서버가 health 200을 내지 않습니다. 로그를 보고, V 파일 변경이 없었다면 scripts/deploy-server.sh --rollback으로 되돌리세요."
fi

echo
echo "배포했습니다: $(git log -1 --format='%h %s')"
echo "팀 채널에 알리고, 폰 끊김 시험은 서버가 켜지고 3분 뒤에 하세요(docs/deploy.md \"5. 확인\")."
