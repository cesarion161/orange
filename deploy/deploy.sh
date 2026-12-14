#!/usr/bin/env bash
# Deploys orange to the VPS (remote-first spec R3): builds the jar here, copies it with the deploy
# files and the worker image's files, sends the secrets, and runs setup.sh there as root. Idempotent:
# rerun it for every new version. Nothing host-specific lives in the repo; the host is an SSH alias.
#
# It deploys only what is on GitHub (R7 spec §5.3, builder's call R7-3): a clean tree whose head is on
# origin/orange-e2e-base. After a healthy deploy it writes the head to /opt/orange/DEPLOYED and a deploys row
# (status laptop) through the supervisor's psql path, so orange counts it as deployed.
#
#   deploy/deploy.sh [--check-only] [host]        (default host: orange-vps)
#   --check-only: only the refusals, then exit (0: this tree may be deployed)
set -euo pipefail
CHECK_ONLY=0
HOST=orange-vps
for arg in "$@"; do
  case "$arg" in
    --check-only) CHECK_ONLY=1 ;;
    -*) echo "deploy: unknown option $arg" >&2; exit 2 ;;
    *) HOST=$arg ;;
  esac
done
ROOT=$(cd "$(dirname "$0")/.." && pwd)
BASE=orange-e2e-base
# The supervisor's own way to Postgres (deploy/vps/orange-deployer), run on the host.
PSQL="docker exec -i orange-postgres-1 psql -U orange -d orange -v ON_ERROR_STOP=1 -At -X -q"

refuse() { echo "deploy: refused: $*" >&2; exit 1; }
echo "== the head"
# Everything the build would read is committed: no change to a tracked file, no untracked file.
dirty=$(git -C "$ROOT" status --porcelain)
[ -z "$dirty" ] || refuse "the tree is not clean (commit or remove these first):"$'\n'"$dirty"
git -C "$ROOT" fetch -q origin "+refs/heads/$BASE:refs/remotes/origin/$BASE" \
  || refuse "could not fetch $BASE from origin"
HEAD_SHA=$(git -C "$ROOT" rev-parse --verify HEAD)
[[ $HEAD_SHA =~ ^[0-9a-f]{40}$ ]] || refuse "HEAD is not a commit id: $HEAD_SHA"
git -C "$ROOT" merge-base --is-ancestor HEAD origin/orange-e2e-base \
  || refuse "HEAD ${HEAD_SHA:0:7} is not on origin/$BASE: push it (and merge it there) first"
echo "ok    ${HEAD_SHA:0:7}, clean and on origin/$BASE"
if [ "$CHECK_ONLY" = 1 ]; then exit 0; fi

echo "== building the jar"
(cd "$ROOT/orange" && ./gradlew -q bootJar)
JAR=$(ls "$ROOT"/orange/build/libs/orange-*.jar | grep -v -- '-plain' | head -1)
[ -f "$JAR" ] || { echo "deploy: no jar" >&2; exit 1; }

echo "== copying to $HOST"
ssh "$HOST" 'mkdir -p /opt/orange/deploy /opt/orange/worker'
# root runs and builds from these: copied without owner or group, so they are root's, not this machine's uid (macOS rsync has no --chown).
rsync -rlpt --delete "$ROOT/deploy/vps/" "$HOST:/opt/orange/deploy/"
rsync -rlpt --delete "$ROOT/orange/worker/" "$HOST:/opt/orange/worker/"
rsync -rlpt "$JAR" "$HOST:/opt/orange/orange.jar.new"

echo "== secrets"
"$ROOT/deploy/push-secrets.sh" "$HOST" --no-restart

echo "== setup"
# The time zone quiet hours and brief times are read in: the laptop's own.
ZONE=$(readlink /etc/localtime 2>/dev/null | sed 's|.*/zoneinfo/||' || true)
OUT=$(mktemp); trap 'rm -f "$OUT"' EXIT
ssh "$HOST" "ORANGE_ZONE='$ZONE' bash /opt/orange/deploy/setup.sh" | tee "$OUT" || { echo "deploy: setup failed" >&2; exit 1; }
URL=$(sed -n 's/^public-url: //p' "$OUT")

echo "== the record"
# setup.sh succeeded, so the jar of HEAD_SHA runs healthy there. The head goes into /opt/orange/DEPLOYED (root's,
# 0644) and into a laptop row (of no project: it counts for every project), through the supervisor's psql path with
# the head bound by -v. HEAD_SHA is 40 hex characters, checked above, so it is safe in the remote command line.
# shellcheck disable=SC2029  # expanded here on purpose
ssh "$HOST" "umask 022 && printf '%s\n' $HEAD_SHA > /opt/orange/DEPLOYED.new && chown root:root /opt/orange/DEPLOYED.new \
  && chmod 0644 /opt/orange/DEPLOYED.new && mv -f /opt/orange/DEPLOYED.new /opt/orange/DEPLOYED \
  && $PSQL -v head=$HEAD_SHA" <<'SQL' || { echo "deploy: the deploy is healthy, but its record could not be written" >&2; exit 1; }
INSERT INTO deploys (project_id, head_sha, status, note)
VALUES (NULL, :'head', 'laptop', 'deployed from the laptop by deploy.sh');
SQL
echo "ok    deployed ${HEAD_SHA:0:7}"

echo "== from this machine, over the tailnet"
code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 15 "$URL/api/ready" || true)
if [ "$code" = 200 ]; then echo "ok    $URL answers"; else echo "FAIL  $URL/api/ready gave $code" >&2; exit 1; fi
