#!/usr/bin/env bash
# Sets the VPS up for orange, or brings it up to date: idempotent, safe to rerun.
# Run as root on the VPS by deploy/deploy.sh, which has copied the jar, these files and the worker
# image's files under /opt/orange. Nothing host-specific is in this repo: the tailnet name and
# addresses are read from the host itself.
#
# Environment (from deploy.sh): ORANGE_ZONE, the user's time zone for quiet hours and briefs; with the jar it
# uploaded as /opt/orange/orange.jar.laptop, ORANGE_JAR_SHA256 (the jar's) and ORANGE_DEPLOY_HEAD (the commit it
# was built from), for the deploy record.
set -euo pipefail

OPT=/opt/orange
HOME_DIR=/var/lib/orange
ETC=/etc/orange
ENV_FILE=$ETC/orange.env
SECRETS=$ETC/secrets.env
PORT=8080
NTFY_PORT=2586
NTFY_IMAGE=binwiederhier/ntfy:v2.38.1
# The run network: a bridge of orange's own with a fixed subnet, so orange can listen on its gateway
# and nowhere else. Outside Docker's default address pools.
RUN_NETWORK=orange-runs
RUN_BRIDGE=orange-runs0
RUN_SUBNET=10.213.0.0/24
RUN_GATEWAY=10.213.0.1
CLAUDE_CODE_VERSION=$(sed -n 's/^ARG CLAUDE_CODE_VERSION=//p' "$OPT/worker/orange-layer.Dockerfile")
# R5 (docs/superpowers/notes/2026-12-13-r5-spike.md has the pins and what the spike settled): sysbox runs the
# containers that have a Docker daemon of their own (image builds, evidence-docker runs).
# Claude Code's releases: <version>/manifest.json (each platform's sha256) and <version>/<platform>/claude.
CLAUDE_RELEASES=https://downloads.claude.ai/claude-code-releases
SYSBOX_VERSION=0.7.2
SYSBOX_DEB=sysbox-ce_${SYSBOX_VERSION}.linux_amd64.deb
SYSBOX_URL=https://github.com/nestybox/sysbox/releases/download/v$SYSBOX_VERSION/$SYSBOX_DEB
SYSBOX_SHA256=50cde0e1124c2f028792ca66ab6b3949730ec38768dca1ef93d669802275ddd9
# Docker's own bridge and the pools its networks come from, set before sysbox is installed: without them its
# installer restarts Docker. The run subnet is outside them.
DOCKER_BIP=172.17.0.1/16
DOCKER_POOLS='[{"base": "172.18.0.0/15", "size": 16}, {"base": "172.20.0.0/14", "size": 16}]'
# The image the sysbox builder container runs (orange.runner.container.builder-image's default).
BUILDER_PIN=docker:29.9.3-dind@sha256:7bf70dcb85c822e3fa6f2d332143e474b99147b9d7b39102b0cfe8b04a7dd61b
BUILDER_IMAGE=orange-builder:local
# The registry mirror: a pull-through cache of Docker Hub on the run gateway, as orange's user.
MIRROR_IMAGE=registry:2@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373
MIRROR_PORT=5000
MIRROR_CONTAINER=orange-mirror
MIRROR_DIR=$HOME_DIR/mirror
MIRROR_CONFIG=$ETC/mirror.yml
# The optional Docker Hub read-only token: put in orange.env, moved here, never in orange's environment.
MIRROR_HUB=$ETC/mirror-hub.env
# The supervisor (R7 spec §5.6, deploy/vps/orange-deployer): root's, ticked by its timer; it takes the same lock
# setup.sh holds while it changes the host, and reaches Postgres through the container compose names.
DEPLOYER=/usr/local/sbin/orange-deployer
DEPLOYER_LOCK=/run/orange-deployer.lock
DEPLOYER_STATE=/var/lib/orange-deployer
DEPLOY_LOG_DIR=/var/log/orange
PG_CONTAINER=orange-postgres-1
# A tick takes up to its unit's TimeoutStartSec (1 h): setup waits that long for one to end, and a minute more.
DEPLOYER_WAIT=3660

say() { printf '\n== %s\n' "$*"; }
fail() { printf 'setup: %s\n' "$*" >&2; exit 1; }

# What an exit, early or not, must undo or put back. A step that stops orange (a restart of Docker, an upgrade
# of sysbox) says so in ORANGE_STOPPED; until the "orange" step starts it again, any exit brings compose and
# orange back, so a failed setup never leaves the host without orange.
ORANGE_STOPPED=0
DROPIN=
SYSCHK=
CHECK_DIR=
DEB_DIR=
CLAUDE_DL=
DEPLOYER_HELD=0
DEPLOYER_WAS_ACTIVE=0
DEPLOYER_WANTED=0
on_exit() {
  [ -z "$DROPIN" ] || rm -f "$DROPIN.new"
  [ -z "$SYSCHK" ] || docker rm -f "$SYSCHK" >/dev/null 2>&1 || true
  [ -z "$CHECK_DIR" ] || rm -rf "$CHECK_DIR"
  [ -z "$DEB_DIR" ] || rm -rf "$DEB_DIR"
  [ -z "$CLAUDE_DL" ] || rm -rf "$CLAUDE_DL"
  if [ "$ORANGE_STOPPED" = 1 ]; then
    echo "setup: starting orange again after a failed setup" >&2
    if [ -f "$ENV_FILE" ] && [ -f "$OPT/deploy/compose.yaml" ]; then
      docker compose -p orange --env-file "$ENV_FILE" -f "$OPT/deploy/compose.yaml" up -d >/dev/null 2>&1 || true
    fi
    systemctl start orange.service 2>/dev/null || true
  fi
  release_deployer || true
}
trap on_exit EXIT
# hold_deployer: the supervisor's timer stopped and its lock taken (waiting for a tick under way to end), so no deploy
# swaps the jar, stops orange or needs Postgres while setup changes the host. release_deployer gives the lock back
# and starts the timer again if it was running (the EXIT trap does, also after a failed setup).
# The timer is wanted on the first install and whenever it was enabled; one the user disabled stays disabled.
hold_deployer() {
  if [ ! -f /etc/systemd/system/orange-deployer.timer ] || systemctl is-enabled -q orange-deployer.timer 2>/dev/null; then
    DEPLOYER_WANTED=1
  fi
  if systemctl is-active -q orange-deployer.timer 2>/dev/null; then DEPLOYER_WAS_ACTIVE=1; fi
  systemctl stop orange-deployer.timer 2>/dev/null || true
  DEPLOYER_HELD=1
  exec 8>>"$DEPLOYER_LOCK"
  if ! flock -n 8; then
    echo "setup: waiting for the supervisor's tick to end (at most $DEPLOYER_WAIT s)"
    flock -w "$DEPLOYER_WAIT" 8 || fail "the supervisor's tick did not end within $DEPLOYER_WAIT s"
  fi
}
release_deployer() {
  [ "$DEPLOYER_HELD" = 1 ] || return 0
  DEPLOYER_HELD=0
  exec 8>&-
  if [ "$DEPLOYER_WAS_ACTIVE" = 1 ] && [ -f /etc/systemd/system/orange-deployer.timer ]; then
    systemctl start orange-deployer.timer 2>/dev/null || true
  fi
}
stop_orange() {
  if systemctl is-active -q orange.service 2>/dev/null; then
    ORANGE_STOPPED=1
    systemctl stop orange.service
  fi
}

[ "$(id -u)" = 0 ] || fail "run me as root"
# The jar deploy.sh uploads goes under a name only setup uses (orange.jar.new is the supervisor's) and into place only
# under the hold, checked against the sha256 deploy.sh computed.
LAPTOP_JAR=$OPT/orange.jar.laptop
LAPTOP_SHA=${ORANGE_JAR_SHA256:-}
LAPTOP_HEAD=${ORANGE_DEPLOY_HEAD:-}
[ -f "$LAPTOP_JAR" ] || [ -f "$OPT/orange.jar" ] || fail "no jar under $OPT"
command -v docker >/dev/null && command -v java >/dev/null && command -v tailscale >/dev/null \
  || fail "docker, java and tailscale must be installed"
# setup.sh and the supervisor are python3, flock and timeout as much as bash.
if ! command -v python3 >/dev/null || ! command -v flock >/dev/null || ! command -v timeout >/dev/null; then
  apt-get update -qq
  DEBIAN_FRONTEND=noninteractive apt-get install -y -qq python3 util-linux coreutils >/dev/null
fi

say "the supervisor holds still"
hold_deployer
# A deploy whose rollback restored the database, or failed, is left to the person who looks at it: setup would start
# orange on a database that may be incomplete, or over a version the supervisor left stopped.
if [ -f "$DEPLOYER_STATE/phase" ]; then
  read -r _ deployer_phase < "$DEPLOYER_STATE/phase" || true
  case "${deployer_phase:-}" in
    restoring|leave_stopped)
      fail "the supervisor left a deploy $deployer_phase ($DEPLOYER_STATE/phase): orange must not start until the database and the version are checked; see \"When a deploy goes wrong\" in deploy/README.md first" ;;
  esac
fi
[ ! -e "$DEPLOYER_STATE/restoring" ] \
  || fail "the supervisor was restoring the database ($DEPLOYER_STATE/restoring): see \"When a deploy goes wrong\" in deploy/README.md first"

TS_NAME=$(tailscale status --json | python3 -c 'import json,sys; print(json.load(sys.stdin)["Self"]["DNSName"].rstrip("."))')
[ -n "$TS_NAME" ] || fail "tailscale has no name for this host (is it logged in, with MagicDNS on?)"
PUBLIC_URL="https://$TS_NAME"
NTFY_PUBLIC_URL="https://$TS_NAME:8443"

say "the orange user"
if ! id orange >/dev/null 2>&1; then
  useradd --system --create-home --home-dir "$HOME_DIR" --shell /usr/sbin/nologin orange
fi
usermod -aG docker orange
# orange owns its home and may have put a link or a file where one of these should be: root makes and changes them
# only through orange-dirs.py, which refuses a link or a non-directory instead of following it.
orange_dirs() { # orange_dirs <mode> <dir>...: orange's directories, never through a link
  python3 -I "$OPT/deploy/orange-dirs.py" "$(id -u orange)" "$(id -g orange)" "$@" || fail "orange's directories: see above"
}
orange_dirs 0750 "$HOME_DIR"
orange_dirs 0750 "$HOME_DIR/runs" "$HOME_DIR/worktrees" "$HOME_DIR/repos" "$HOME_DIR/logs" "$MIRROR_DIR" \
  "$HOME_DIR/releases"
install -d -o root -g root -m 0700 "$ETC"
install -d -o root -g root -m 0755 "$ETC/ntfy"
ORANGE_UID_GID="$(id -u orange):$(id -g orange)"

wait_docker() {
  for _ in $(seq 1 60); do docker version >/dev/null 2>&1 && return 0; sleep 1; done
  fail "docker does not answer"
}

say "Docker's address pools and sysbox $SYSBOX_VERSION"
[ "$(uname -m)" = x86_64 ] || fail "the pinned sysbox package is for x86_64"
install -d -m 0755 /etc/docker
# Merged into what daemon.json holds (the sysbox installer adds its runtime there): only keys that are missing.
daemon_json=$(DOCKER_BIP="$DOCKER_BIP" DOCKER_POOLS="$DOCKER_POOLS" python3 - <<'PY'
import json, os
path = "/etc/docker/daemon.json"
current = {}
if os.path.exists(path):
    with open(path) as f:
        text = f.read().strip()
    current = json.loads(text) if text else {}
wanted = dict(current)
wanted.setdefault("bip", os.environ["DOCKER_BIP"])
wanted.setdefault("default-address-pools", json.loads(os.environ["DOCKER_POOLS"]))
if wanted != current:
    with open(path + ".tmp", "w") as f:
        json.dump(wanted, f, indent=2)
        f.write("\n")
    os.replace(path + ".tmp", path)
    print("changed")
PY
)
if [ "$daemon_json" = changed ]; then
  # A bridge address and address pools take a restart of Docker: orange stops first (it comes back below,
  # Postgres and ntfy with compose), so no run dies under it.
  echo "daemon.json changed: restarting Docker"
  stop_orange
  systemctl restart docker.service
  wait_docker
fi
sysbox_package() { dpkg-query -W -f='${Status} ${Version}' sysbox-ce 2>/dev/null || true; }
sysbox_at_pin() {
  case "$(sysbox_package)" in "install ok installed "*) ;; *) return 1;; esac
  sysbox_package | grep -E " ([0-9]+:)?${SYSBOX_VERSION}([.-]|\$)" >/dev/null \
    || sysbox-runc --version 2>/dev/null | grep -E "version:[[:space:]]+${SYSBOX_VERSION}([^0-9.]|\$)" >/dev/null
}
if ! sysbox_at_pin; then
  # The package first, checked, and the package lists: nothing is stopped or removed before they are here.
  DEB_DIR=$(mktemp -d)
  curl -fsSL -o "$DEB_DIR/$SYSBOX_DEB" "$SYSBOX_URL"
  echo "$SYSBOX_SHA256  $DEB_DIR/$SYSBOX_DEB" | sha256sum -c --quiet - \
    || fail "$SYSBOX_DEB does not match its pinned sha256"
  apt-get update -qq
  case "$(sysbox_package)" in
    "install ok installed "*)
      # An upgrade is a removal and an install, with no sysbox container left: those are orange's runs (and
      # its builds), so orange stops first and its run containers go.
      echo "sysbox: replacing $(sysbox_package | awk '{print $NF}') with $SYSBOX_VERSION"
      stop_orange
      docker ps -aq --filter label=orange.run | xargs -r docker rm -f >/dev/null
      DEBIAN_FRONTEND=noninteractive apt-get remove -y --purge sysbox-ce >/dev/null
      ;;
  esac
  # The spike: with bip and the pools in place the installer adds its runtime to daemon.json and reloads
  # Docker, without a restart.
  DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "$DEB_DIR/$SYSBOX_DEB" >/dev/null
  rm -rf "$DEB_DIR"
  DEB_DIR=
  sysbox_at_pin || fail "sysbox is not at $SYSBOX_VERSION after its install"
fi
wait_docker

say "the builder image"
# The pinned dind image under the name orange starts builds from; orange never pulls it itself.
docker image inspect "$BUILDER_PIN" >/dev/null 2>&1 || docker pull -q "$BUILDER_PIN" >/dev/null
docker tag "$BUILDER_PIN" "$BUILDER_IMAGE"

say "the run network"
if ip -4 route | grep -v "dev $RUN_BRIDGE" | grep -q "^${RUN_SUBNET%.*}\."; then
  fail "$RUN_SUBNET is already routed on this host; pick another RUN_SUBNET"
fi
if docker network inspect "$RUN_NETWORK" >/dev/null 2>&1; then
  seen=$(docker network inspect "$RUN_NETWORK" --format '{{range .IPAM.Config}}{{.Subnet}} {{.Gateway}}{{end}} {{index .Options "com.docker.network.bridge.enable_icc"}}')
  [ "$seen" = "$RUN_SUBNET $RUN_GATEWAY false" ] \
    || fail "the network $RUN_NETWORK exists as '$seen'; remove it (no run may be using it) and rerun"
else
  docker network create --driver bridge --subnet "$RUN_SUBNET" --gateway "$RUN_GATEWAY" \
    --opt com.docker.network.bridge.name="$RUN_BRIDGE" \
    --opt com.docker.network.bridge.enable_icc=false \
    --label orange.managed=true "$RUN_NETWORK" >/dev/null
fi
# orange binds the gateway's address; after a reboot it may start before Docker has the bridge up.
echo 'net.ipv4.ip_nonlocal_bind = 1' > /etc/sysctl.d/60-orange.conf
sysctl -q -p /etc/sysctl.d/60-orange.conf

say "the environment file"
# Kept: whatever was generated before. Replaced: the secrets from push-secrets.sh and the fixed
# settings below. Added: whatever is missing. Mode 600, root's: systemd reads it before it drops to orange.
NTFY_TOKEN_IN_FILE=$(sed -n 's/^ORANGE_NTFY_TOKEN=//p' "$ENV_FILE" 2>/dev/null || true)
ENV_FILE="$ENV_FILE" SECRETS="$SECRETS" PUBLIC_URL="$PUBLIC_URL" PORT="$PORT" NTFY_PORT="$NTFY_PORT" \
RUN_GATEWAY="$RUN_GATEWAY" HOME_DIR="$HOME_DIR" ORANGE_ZONE="${ORANGE_ZONE:-}" NTFY_IMAGE="$NTFY_IMAGE" \
MIRROR_IMAGE="$MIRROR_IMAGE" MIRROR_PORT="$MIRROR_PORT" MIRROR_CONTAINER="$MIRROR_CONTAINER" MIRROR_DIR="$MIRROR_DIR" \
MIRROR_USER="$ORANGE_UID_GID" MIRROR_HUB="$MIRROR_HUB" \
python3 - <<'PY'
import os, secrets
path, sec, hub_path = os.environ["ENV_FILE"], os.environ["SECRETS"], os.environ["MIRROR_HUB"]

def read(p):
    out = {}
    if os.path.exists(p):
        for line in open(p):
            line = line.rstrip("\n")
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                out[k] = v
    return out

env = read(path)
env.update({k: v for k, v in read(sec).items() if v})
# The Docker Hub token is the mirror's alone: moved out of orange's environment into a file of its own.
hub = read(hub_path)
for k in ("ORANGE_MIRROR_HUB_USER", "ORANGE_MIRROR_HUB_TOKEN"):
    if env.get(k):
        hub[k] = env[k]
    env.pop(k, None)
if hub:
    fd = os.open(hub_path + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        f.write("# The registry mirror's Docker Hub login (read-only token). Only setup.sh reads it.\n")
        for k in sorted(hub):
            f.write(f"{k}={hub[k]}\n")
    os.replace(hub_path + ".tmp", hub_path)
generated = {
    "POSTGRES_PASSWORD": lambda: secrets.token_hex(24),
    "ORANGE_API_TOKEN": lambda: secrets.token_urlsafe(32),
    "ORANGE_NTFY_ATTENTION_TOPIC": lambda: "orange-" + secrets.token_hex(8),
    "NTFY_PHONE_PASSWORD": lambda: secrets.token_urlsafe(18),
    "NTFY_ORANGE_PASSWORD": lambda: secrets.token_urlsafe(24),
}
for k, make in generated.items():
    if not env.get(k):
        env[k] = make()
h, gw = os.environ["HOME_DIR"], os.environ["RUN_GATEWAY"]
env.update({
    "SPRING_DATASOURCE_URL": "jdbc:postgresql://127.0.0.1:5432/orange",
    "SPRING_DATASOURCE_USERNAME": "orange",
    "SPRING_DATASOURCE_PASSWORD": env["POSTGRES_PASSWORD"],
    "SERVER_ADDRESS": "127.0.0.1",
    "SERVER_PORT": os.environ["PORT"],
    # Where the run network reaches orange, and what runs call that address.
    "ORANGE_SERVER_EXTRA_ADDRESSES": gw,
    "ORANGE_RUNNER_HOST_ADDRESS": gw,
    "ORANGE_RUNNER_ISOLATION": "container",
    "ORANGE_REPOS_ROOT": h + "/repos",
    "WORKTREES_ROOT": h + "/worktrees",
    "ORANGE_RUN_ROOT": h + "/runs",
    "LOGGING_FILE_NAME": h + "/logs/orange.log",
    "ORANGE_PUBLIC_URL": os.environ["PUBLIC_URL"],
    "ORANGE_NTFY_URL": "http://127.0.0.1:" + os.environ["NTFY_PORT"],
    "NTFY_IMAGE": os.environ["NTFY_IMAGE"],
    # The registry mirror: what compose starts, where sysbox daemons pull through, what ImageRetention caps.
    # orange.runner.memory-budget (ORANGE_RUNNER_MEMORY_BUDGET) is added once orange runs, below; the
    # per-kind container limits stay at orange's defaults.
    "MIRROR_IMAGE": os.environ["MIRROR_IMAGE"],
    "MIRROR_USER": os.environ["MIRROR_USER"],
    "MIRROR_ADDR": gw + ":" + os.environ["MIRROR_PORT"],
    "ORANGE_RUNNER_MIRROR": "http://" + gw + ":" + os.environ["MIRROR_PORT"],
    "ORANGE_IMAGES_MIRROR_DIR": os.environ["MIRROR_DIR"],
    "ORANGE_IMAGES_MIRROR_CONTAINER": os.environ["MIRROR_CONTAINER"],
    # orange's self-deploy (R7 spec §5.4, §5.6): written every time, since they must be the supervisor's own paths
    # (its RELEASES_IN and OPT/DEPLOYED).
    "ORANGE_DEPLOY_RELEASES_DIR": h + "/releases",
    "ORANGE_DEPLOY_DEPLOYED_FILE": "/opt/orange/DEPLOYED",
    # No OpenTelemetry collector here (the laptop's Grafana LGTM is for development).
    "MANAGEMENT_OTLP_METRICS_EXPORT_ENABLED": "false",
    "MANAGEMENT_OTLP_TRACING_EXPORT_ENABLED": "false",
    "MANAGEMENT_OTLP_LOGGING_EXPORT_ENABLED": "false",
    "MANAGEMENT_TRACING_EXPORT_ENABLED": "false",
})
if os.environ["ORANGE_ZONE"]:
    env["ORANGE_NOTIFY_ZONE"] = os.environ["ORANGE_ZONE"]
missing = [k for k in ("CLAUDE_CODE_OAUTH_TOKEN", "ORANGE_GITHUB_TOKENS") if not env.get(k)]
if missing:
    print("setup: warning: no " + ", ".join(missing) + " yet (run deploy/push-secrets.sh)")
tmp = path + ".tmp"
fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
with os.fdopen(fd, "w") as f:
    f.write("# orange on this host. Written by /opt/orange/deploy/setup.sh; secrets come from push-secrets.sh.\n")
    for k in sorted(env):
        f.write(f"{k}={env[k]}\n")
os.replace(tmp, path)
PY
get() { sed -n "s/^$1=//p" "$ENV_FILE"; }

say "Postgres, ntfy and the registry mirror"
sed "s|@BASE_URL@|$NTFY_PUBLIC_URL|" "$OPT/deploy/ntfy/server.yml.tmpl" > "$ETC/ntfy/server.yml"
chmod 0644 "$ETC/ntfy/server.yml"
# The mirror's config, with the Docker Hub login when there is one: readable by root and by the mirror
# (which runs as orange's uid and gid), by nobody else.
mirror_config=$(MIRROR_TEMPLATE="$OPT/deploy/mirror.yml" MIRROR_CONFIG="$MIRROR_CONFIG" MIRROR_HUB="$MIRROR_HUB" \
  ORANGE_GID="$(id -g orange)" python3 - <<'PY'
import json, os
path, hub_path = os.environ["MIRROR_CONFIG"], os.environ["MIRROR_HUB"]
text = open(os.environ["MIRROR_TEMPLATE"]).read()
hub = {}
if os.path.exists(hub_path):
    for line in open(hub_path):
        line = line.rstrip("\n")
        if line and not line.startswith("#") and "=" in line:
            k, v = line.split("=", 1)
            hub[k] = v
user, token = hub.get("ORANGE_MIRROR_HUB_USER", ""), hub.get("ORANGE_MIRROR_HUB_TOKEN", "")
if user and token:
    # proxy is the template's last block; JSON strings are YAML strings.
    text = text.rstrip("\n") + "\n  username: " + json.dumps(user) + "\n  password: " + json.dumps(token) + "\n"
elif user or token:
    print("setup: warning: the mirror needs both ORANGE_MIRROR_HUB_USER and ORANGE_MIRROR_HUB_TOKEN; pulling anonymously",
          file=__import__("sys").stderr)
old = open(path).read() if os.path.exists(path) else None
fd = os.open(path + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o640)
with os.fdopen(fd, "w") as f:
    f.write(text)
os.chown(path + ".tmp", 0, int(os.environ["ORANGE_GID"]))
os.chmod(path + ".tmp", 0o640)
os.replace(path + ".tmp", path)
if old is not None and old != text:
    print("changed")
PY
)
compose() { docker compose -p orange --env-file "$ENV_FILE" -f "$OPT/deploy/compose.yaml" "$@"; }
compose up -d --wait --quiet-pull
# compose does not see a bind-mounted file change: the mirror reads its config again only when restarted.
if [ "$mirror_config" = changed ]; then
  docker restart "$MIRROR_CONTAINER" >/dev/null
  compose up -d --wait mirror
fi
# The weekly garbage-collect, with the mirror's user and image filled in.
sed -e "s|@MIRROR_USER@|$ORANGE_UID_GID|" -e "s|@MIRROR_IMAGE@|$MIRROR_IMAGE|" \
  "$OPT/deploy/orange-mirror-gc.service" > /etc/systemd/system/orange-mirror-gc.service
install -m 0644 "$OPT/deploy/orange-mirror-gc.timer" /etc/systemd/system/orange-mirror-gc.timer
systemctl daemon-reload
systemctl enable --now orange-mirror-gc.timer >/dev/null 2>&1
ntfy_cli() { compose exec -T ntfy ntfy "$@"; }
TOPIC=$(get ORANGE_NTFY_ATTENTION_TOPIC)
users=$(ntfy_cli user list 2>&1 || true)
for u in orange phone; do
  if ! grep -q "^user $u " <<<"$users"; then
    # The password goes in through the environment, never an argv.
    NTFY_PASSWORD=$(get "NTFY_$(tr a-z A-Z <<<"$u")_PASSWORD") \
      compose exec -T -e NTFY_PASSWORD ntfy ntfy user add "$u" >/dev/null
  fi
done
ntfy_cli access orange "$TOPIC" rw >/dev/null
ntfy_cli access phone "$TOPIC" ro >/dev/null
if [ -z "$NTFY_TOKEN_IN_FILE" ]; then
  token=$(ntfy_cli token add --label=orange orange 2>&1 | grep -o 'tk_[a-z0-9]*' | head -1)
  [ -n "$token" ] || fail "ntfy did not give orange a token"
  printf 'ORANGE_NTFY_TOKEN=%s\n' "$token" >> "$ENV_FILE"
fi

say "Claude Code $CLAUDE_CODE_VERSION on the host (plan, brief and judge runs)"
# Installed by root itself, never from orange's home: the pinned version's binary straight from Claude Code's
# releases, checked against the sha256 in that version's manifest, into a root-owned /usr/local/bin (on orange's
# PATH). Root never runs it: the version is asked as orange.
claude_at_pin() { # the exact version as one word of the output, never a part of another version
  local out
  out=$(sudo -u orange -H sh -c 'cd / && exec /usr/local/bin/claude --version' 2>/dev/null) || return 1
  [[ " $(printf '%s' "$out" | tr -s '[:space:]' ' ') " == *" $CLAUDE_CODE_VERSION "* ]]
}
if ! claude_at_pin; then
  CLAUDE_DL=$(mktemp -d)
  curl -fsSL -o "$CLAUDE_DL/manifest.json" "$CLAUDE_RELEASES/$CLAUDE_CODE_VERSION/manifest.json" \
    || fail "could not fetch Claude Code $CLAUDE_CODE_VERSION's manifest"
  claude_sum=$(python3 -I -c 'import json, sys; print(json.load(open(sys.argv[1]))["platforms"]["linux-x64"]["checksum"])' \
    "$CLAUDE_DL/manifest.json" 2>/dev/null || true)
  [[ $claude_sum =~ ^[0-9a-f]{64}$ ]] || fail "Claude Code $CLAUDE_CODE_VERSION's manifest has no linux-x64 sha256"
  curl -fsSL -o "$CLAUDE_DL/claude" "$CLAUDE_RELEASES/$CLAUDE_CODE_VERSION/linux-x64/claude" \
    || fail "could not fetch Claude Code $CLAUDE_CODE_VERSION"
  echo "$claude_sum  $CLAUDE_DL/claude" | sha256sum -c --quiet - \
    || fail "Claude Code $CLAUDE_CODE_VERSION does not match its manifest's sha256"
  install -o root -g root -m 0755 "$CLAUDE_DL/claude" /usr/local/bin/claude.new
  mv -f /usr/local/bin/claude.new /usr/local/bin/claude
  rm -rf "$CLAUDE_DL"
  CLAUDE_DL=
  claude_at_pin || fail "claude is not at $CLAUDE_CODE_VERSION"
fi

say "the worker image"
want=$(cat "$OPT/worker/orange-layer.Dockerfile" "$OPT/worker/entry" "$OPT/worker/build.sh" | sha256sum | cut -c1-16)
# What it was built from is root's (a file in orange's home could be a link root would write through); the build's
# log is written by orange itself.
have=$(cat "$ETC/worker-inputs" 2>/dev/null || true)
if [ "$want" != "$have" ] || ! docker image inspect orange-worker:local >/dev/null 2>&1; then
  # As orange: the image's agent user gets orange's uid.
  # The log may be root's from an earlier setup: orange removes it first (logs/ is orange's), then writes its own.
  sudo -u orange -H bash -c "cd '$OPT/worker' && rm -f '$HOME_DIR/logs/worker-build.log' && ./build.sh > '$HOME_DIR/logs/worker-build.log' 2>&1" \
    || fail "the worker image did not build: $HOME_DIR/logs/worker-build.log"
  echo "$want" > "$ETC/worker-inputs"
fi

say "the supervisor"
# orange writes built jars to its releases (root reads them); the supervisor copies them into OPT/releases, which,
# like OPT, only root may write (it refuses to deploy otherwise). Its state and the database dumps are root's alone.
install -d -o root -g root -m 0755 "$OPT" "$OPT/releases"
chown root:root "$OPT" "$OPT/releases"
chmod 0755 "$OPT" "$OPT/releases"
# (orange's releases directory is made with orange's others, above.)
install -d -o root -g root -m 0700 "$DEPLOYER_STATE" "$DEPLOYER_STATE/dumps"
install -d -o root -g root -m 0755 "$DEPLOY_LOG_DIR"
touch "$DEPLOY_LOG_DIR/deploys.log"
chown root:root "$DEPLOY_LOG_DIR/deploys.log"
chmod 0640 "$DEPLOY_LOG_DIR/deploys.log"
bash -n "$OPT/deploy/orange-deployer" || fail "the supervisor script does not parse"
install -o root -g root -m 0755 "$OPT/deploy/orange-deployer" "$DEPLOYER"
install -o root -g root -m 0644 "$OPT/deploy/orange-deployer.service" /etc/systemd/system/orange-deployer.service
install -o root -g root -m 0644 "$OPT/deploy/orange-deployer.timer" /etc/systemd/system/orange-deployer.timer
systemctl daemon-reload
# Started once setup no longer changes orange (release_deployer, below), unless the user disabled it.
if [ "$DEPLOYER_WANTED" = 1 ]; then
  systemctl enable orange-deployer.timer >/dev/null 2>&1
  DEPLOYER_WAS_ACTIVE=1
else
  echo "the supervisor's timer stays disabled, as it was (systemctl enable --now orange-deployer.timer turns it on)"
fi

say "orange"
install -m 0644 "$OPT/deploy/orange.service" /etc/systemd/system/orange.service
systemctl daemon-reload
systemctl enable orange.service >/dev/null 2>&1
FROM_LAPTOP=0
if [ -f "$LAPTOP_JAR" ]; then
  [[ $LAPTOP_SHA =~ ^[0-9a-f]{64}$ ]] || fail "$LAPTOP_JAR came without its sha256 (ORANGE_JAR_SHA256): rerun deploy.sh"
  [[ $LAPTOP_HEAD =~ ^[0-9a-f]{40}$ ]] || fail "$LAPTOP_JAR came without its head (ORANGE_DEPLOY_HEAD): rerun deploy.sh"
  got=$(sha256sum "$LAPTOP_JAR" | cut -d' ' -f1)
  [ "$got" = "$LAPTOP_SHA" ] || fail "$LAPTOP_JAR is not the jar deploy.sh sent (sha256 $got): rerun deploy.sh"
  [ -f "$OPT/orange.jar" ] && mv -f "$OPT/orange.jar" "$OPT/orange.jar.prev"
  mv -f "$LAPTOP_JAR" "$OPT/orange.jar"
  FROM_LAPTOP=1
fi
chown root:root "$OPT/orange.jar"
chmod 0644 "$OPT/orange.jar"
healthy() {
  for _ in $(seq 1 90); do
    if curl -fsS "http://127.0.0.1:$PORT/actuator/health" 2>/dev/null | grep -q '"UP"'; then return 0; fi
    systemctl is-failed -q orange.service && return 1
    sleep 2
  done
  return 1
}
systemctl restart orange.service
# From here on orange is this run's to keep up: the jar swap below and the checks say what failed.
ORANGE_STOPPED=0
if ! healthy; then
  journalctl -u orange.service -n 40 --no-pager >&2 || true
  if [ -f "$OPT/orange.jar.prev" ]; then
    echo "setup: the new jar is not healthy; putting the previous one back" >&2
    mv -f "$OPT/orange.jar" "$OPT/orange.jar.bad"
    mv -f "$OPT/orange.jar.prev" "$OPT/orange.jar"
    systemctl restart orange.service
    healthy || fail "the previous jar is not healthy either"
  fi
  fail "orange is not healthy"
fi
if [ "$FROM_LAPTOP" = 1 ]; then
  # Still under the hold: the laptop's head is what runs now. Deploys orange had under way would put an older jar
  # over it, so they are superseded, and their deploy hold goes (a rollback_failed deploy's stays until resumed);
  # then the head goes into a laptop row (of no project: it counts for every project) and /opt/orange/DEPLOYED.
  # setup holds the supervisor's lock, so a deploying row is a dead tick's (a restoring or leave_stopped one refused
  # setup above): it is superseded too, and the phase file it left is removed.
  echo "the laptop deploy's record: ${LAPTOP_HEAD:0:7}"
  docker exec -i "$PG_CONTAINER" psql -U orange -d orange -v ON_ERROR_STOP=1 -At -X -q -v head="$LAPTOP_HEAD" <<'SQL' \
    || fail "orange runs ${LAPTOP_HEAD:0:7}, but its deploy record could not be written"
BEGIN;
UPDATE deploys SET status = 'superseded', note = 'a laptop deploy replaced it'
WHERE status IN ('approved', 'verifying', 'building', 'built', 'draining', 'ready', 'deploying');
DELETE FROM settings WHERE key = 'deploy_hold'
  AND NOT EXISTS (SELECT 1 FROM deploys d WHERE d.status = 'rollback_failed' AND d.id::text = settings.value->>'deploy_id');
INSERT INTO deploys (project_id, head_sha, status, note)
VALUES (NULL, :'head', 'laptop', 'deployed from the laptop by deploy.sh');
COMMIT;
SQL
  { (umask 022 && printf '%s\n' "$LAPTOP_HEAD" > "$OPT/DEPLOYED.new") && chown root:root "$OPT/DEPLOYED.new" \
      && chmod 0644 "$OPT/DEPLOYED.new" && mv -f "$OPT/DEPLOYED.new" "$OPT/DEPLOYED"; } \
    || fail "orange runs ${LAPTOP_HEAD:0:7}, but $OPT/DEPLOYED could not be written"
  rm -f "$DEPLOYER_STATE/phase" "$DEPLOYER_STATE/mark-note"
fi

say "the memory budget"
# The sum of the memory limits of the containers orange runs at once (R5 spec §6.7): what is available now,
# with orange, Postgres and ntfy up, less 1.5 GiB for the runs on the host (judge, decide, chat, brief) and
# orange's heap growth, rounded down to 0.5 GiB. Computed once; delete the line from the environment file and
# rerun to compute it again.
if [ -z "$(get ORANGE_RUNNER_MEMORY_BUDGET)" ]; then
  sleep 10  # orange settles after its start
  avail_kb=$(sed -n 's/^MemAvailable: *\([0-9]*\) kB$/\1/p' /proc/meminfo)
  budget_mb=$(( (avail_kb / 1024 - 1536) / 512 * 512 ))
  echo "MemAvailable with orange up: $((avail_kb / 1024)) MiB"
  if [ "$budget_mb" -ge 1024 ]; then
    printf 'ORANGE_RUNNER_MEMORY_BUDGET=%sMB\n' "$budget_mb" >> "$ENV_FILE"
    systemctl restart orange.service
    healthy || fail "orange is not healthy with its memory budget"
  else
    # Not a reason to leave the firewall and the checks undone: the budget stays unset (no memory gate).
    echo "setup: warning: too little memory available for a budget; ORANGE_RUNNER_MEMORY_BUDGET is not set" >&2
  fi
fi

say "the tailnet entry"
tailscale serve --bg --https=443 "http://127.0.0.1:$PORT" >/dev/null
tailscale serve --bg --https=8443 "http://127.0.0.1:$NTFY_PORT" >/dev/null

say "firewall and SSH"
ufw default deny incoming >/dev/null
ufw default allow outgoing >/dev/null
ufw allow 22/tcp >/dev/null                  # the way back in when Tailscale breaks
ufw allow 41641/udp >/dev/null               # Tailscale's direct connections
ufw allow in on tailscale0 >/dev/null
ufw allow in on "$RUN_BRIDGE" to "$RUN_GATEWAY" port "$PORT" proto tcp >/dev/null  # runs reach /mcp/worker
ufw allow in on "$RUN_BRIDGE" to "$RUN_GATEWAY" port "$MIRROR_PORT" proto tcp >/dev/null  # and the mirror
ufw insert 1 deny in on "$RUN_BRIDGE" to any port 22 proto tcp >/dev/null  # but not sshd
ufw --force enable >/dev/null
install -m 0644 "$OPT/deploy/orange-run-egress.service" /etc/systemd/system/orange-run-egress.service
systemctl daemon-reload
systemctl enable orange-run-egress.service >/dev/null 2>&1
systemctl restart orange-run-egress.service
# Passwords go off only once a key is known to let root in; nothing is written before that.
mkdir -p /run/sshd
keys=$(sshd -T 2>/dev/null | sed -n 's/^authorizedkeysfile //p' | tr ' ' '\n' | sed "s|%h|/root|; s|%u|root|; s|^\([^/]\)|/root/\1|")
has_key=0
for f in $keys; do [ -s "$f" ] && has_key=1; done
[ "$has_key" = 1 ] || fail "root has no authorized key ($keys); refusing to turn passwords off"
DROPIN=/etc/ssh/sshd_config.d/00-orange.conf
cat > "$DROPIN.new" <<'SSHD'
# Written by orange's setup.sh: keys only.
PermitRootLogin prohibit-password
PasswordAuthentication no
KbdInteractiveAuthentication no
SSHD
mv -f "$DROPIN.new" "$DROPIN"
sshd -t || { rm -f "$DROPIN"; fail "sshd refused the new config; left it as it was"; }
systemctl reload ssh.service 2>/dev/null || true

# Done with the jar, orange and Postgres: the supervisor may tick again.
release_deployer
if [ "$DEPLOYER_WANTED" = 1 ]; then systemctl enable --now orange-deployer.timer >/dev/null 2>&1; fi

say "checks"
API_TOKEN=$(get ORANGE_API_TOKEN)
probe() { # probe <args...>: one curl from a container on the run network, as a run makes it
  docker run --rm --network "$RUN_NETWORK" --add-host "host.docker.internal:$RUN_GATEWAY" \
    --cap-drop ALL --security-opt no-new-privileges --entrypoint curl orange-worker:local \
    -s -o /dev/null -w '%{http_code}' --max-time 5 "$@" || true
}
ok=1
check() { if [ "$2" = "$3" ]; then echo "ok    $1"; else echo "FAIL  $1: expected $2, got $3"; ok=0; fi; }
check "orange on loopback wants the token" 403 "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/tasks")"
check "orange on loopback with the token" 200 "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $API_TOKEN" "http://127.0.0.1:$PORT/tasks")"
check "a run is refused the operator API, token or not" 403 "$(probe -H "Authorization: Bearer $API_TOKEN" "http://host.docker.internal:$PORT/tasks")"
check "a run reaches /mcp/worker (which wants its run token)" 401 "$(probe -X POST "http://host.docker.internal:$PORT/mcp/worker")"
check "a run does not reach Postgres" 000 "$(probe "http://$RUN_GATEWAY:5432/")"
check "a run does not reach ntfy" 000 "$(probe "http://$RUN_GATEWAY:$NTFY_PORT/")"
check "a run does not reach sshd" 000 "$(probe "http://$RUN_GATEWAY:22/")"
check "a run does not reach the tailnet (MagicDNS)" 000 "$(probe http://100.100.100.100/)"
check "a run does not reach link-local (metadata)" 000 "$(probe http://169.254.169.254/)"
check "a run reaches the internet" 200 "$(probe https://api.github.com/zen)"
ntfy_anon=$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$NTFY_PORT/$TOPIC/json?poll=1")
check "ntfy wants an account" refused "$(case $ntfy_anon in 401|403) echo refused;; *) echo "$ntfy_anon";; esac)"
check "sshd: keys only" "passwordauthentication no permitrootlogin without-password" \
  "$(sshd -T 2>/dev/null | grep -E '^(permitrootlogin|passwordauthentication) ' | sort | tr '\n' ' ' | sed 's/ $//')"
check "ufw is active" active "$(ufw status | sed -n 's/^Status: //p')"

# R5: the mirror, sysbox, the limits and the disk.
check "the mirror answers on the run gateway" 200 "$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://$RUN_GATEWAY:$MIRROR_PORT/v2/")"
check "the mirror is not on loopback" 000 "$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://127.0.0.1:$MIRROR_PORT/v2/")"
check "a run reaches the mirror" 200 "$(probe "http://$RUN_GATEWAY:$MIRROR_PORT/v2/")"
check "a run container's --memory is its cgroup's memory.max" 536870912 \
  "$(docker run --rm --network none --memory 512m --memory-swap 512m --cap-drop ALL --security-opt no-new-privileges \
      --entrypoint cat orange-worker:local /sys/fs/cgroup/memory.max 2>&1 || true)"
check "sysbox runs" active "$(systemctl is-active sysbox 2>/dev/null || true)"
check "docker info lists sysbox-runc" yes \
  "$(docker info --format '{{json .Runtimes}}' 2>/dev/null | grep '"sysbox-runc"' >/dev/null && echo yes || echo no)"
# A sysbox container as an evidence-docker run is one: on the run network, its own dockerd pulling through the
# mirror, a host directory mounted read-only.
SYSCHK=orange-setup-sysbox
CHECK_DIR=$(mktemp -d)
docker rm -f "$SYSCHK" >/dev/null 2>&1 || true
sysbox_up=no
if docker run -d --rm --runtime=sysbox-runc --name "$SYSCHK" --network "$RUN_NETWORK" \
    --add-host "host.docker.internal:$RUN_GATEWAY" --memory 1g --memory-swap 1g \
    --mount "type=bind,src=$CHECK_DIR,dst=/mnt/ro,readonly" --entrypoint dockerd "$BUILDER_IMAGE" \
    --registry-mirror="http://$RUN_GATEWAY:$MIRROR_PORT" --feature containerd-snapshotter=false >/dev/null; then
  for _ in $(seq 1 60); do
    if docker exec "$SYSCHK" docker version >/dev/null 2>&1; then sysbox_up=yes; break; fi
    sleep 1
  done
fi
sysprobe() { # sysprobe <wget args...>: the HTTP status a request from inside the sysbox container gets (000: none)
  # shellcheck disable=SC2016  # expanded by the container's shell
  docker exec "$SYSCHK" sh -c 'code=$(wget -q -S -O /dev/null -T 5 "$@" 2>&1 | sed -n "s|^ *HTTP/[0-9.]* \([0-9][0-9]*\).*|\1|p" | tail -n1); echo "${code:-000}"' \
    sysprobe "$@" 2>/dev/null || echo 000
}
check "a sysbox container on the run network starts dockerd" yes "$sysbox_up"
check "its dockerd pulls hello-world and runs it" yes \
  "$(docker exec "$SYSCHK" docker run --rm hello-world 2>&1 | grep 'Hello from Docker!' >/dev/null && echo yes || echo no)"
check "the pull went through the mirror" yes \
  "$(curl -s --max-time 5 "http://$RUN_GATEWAY:$MIRROR_PORT/v2/_catalog" | grep '"library/hello-world"' >/dev/null && echo yes || echo no)"
check "a sysbox container is refused the operator API, token or not" 403 \
  "$(sysprobe --header "Authorization: Bearer $API_TOKEN" "http://host.docker.internal:$PORT/tasks")"
check "a sysbox container does not reach Postgres" 000 "$(sysprobe "http://$RUN_GATEWAY:5432/")"
check "a sysbox container does not reach the tailnet (MagicDNS)" 000 "$(sysprobe http://100.100.100.100/)"
check "a sysbox container does not reach link-local (metadata)" 000 "$(sysprobe http://169.254.169.254/)"
ro=$(docker exec "$SYSCHK" sh -c 'touch /mnt/ro/x 2>/dev/null && echo written || echo refused' 2>/dev/null || echo "no answer")
[ -z "$(ls -A "$CHECK_DIR")" ] || ro=written
check "its root cannot write its read-only mount" refused "$ro"
docker rm -f "$SYSCHK" >/dev/null 2>&1 || true
# The disk (R5 spec §8): orange's own images beside 30 GB of project images, the mirror's cap, and sysbox's
# inner stores (transient, one sysbox container at a time).
docker_bytes=$(docker system df --format '{{json .}}' | python3 -c '
import json, re, sys
units = {"B": 1, "kB": 1e3, "KB": 1e3, "MB": 1e6, "GB": 1e9, "TB": 1e12}
total = 0
for line in sys.stdin:
    row = json.loads(line)
    if row.get("Type") in ("Images", "Build Cache"):
        m = re.match(r"([0-9.]+)\s*([kKMGT]?B)", row.get("Size", "0B"))
        if m:
            total += float(m.group(1)) * units[m.group(2)]
print(int(total))')
bytes_of() { du -sb "$1" 2>/dev/null | cut -f1 || true; }
within() { if [ "${1:-0}" -le "$2" ]; then echo within; else echo "over: $(( ${1:-0} / 1000000000 )) GB"; fi; }
check "Docker's images and build cache within 32 GB" within "$(within "$docker_bytes" 32000000000)"
check "the mirror within 15 GB" within "$(within "$(bytes_of "$MIRROR_DIR")" 15000000000)"
check "sysbox's inner stores within 8 GB" within "$(within "$(bytes_of /var/lib/sysbox)" 8000000000)"

# R7: the supervisor, its directories, and its way to Postgres.
if [ "$DEPLOYER_WANTED" = 1 ]; then
  check "the supervisor's timer is active" active "$(systemctl is-active orange-deployer.timer 2>/dev/null || true)"
  check "the supervisor's timer is enabled" enabled "$(systemctl is-enabled orange-deployer.timer 2>/dev/null || true)"
else
  check "the supervisor's timer stays disabled, as the user left it" yes \
    "$(systemctl is-enabled -q orange-deployer.timer 2>/dev/null && echo no || echo yes)"
fi
check "the supervisor script parses" yes "$(bash -n "$DEPLOYER" 2>/dev/null && echo yes || echo no)"
check "the supervisor script is root's, 755" "root 755" "$(stat -c '%U %a' "$DEPLOYER" 2>&1 || true)"
for spec in "$OPT:root 755" "$OPT/releases:root 755" "$OPT/orange.jar:root 644" "$HOME_DIR/releases:orange 750" \
    "$DEPLOYER_STATE:root 700" "$DEPLOYER_STATE/dumps:root 700" "$DEPLOY_LOG_DIR:root 755"; do
  check "${spec%%:*} is ${spec#*:}" "${spec#*:}" "$(stat -c '%U %a' "${spec%%:*}" 2>&1 || true)"
done
check "pg_dump in the Postgres container" yes \
  "$(docker exec "$PG_CONTAINER" pg_dump --version >/dev/null 2>&1 && echo yes || echo no)"
check "pg_restore in the Postgres container" yes \
  "$(docker exec "$PG_CONTAINER" pg_restore --version >/dev/null 2>&1 && echo yes || echo no)"
check "the supervisor's psql reads the deploys table" t \
  "$(docker exec "$PG_CONTAINER" psql -U orange -d orange -v ON_ERROR_STOP=1 -At -X -q \
      -c 'SELECT count(*) >= 0 FROM deploys' 2>&1 || true)"

echo
echo "memory-budget: $(get ORANGE_RUNNER_MEMORY_BUDGET)"
echo "public-url: $PUBLIC_URL"
echo "ntfy-url: $NTFY_PUBLIC_URL"
[ "$ok" = 1 ] || fail "some checks failed"
echo "setup: done"
