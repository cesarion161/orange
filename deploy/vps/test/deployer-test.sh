#!/usr/bin/env bash
# Tests of the supervisor, deploy/vps/orange-deployer (R7 spec §5.6, §7): one function per case, each on a
# directory of its own, against a fake systemctl, a fake health endpoint and ntfy (fakes/), Postgres in a
# container with orange's migrations applied (PG_CONTAINER: its id; psql, pg_dump and pg_restore are reached with
# docker exec, as on the VPS) and fake jars.
#
# Run by DeployerScriptIT (./gradlew test). By hand: PG_CONTAINER=<id> deploy/vps/test/deployer-test.sh [case...]
set -euo pipefail

: "${PG_CONTAINER:?the id of a Postgres container with the schema of orange, database and user orange}"
HERE=$(cd "$(dirname "$0")" && pwd)
DEPLOYER=$HERE/../orange-deployer
WORK=$(mktemp -d "${TMPDIR:-/tmp}/deployer-test.XXXXXX")
SERVER_STATE=$WORK/server
mkdir -p "$SERVER_STATE"
SERVER_PID=
cleanup() {
  [ -z "$SERVER_PID" ] || kill "$SERVER_PID" 2>/dev/null || true
  rm -rf "$WORK"
}
trap cleanup EXIT

python3 -I "$HERE/fakes/health-server.py" "$SERVER_STATE" &
SERVER_PID=$!
disown "$SERVER_PID"
for _ in $(seq 1 100); do [ -f "$SERVER_STATE/port" ] && break; sleep 0.1; done
PORT=$(cat "$SERVER_STATE/port")

db() { docker exec -i "$PG_CONTAINER" psql -U orange -d orange -v ON_ERROR_STOP=1 -X -q -At "$@"; }
new_uuid() { python3 -I -c 'import uuid; print(uuid.uuid4())'; }
new_head() { python3 -I -c 'import secrets; print(secrets.token_hex(20))'; }
sha() { python3 -I -c 'import hashlib, sys; print(hashlib.sha256(open(sys.argv[1], "rb").read()).hexdigest())' "$1"; }
mode() { python3 -I -c 'import os, sys; print(oct(os.stat(sys.argv[1]).st_mode & 0o777)[2:])' "$1"; }
jar() { # jar <path> <behaviour>: a fake Spring Boot jar the fake systemctl starts as <behaviour>
  python3 -I - "$1" "$2" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w") as z:
    z.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
    z.writestr("BOOT-INF/classes/x.txt", "x")
    z.writestr("behaviour", sys.argv[2])
PY
}

FAILED=0
CASE=
fail() { echo "FAIL [$CASE] $*"; FAILED=1; }
eq() { # eq <what> <expected> <actual>
  if [ "$2" = "$3" ]; then echo "ok   [$CASE] $1"; else fail "$1: expected '$2', got '$3'"; fi
}
has() { # has <what> <needle> <haystack>
  case "$3" in *"$2"*) echo "ok   [$CASE] $1" ;; *) fail "$1: '$2' not in '$3'" ;; esac
}
lacks() { # lacks <what> <needle> <haystack>
  case "$3" in *"$2"*) fail "$1: '$2' in '$3'" ;; *) echo "ok   [$CASE] $1" ;; esac
}

# fresh <old behaviour> <new behaviour> [has_migration]: a ready deploy of a new head, its hold, another setting,
# the old jar live; sets T, ID, HEAD, NEW_JAR, OLD_SHA.
fresh() {
  T=$(mktemp -d "$WORK/case.XXXXXX")
  mkdir -p "$T/opt" "$T/releases"
  : > "$SERVER_STATE/calls"
  : > "$SERVER_STATE/pushes"
  echo none > "$SERVER_STATE/health"
  ID=$(new_uuid)
  HEAD=$(new_head)
  jar "$T/opt/orange.jar" "$1"
  OLD_SHA=$(sha "$T/opt/orange.jar")
  NEW_JAR=$T/releases/$HEAD-${ID:0:8}.jar
  jar "$NEW_JAR" "$2"
  cat > "$T/orange.env" <<ENV
ORANGE_NTFY_URL=http://127.0.0.1:$PORT
ORANGE_NTFY_ATTENTION_TOPIC=orange-test-topic
ORANGE_NTFY_TOKEN=tk_test
ENV
  db -v id="$ID" -v head="$HEAD" -v jar="$NEW_JAR" -v sha="$(sha "$NEW_JAR")" -v mig="${3:-false}" <<'SQL'
DELETE FROM attention_items;
DELETE FROM deploys;
DELETE FROM settings;
DROP TABLE IF EXISTS deployer_marker;
INSERT INTO projects (name) VALUES ('orange-ai') ON CONFLICT (name) DO NOTHING;
INSERT INTO deploys (id, project_id, head_sha, status, has_migration, jar_path, jar_sha256)
SELECT :'id', id, :'head', 'ready', :'mig'::boolean, :'jar', :'sha' FROM projects WHERE name = 'orange-ai';
INSERT INTO settings (key, value) VALUES ('deploy_hold', jsonb_build_object('deploy_id', :'id', 'since', now()::text));
INSERT INTO settings (key, value) VALUES ('paused', '{"reason": "the user"}');
SQL
}

# tick [VAR=value...]: one run of the supervisor on this case's directories; its exit code in RC, stderr in $T/stderr
tick() {
  set +e
  env FAKE_STATE="$SERVER_STATE" PG_CONTAINER="$PG_CONTAINER" \
    ORANGE_DEPLOYER_PSQL="docker exec -i $PG_CONTAINER psql -U orange -d orange -v ON_ERROR_STOP=1 -At" \
    ORANGE_DEPLOYER_PSQL_ADMIN="docker exec -i $PG_CONTAINER psql -U orange -d postgres -v ON_ERROR_STOP=1 -At" \
    PG_DUMP="docker exec $PG_CONTAINER pg_dump -U orange -Fc orange" \
    PG_RESTORE="docker exec -i $PG_CONTAINER pg_restore -U orange -d orange --exit-on-error" \
    SYSTEMCTL="$HERE/fakes/systemctl" \
    HEALTH_URL="http://127.0.0.1:$PORT/actuator/health" STATUS_URL="http://127.0.0.1:$PORT/api/status" \
    HEALTH_WAIT=4 SOAK=1 HEALTH_POLL=0.2 \
    OPT="$T/opt" RELEASES_IN="$T/releases" DUMPS="$T/dumps" LOG="$T/log/deploys.log" LOCK="$T/lock" \
    ENV_FILE="$T/orange.env" \
    "$@" bash "$DEPLOYER" 2> "$T/stderr"
  RC=$?
  set -e
}

status() { db -v id="$ID" <<'SQL'
SELECT status FROM deploys WHERE id = :'id'
SQL
}
column() { db -v id="$ID" -v expr="$1" <<'SQL'
SELECT coalesce((:expr)::text, '') FROM deploys WHERE id = :'id'
SQL
}
hold() { db -c "SELECT coalesce(value->>'deploy_id', '') FROM settings WHERE key = 'deploy_hold'"; }
item() { db -v key="$1" <<'SQL'
SELECT kind || ' ' || urgency || ' ' || status FROM attention_items WHERE dedupe_key = :'key'
SQL
}
item_pushed() { db -v key="$1" <<'SQL'
SELECT CASE WHEN pushed_at IS NOT NULL THEN 'yes' ELSE 'no' END FROM attention_items WHERE dedupe_key = :'key'
SQL
}
calls() { tr '\n' ';' < "$SERVER_STATE/calls"; }
log_text() { cat "$T/log/deploys.log" 2>/dev/null || true; }

test_healthy() {
  fresh up up
  tick
  eq "exit" 0 "$RC"
  eq "row" healthy "$(status)"
  eq "deployed_at set" yes "$(column "CASE WHEN deployed_at IS NOT NULL THEN 'yes' ELSE 'no' END")"
  eq "the new jar is live" "$(sha "$NEW_JAR")" "$(sha "$T/opt/orange.jar")"
  eq "the old jar is .prev" "$OLD_SHA" "$(sha "$T/opt/orange.jar.prev")"
  eq "root's copy" "$(sha "$NEW_JAR")" "$(sha "$T/opt/releases/$HEAD.jar")"
  eq "root's copy is 0644" 644 "$(mode "$T/opt/releases/$HEAD.jar")"
  eq "DEPLOYED" "$HEAD" "$(cat "$T/opt/DEPLOYED")"
  eq "hold cleared" "" "$(hold)"
  eq "the pause is untouched" '{"reason": "the user"}' "$(db -c "SELECT value::text FROM settings WHERE key = 'paused'")"
  eq "stopped, then started" "stop orange;start orange;" "$(calls | sed 's/is-failed -q orange;//g')"
  eq "no push" "" "$(cat "$SERVER_STATE/pushes")"
  has "log" "healthy" "$(log_text)"
}

test_unhealthy_rolls_back() {
  fresh up down
  tick
  eq "exit" 0 "$RC"
  eq "row" rolled_back "$(status)"
  has "note says why" "not UP within 4 s" "$(column note)"
  eq "the old jar is live" "$OLD_SHA" "$(sha "$T/opt/orange.jar")"
  eq "an urgent item" "deploy_rolled_back urgent open" "$(item "deploy_rolled_back:$ID")"
  eq "the item counts as pushed" yes "$(item_pushed "deploy_rolled_back:$ID")"
  eq "one push" 1 "$(wc -l < "$SERVER_STATE/pushes" | tr -d ' ')"
  has "to the topic" '"path": "/orange-test-topic"' "$(cat "$SERVER_STATE/pushes")"
  has "with the token" '"authorization": "Bearer tk_test"' "$(cat "$SERVER_STATE/pushes")"
  has "urgent" '"priority": "4"' "$(cat "$SERVER_STATE/pushes")"
  eq "hold cleared" "" "$(hold)"
  eq "DEPLOYED not written" no "$([ -e "$T/opt/DEPLOYED" ] && echo yes || echo no)"
  has "orange runs again" "start orange" "$(calls | sed 's/.*stop orange;//')"
}

test_crash_is_unhealthy_at_once() {
  fresh up crash
  local t0
  t0=$(date +%s)
  tick HEALTH_WAIT=60
  eq "exit" 0 "$RC"
  eq "row" rolled_back "$(status)"
  has "note says it failed" "failed" "$(column note)"
  eq "no wait for the health timeout" yes "$([ $(( $(date +%s) - t0 )) -lt 30 ] && echo yes || echo no)"
  eq "the old jar is live" "$OLD_SHA" "$(sha "$T/opt/orange.jar")"
}

test_migration_restores() {
  fresh up migrate-down true
  tick
  eq "exit" 0 "$RC"
  eq "row (rewritten after the restore)" rolled_back "$(status)"
  has "note says the database was restored" "restored" "$(column note)"
  local dump
  dump=$(column dump_path)
  has "dump under DUMPS" "$T/dumps/" "$dump"
  eq "the dump exists" yes "$([ -s "$dump" ] && echo yes || echo no)"
  eq "the dump is root's only" 600 "$(mode "$dump")"
  eq "DUMPS is root's only" 700 "$(mode "$T/dumps")"
  eq "the marker table is gone" "" "$(db -c "SELECT to_regclass('deployer_marker')")"
  local stopped dumped
  stopped=$(log_text | grep -n 'orange stopped' | head -n1 | cut -d: -f1)
  dumped=$(log_text | grep -n 'database dumped' | head -n1 | cut -d: -f1)
  eq "dumped after the stop" yes "$([ -n "$stopped" ] && [ -n "$dumped" ] && [ "$stopped" -lt "$dumped" ] && echo yes || echo no)"
  has "log says dump then restore" "pg_restore" "$(log_text)"
  eq "hold cleared" "" "$(hold)"
  eq "the pause came back with the dump" '{"reason": "the user"}' "$(db -c "SELECT value::text FROM settings WHERE key = 'paused'")"
  eq "an urgent item (filed after the restore)" "deploy_rolled_back urgent open" "$(item "deploy_rolled_back:$ID")"
  eq "the old jar is live" "$OLD_SHA" "$(sha "$T/opt/orange.jar")"
}

test_rollback_fails() {
  fresh down down
  tick
  eq "exit" 0 "$RC"
  eq "row" rollback_failed "$(status)"
  eq "a critical item" "rollback_failed critical open" "$(item "rollback_failed:$ID")"
  eq "one push" 1 "$(wc -l < "$SERVER_STATE/pushes" | tr -d ' ')"
  has "critical" '"priority": "5"' "$(cat "$SERVER_STATE/pushes")"
  has "orange left stopped" ";stop orange;" ";$(calls | sed 's/is-failed -q orange;//g' | sed 's/.*start orange;//')"
  eq "the last call stops orange" "stop orange" "$(grep -v is-failed "$SERVER_STATE/calls" | tail -n1)"
  eq "hold kept" "$ID" "$(hold)"
}

test_jar_changed() {
  fresh up up
  echo "different" >> "$NEW_JAR"
  tick
  eq "exit" 0 "$RC"
  eq "row" build_failed "$(status)"
  eq "note" "jar changed" "$(column note)"
  eq "orange never stopped" "" "$(calls)"
  eq "the old jar is live" "$OLD_SHA" "$(sha "$T/opt/orange.jar")"
  eq "no copy left in root's releases" "" "$(ls -A "$T/opt/releases" 2>/dev/null || true)"
  eq "a normal item" "deploy_failed normal open" "$(item "deploy_failed:$ID")"
  eq "hold cleared" "" "$(hold)"
}

test_db_down() {
  fresh up up
  tick ORANGE_DEPLOYER_PSQL="docker exec -i $PG_CONTAINER psql -U orange -d no_such_database -v ON_ERROR_STOP=1 -At"
  eq "exit" 0 "$RC"
  eq "no systemctl call" "" "$(calls)"
  has "log line" "database" "$(log_text)"
  eq "row untouched" ready "$(status)"
}

test_lock() {
  fresh up up
  tick SOAK=4 &
  local first=$!
  for _ in $(seq 1 100); do grep -q 'start orange' "$SERVER_STATE/calls" && break; sleep 0.1; done
  local t0 second_rc
  t0=$(date +%s)
  set +e
  env LOCK="$T/lock" LOG="$T/log/deploys.log" ORANGE_DEPLOYER_PSQL=false SYSTEMCTL=false bash "$DEPLOYER" 2> "$T/stderr2"
  second_rc=$?
  set -e
  eq "the second tick exits 0" 0 "$second_rc"
  eq "at once" yes "$([ $(( $(date +%s) - t0 )) -lt 3 ] && echo yes || echo no)"
  has "because of the lock" "another tick" "$(cat "$T/stderr2")"
  wait "$first"
  eq "the first tick deployed" healthy "$(status)"
}

test_keeps_last() {
  fresh up up true
  mkdir -p "$T/opt/releases" "$T/dumps"
  local i
  for i in 1 2 3 4 5 6 7; do
    : > "$T/opt/releases/old$i.jar"
    touch -t "20260101000$i" "$T/opt/releases/old$i.jar"
  done
  for i in 1 2 3 4; do
    : > "$T/dumps/old$i.dump"
    touch -t "20260101000$i" "$T/dumps/old$i.dump"
  done
  tick
  eq "row" healthy "$(status)"
  eq "5 jars" 5 "$(find "$T/opt/releases" -name '*.jar' -type f | wc -l | tr -d ' ')"
  eq "the new jar kept" yes "$([ -f "$T/opt/releases/$HEAD.jar" ] && echo yes || echo no)"
  eq "the oldest jar gone" no "$([ -e "$T/opt/releases/old1.jar" ] && echo yes || echo no)"
  eq "3 dumps" 3 "$(find "$T/dumps" -name '*.dump' -type f | wc -l | tr -d ' ')"
  eq "the new dump kept" yes "$([ -f "$(column dump_path)" ] && echo yes || echo no)"
}

CASES=${*:-healthy unhealthy_rolls_back crash_is_unhealthy_at_once migration_restores rollback_fails jar_changed db_down lock keeps_last}
for CASE in $CASES; do
  "test_$CASE" || fail "the case stopped with an error"
  if [ -n "${T:-}" ] && [ -f "$T/stderr" ] && [ "$FAILED" = 1 ]; then sed "s/^/  stderr: /" "$T/stderr"; fi
done
if [ "$FAILED" = 0 ]; then echo "all passed"; else echo "FAILED"; exit 1; fi
