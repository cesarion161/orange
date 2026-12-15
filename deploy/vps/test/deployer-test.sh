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
  chmod 0755 "$T/opt"
  : > "$SERVER_STATE/calls"
  : > "$SERVER_STATE/pushes"
  rm -f "$SERVER_STATE/failed" "$SERVER_STATE/crashloop" "$SERVER_STATE/nrestarts"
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
# set_jar <path> [sha]: the row's jar path (and its sha256, default the file's)
set_jar() {
  db -v id="$ID" -v jar="$1" -v sha="${2:-$(sha "$1")}" <<'SQL'
UPDATE deploys SET jar_path = :'jar', jar_sha256 = :'sha' WHERE id = :'id';
SQL
}

# The supervisor's environment for this case: DENV
deployer_env() {
  DENV=(FAKE_STATE="$SERVER_STATE" PG_CONTAINER="$PG_CONTAINER"
    ORANGE_DEPLOYER_PSQL="docker exec -i $PG_CONTAINER psql -U orange -d orange -v ON_ERROR_STOP=1 -At"
    ORANGE_DEPLOYER_PSQL_ADMIN="docker exec -i $PG_CONTAINER psql -U orange -d postgres -v ON_ERROR_STOP=1 -At"
    PG_DUMP="docker exec $PG_CONTAINER pg_dump -U orange -Fc orange"
    PG_RESTORE="docker exec -i $PG_CONTAINER pg_restore -U orange -d orange --exit-on-error"
    SYSTEMCTL="$HERE/fakes/systemctl"
    HEALTH_URL="http://127.0.0.1:$PORT/actuator/health" STATUS_URL="http://127.0.0.1:$PORT/api/status"
    HEALTH_WAIT=4 SOAK=1 HEALTH_POLL=0.2
    OPT="$T/opt" RELEASES_IN="$T/releases" DUMPS="$T/dumps" STATE_DIR="$T/state" ROOT_UID="$(id -u)"
    LOG="$T/log/deploys.log" LOCK="$T/lock" ENV_FILE="$T/orange.env")
}
# tick [VAR=value...]: one run of the supervisor on this case's directories; its exit code in RC, stderr in $T/stderr
tick() {
  deployer_env
  set +e
  env "${DENV[@]}" "$@" bash "$DEPLOYER" 2>> "$T/stderr"
  RC=$?
  set -e
}
# tick_bg [VAR=value...]: the same in the background; its pid (the supervisor's bash itself) in BG
tick_bg() {
  deployer_env
  env "${DENV[@]}" "$@" bash "$DEPLOYER" 2>> "$T/stderr" &
  BG=$!
}
wait_log() { # wait_log <text>: until the case's log has it (at most 20 s)
  local _
  for _ in $(seq 1 200); do grep -qF -- "$1" "$T/log/deploys.log" 2>/dev/null && return 0; sleep 0.1; done
  fail "the log never said '$1'"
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
calls() { { grep -E '^(stop|start)' "$SERVER_STATE/calls" || true; } | tr '\n' ';'; }  # starts and stops only
last_call() { { grep -E '^(stop|start)' "$SERVER_STATE/calls" || true; } | tail -n1; }
pushes() { cat "$SERVER_STATE/pushes"; }
push_count() { wc -l < "$SERVER_STATE/pushes" | tr -d ' '; }
log_text() { cat "$T/log/deploys.log" 2>/dev/null || true; }
exists() { if [ -e "$1" ] || [ -L "$1" ]; then echo yes; else echo no; fi; }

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
  eq "stopped, then started" "stop orange;start orange;" "$(calls)"
  eq "no push" "" "$(pushes)"
  eq "no phase left" no "$(exists "$T/state/phase")"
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
  eq "one push" 1 "$(push_count)"
  has "to the topic" '"path": "/orange-test-topic"' "$(pushes)"
  has "with the token" '"authorization": "Bearer tk_test"' "$(pushes)"
  has "urgent" '"priority": "4"' "$(pushes)"
  eq "hold cleared" "" "$(hold)"
  eq "DEPLOYED not written" no "$(exists "$T/opt/DEPLOYED")"
  eq "orange runs again" "stop orange;start orange;stop orange;start orange;" "$(calls)"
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

test_crash_loop_is_unhealthy() {
  fresh up crashloop
  tick
  eq "exit" 0 "$RC"
  eq "row (UP whenever asked, but restarted)" rolled_back "$(status)"
  has "note says systemd restarted it" "restarted orange" "$(column note)"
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
  has "log says restore" "pg_restore" "$(log_text)"
  eq "hold cleared" "" "$(hold)"
  eq "the pause came back with the dump" '{"reason": "the user"}' "$(db -c "SELECT value::text FROM settings WHERE key = 'paused'")"
  eq "an urgent item (filed after the restore)" "deploy_rolled_back urgent open" "$(item "deploy_rolled_back:$ID")"
  eq "the old jar is live" "$OLD_SHA" "$(sha "$T/opt/orange.jar")"
  eq "no restoring marker after a restore that worked" no "$(exists "$T/state/restoring")"
}

test_rollback_fails() {
  fresh down down
  tick
  eq "exit" 0 "$RC"
  eq "row" rollback_failed "$(status)"
  eq "a critical item" "rollback_failed critical open" "$(item "rollback_failed:$ID")"
  eq "one push" 1 "$(push_count)"
  has "critical" '"priority": "5"' "$(pushes)"
  eq "orange left stopped" "stop orange" "$(last_call)"
  eq "hold kept" "$ID" "$(hold)"
}

test_term_mid_health() {
  fresh up down
  local t0
  tick_bg HEALTH_WAIT=60
  wait_log "starting orange"
  sleep 0.5
  t0=$(date +%s)
  kill -TERM "$BG"
  wait "$BG" || true
  eq "the tick ends at once" yes "$([ $(( $(date +%s) - t0 )) -lt 10 ] && echo yes || echo no)"
  eq "row" rollback_failed "$(status)"
  has "note says it stopped half-way" "stopped (exit 143)" "$(column note)"
  eq "orange started with the jar in place" "start orange" "$(last_call)"
  eq "one push" 1 "$(push_count)"
  has "critical" '"priority": "5"' "$(pushes)"
  eq "a critical item" "rollback_failed critical open" "$(item "rollback_failed:$ID")"
  eq "hold kept" "$ID" "$(hold)"
  eq "no phase left" no "$(exists "$T/state/phase")"
}

test_term_mid_restore() {
  fresh up migrate-down true
  local t0 dump
  tick_bg PG_RESTORE="sleep 30"
  wait_log "restoring the database"
  sleep 2
  t0=$(date +%s)
  kill -TERM "$BG"
  wait "$BG" || true
  eq "the tick ends at once" yes "$([ $(( $(date +%s) - t0 )) -lt 10 ] && echo yes || echo no)"
  eq "orange left stopped" "stop orange" "$(last_call)"
  eq "one push" 1 "$(push_count)"
  has "critical" '"priority": "5"' "$(pushes)"
  has "about the restore" "restored the database" "$(pushes)"
  has "log says it stays stopped" "orange stays stopped" "$(log_text)"
  eq "the phase stays (the row could not be written)" "$ID restoring" "$(cat "$T/state/phase" 2>/dev/null || true)"
  eq "the restoring marker stays (orange.service does not start)" yes "$(exists "$T/state/restoring")"
  has "the push says to remove it" "remove $T/state/restoring" "$(pushes)"
  # The user restores the dump; the next tick ends the deploy from the phase and still does not start orange.
  dump=$(find "$T/dumps" -name '*.dump' -type f | head -n1)
  docker exec -i "$PG_CONTAINER" psql -U orange -d postgres -v ON_ERROR_STOP=1 -X -q \
    -c 'DROP DATABASE IF EXISTS orange WITH (FORCE)' -c 'CREATE DATABASE orange OWNER orange'
  docker exec -i "$PG_CONTAINER" pg_restore -U orange -d orange --exit-on-error < "$dump"
  : > "$SERVER_STATE/calls"
  : > "$SERVER_STATE/pushes"
  tick
  eq "next tick: exit" 0 "$RC"
  eq "next tick: row" rollback_failed "$(status)"
  eq "next tick: orange not started" "" "$(calls)"
  eq "next tick: a critical item" "rollback_failed critical open" "$(item "rollback_failed:$ID")"
}

test_recovers_a_dead_tick() {
  fresh up up
  db -v id="$ID" <<'SQL'
UPDATE deploys SET status = 'deploying' WHERE id = :'id';
SQL
  mv "$T/opt/orange.jar" "$T/opt/orange.jar.prev"   # killed between the two moves of the swap
  tick
  eq "exit" 0 "$RC"
  eq "row" rollback_failed "$(status)"
  has "note says a tick died" "died" "$(column note)"
  eq "the jar is back in place" "$OLD_SHA" "$(sha "$T/opt/orange.jar")"
  eq "orange started" "start orange;" "$(calls)"
  has "critical push" '"priority": "5"' "$(pushes)"
  eq "a critical item" "rollback_failed critical open" "$(item "rollback_failed:$ID")"
  eq "hold kept" "$ID" "$(hold)"
}

test_recovers_a_dead_tick_left_stopped() {
  fresh up up
  db -v id="$ID" <<'SQL'
UPDATE deploys SET status = 'deploying' WHERE id = :'id';
SQL
  mkdir -p "$T/state"
  printf '%s leave_stopped\n' "$ID" > "$T/state/phase"
  tick
  eq "exit" 0 "$RC"
  eq "row" rollback_failed "$(status)"
  eq "orange not started" "" "$(calls)"
  has "critical push" '"priority": "5"' "$(pushes)"
  eq "one push, not one from the first look and one from the end" 1 "$(push_count)"
  eq "the item counts as pushed" yes "$(item_pushed "rollback_failed:$ID")"
}

# flaky_psql <status>: a psql that refuses to write <status> into a row (and does everything else); its path in FLAKY
flaky_psql() {
  FLAKY=$T/flaky-psql
  cat > "$FLAKY" <<SH
#!/bin/sh
for a in "\$@"; do
  if [ "\$a" = "status=$1" ]; then cat > /dev/null; echo "flaky: no $1 today" >&2; exit 1; fi
done
exec docker exec -i $PG_CONTAINER psql -U orange -d orange -v ON_ERROR_STOP=1 -At "\$@"
SH
  chmod +x "$FLAKY"
}

test_healthy_mark_retried_next_tick() {
  fresh up up
  flaky_psql healthy
  tick ORANGE_DEPLOYER_PSQL="$FLAKY"
  eq "exit" 0 "$RC"
  eq "the row could not be written" deploying "$(status)"
  eq "the phase keeps the result" "$ID marked_healthy" "$(cat "$T/state/phase" 2>/dev/null || true)"
  eq "the new jar is live" "$(sha "$NEW_JAR")" "$(sha "$T/opt/orange.jar")"
  : > "$SERVER_STATE/calls"
  tick
  eq "next tick: exit" 0 "$RC"
  eq "next tick: healthy, not rollback_failed" healthy "$(status)"
  eq "next tick: no systemctl call" "" "$(calls)"
  eq "next tick: no item" "" "$(item "rollback_failed:$ID")"
  eq "next tick: no push" 0 "$(push_count)"
  eq "next tick: hold cleared" "" "$(hold)"
  eq "next tick: no phase left" no "$(exists "$T/state/phase")"
}

test_rolled_back_mark_retried_next_tick() {
  fresh up down
  flaky_psql rolled_back
  tick ORANGE_DEPLOYER_PSQL="$FLAKY"
  eq "exit" 0 "$RC"
  eq "the row could not be written" deploying "$(status)"
  eq "the phase keeps the result" "$ID marked_rolled_back" "$(cat "$T/state/phase" 2>/dev/null || true)"
  has "the note is the deploy's own" "$ID the new version was not healthy" "$(cat "$T/state/mark-note" 2>/dev/null || true)"
  eq "one push" 1 "$(push_count)"
  : > "$SERVER_STATE/calls"
  : > "$SERVER_STATE/pushes"
  tick
  eq "next tick: exit" 0 "$RC"
  eq "next tick: rolled_back, not rollback_failed" rolled_back "$(status)"
  has "next tick: its note" "previous version is back" "$(column note)"
  has "next tick: the first tick's why" "not UP within 4 s" "$(column note)"
  eq "next tick: no systemctl call" "" "$(calls)"
  eq "next tick: no rollback_failed item" "" "$(item "rollback_failed:$ID")"
  eq "next tick: no push" 0 "$(push_count)"
  eq "next tick: no phase left" no "$(exists "$T/state/phase")"
  eq "next tick: no note left" no "$(exists "$T/state/mark-note")"
}

test_dead_tick_before_the_swap() {
  fresh up up
  db -v id="$ID" <<'SQL'
UPDATE deploys SET status = 'deploying', note = 'ready after draining for 30 min' WHERE id = :'id';
SQL
  mkdir -p "$T/state"
  printf '%s stopped\n' "$ID" > "$T/state/phase"
  tick
  eq "exit" 0 "$RC"
  eq "row" rolled_back "$(status)"
  eq "note" "stopped before the swap; nothing changed" "$(column note)"
  eq "the old jar is live" "$OLD_SHA" "$(sha "$T/opt/orange.jar")"
  eq "orange started" "start orange;" "$(calls)"
  eq "hold cleared" "" "$(hold)"
  eq "an urgent item, not a critical one" "deploy_rolled_back urgent open" "$(item "deploy_rolled_back:$ID")"
  eq "no rollback_failed item" "" "$(item "rollback_failed:$ID")"
  eq "one push" 1 "$(push_count)"
  has "priority 4" '"priority": "4"' "$(pushes)"
  eq "no phase left" no "$(exists "$T/state/phase")"
}

test_left_stopped_pushes_once() {
  fresh up up
  db -v id="$ID" <<'SQL'
UPDATE deploys SET status = 'deploying' WHERE id = :'id';
SQL
  mkdir -p "$T/state"
  printf '%s restoring\n' "$ID" > "$T/state/phase"
  : > "$T/state/restoring"
  local down="docker exec -i $PG_CONTAINER psql -U orange -d no_such_database -v ON_ERROR_STOP=1 -At"
  tick ORANGE_DEPLOYER_PSQL="$down"
  eq "exit" 0 "$RC"
  eq "one push though the database does not answer" 1 "$(push_count)"
  has "critical" '"priority": "5"' "$(pushes)"
  has "points at the runbook" "deploy/README.md" "$(pushes)"
  tick ORANGE_DEPLOYER_PSQL="$down"
  eq "the next tick pushes no more" 1 "$(push_count)"
  rm -f "$T/state/restoring" "$T/state/phase"
  tick ORANGE_DEPLOYER_PSQL="$down"
  eq "over: no push" 1 "$(push_count)"
  eq "and forgotten" no "$(exists "$T/state/left-stopped-pushed")"
  : > "$T/state/restoring"
  touch -t 203001010000 "$T/state/restoring"
  tick ORANGE_DEPLOYER_PSQL="$down"
  eq "a new incident pushes again" 2 "$(push_count)"
}

# refused <what> <note>: the deploy was refused before orange was touched
refused() {
  eq "$1: exit" 0 "$RC"
  eq "$1: row" build_failed "$(status)"
  has "$1: note" "$2" "$(column note)"
  eq "$1: orange never stopped" "" "$(calls)"
  eq "$1: nothing copied" "" "$(ls -A "$T/opt/releases" 2>/dev/null || true)"
  eq "$1: the old jar is live" "$OLD_SHA" "$(sha "$T/opt/orange.jar")"
  eq "$1: a normal item" "deploy_failed normal open" "$(item "deploy_failed:$ID")"
  eq "$1: hold cleared" "" "$(hold)"
}

test_jar_changed() {
  fresh up up
  echo "different" >> "$NEW_JAR"
  tick
  refused "sha mismatch" "jar changed"
  eq "the note is exactly" "jar changed" "$(column note)"
}

test_refuses_what_is_not_a_jar_of_orange() {
  fresh up up
  mv "$NEW_JAR" "$T/elsewhere.jar"
  ln -s "$T/elsewhere.jar" "$NEW_JAR"
  set_jar "$NEW_JAR" "$(sha "$T/elsewhere.jar")"
  tick
  refused "a symlinked jar" "jar missing"

  fresh up up
  mv "$NEW_JAR" "$T/outside.jar"
  set_jar "$T/releases/../outside.jar" "$(sha "$T/outside.jar")"
  tick
  refused "a jar path with ../" "jar missing"

  fresh up up
  mkdir "$T/releases/sub"
  mv "$NEW_JAR" "$T/releases/sub/x.jar"
  set_jar "$T/releases/sub/x.jar"
  tick
  refused "a jar path with a /" "jar missing"

  fresh up up
  rm "$NEW_JAR"
  mkfifo "$NEW_JAR"
  set_jar "$NEW_JAR" "$(printf '0%.0s' $(seq 1 64))"
  tick
  refused "a FIFO" "jar missing"

  fresh up up
  db -v id="$ID" <<'SQL'
UPDATE deploys SET head_sha = '../../etc/evil' WHERE id = :'id';
SQL
  tick
  refused "a head that is not hex" "head is not a commit id"

  fresh up up
  python3 -I -c 'import sys, zipfile; z = zipfile.ZipFile(sys.argv[1], "w"); z.writestr("x.txt", "x"); z.close()' "$NEW_JAR"
  set_jar "$NEW_JAR"
  tick
  refused "a zip that is no Spring Boot jar" "not a Spring Boot jar"

  fresh up up
  chmod 0777 "$T/opt"
  tick
  refused "OPT writable by others" "writable by others"
  chmod 0755 "$T/opt"
}

test_db_down() {
  fresh up up
  tick ORANGE_DEPLOYER_PSQL="docker exec -i $PG_CONTAINER psql -U orange -d no_such_database -v ON_ERROR_STOP=1 -At"
  eq "exit" 0 "$RC"
  eq "no systemctl call" "" "$(calls)"
  has "log line with psql's error" "the database does not answer" "$(log_text)"
  has "psql's error is logged, not read as a row" "no_such_database" "$(log_text)"
  lacks "no row was read" "cannot be read" "$(log_text)"
  eq "row untouched" ready "$(status)"
}

test_unreadable_row() {
  fresh up up
  printf '#!/bin/sh\ncat > /dev/null\nprintf "garbage\\037x\\n"\n' > "$T/garbage-psql"
  chmod +x "$T/garbage-psql"
  tick ORANGE_DEPLOYER_PSQL="$T/garbage-psql"
  tick ORANGE_DEPLOYER_PSQL="$T/garbage-psql"
  eq "exit" 0 "$RC"
  has "logged" "cannot be read" "$(log_text)"
  eq "one critical push for the two ticks" 1 "$(push_count)"
  has "critical" '"priority": "5"' "$(pushes)"
  eq "no systemctl call" "" "$(calls)"
}

test_lock() {
  fresh up up
  tick_bg SOAK=4
  local first=$BG t0 second_rc
  wait_log "starting orange"
  t0=$(date +%s)
  set +e
  env LOCK="$T/lock" LOG="$T/log/deploys.log" STATE_DIR="$T/state" ORANGE_DEPLOYER_PSQL=false SYSTEMCTL=false \
    bash "$DEPLOYER" 2> "$T/stderr2"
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
  eq "the new jar kept" yes "$(exists "$T/opt/releases/$HEAD.jar")"
  eq "the oldest jar gone" no "$(exists "$T/opt/releases/old1.jar")"
  eq "3 dumps" 3 "$(find "$T/dumps" -name '*.dump' -type f | wc -l | tr -d ' ')"
  eq "the new dump kept" yes "$(exists "$(column dump_path)")"
}

CASES=${*:-healthy unhealthy_rolls_back crash_is_unhealthy_at_once crash_loop_is_unhealthy migration_restores
  rollback_fails term_mid_health term_mid_restore recovers_a_dead_tick recovers_a_dead_tick_left_stopped jar_changed
  refuses_what_is_not_a_jar_of_orange db_down unreadable_row lock keeps_last healthy_mark_retried_next_tick
  rolled_back_mark_retried_next_tick dead_tick_before_the_swap left_stopped_pushes_once}
for CASE in $CASES; do
  before=$FAILED
  FAILED=0
  "test_$CASE" || fail "the case stopped with an error"
  if [ "$FAILED" = 1 ] && [ -n "${T:-}" ]; then
    sed "s/^/  stderr: /" "$T/stderr" 2>/dev/null || true
  fi
  [ "$before" = 0 ] || FAILED=1
done
if [ "$FAILED" = 0 ]; then echo "all passed"; else echo "FAILED"; exit 1; fi
