# Deploying orange to the VPS

orange runs on one always-on Linux host (remote-first spec §6, R3). The laptop runs only the Claude
Code plugin. Everything here is idempotent: rerun it for every new version.

```
deploy/deploy.sh [host]          # build, copy, send the secrets, set up, check (default host: orange-vps)
deploy/push-secrets.sh [host]    # only send the secrets again, then restart orange
```

`host` is an SSH alias for root on the VPS. The host needs Ubuntu 24.04 with Docker (and Compose),
a JDK 27 as `/usr/bin/java`, and Tailscale logged in with MagicDNS and HTTPS certificates on.
Nothing host-specific is in this repo: the tailnet name and addresses are read on the host.

## What `setup.sh` does there

- **The user `orange`** (system user, home `/var/lib/orange`, in the `docker` group). orange runs
  as it, never as root.
- **sysbox** (R5 spec §4, §11; the pins and what the spike settled are in
  `docs/superpowers/notes/2026-12-13-r5-spike.md`): sysbox CE 0.7.2 from its release's `.deb`, checked
  against its pinned sha256. It runs the containers that have a Docker daemon of their own: image builds
  and evidence-docker runs. First `bip` and `default-address-pools` go into `/etc/docker/daemon.json`
  (merged: only missing keys are added; Docker is restarted, with orange stopped, only when the file
  changed): with them in place the installer adds its `sysbox-runc` runtime and reloads Docker without
  restarting it. Nothing happens when 0.7.2 is installed. Another version is an upgrade: orange stops,
  its `orange.run` containers are removed, sysbox is removed and the pinned one installed.
- **The builder image** `orange-builder:local`: the pinned `docker:29.9.3-dind` digest, pulled and
  tagged. Project images are built in it, under sysbox; orange never pulls it itself.
- **`orange.service`** (systemd): `java -jar /opt/orange/orange.jar` with
  `/etc/orange/orange.env`, in container mode. A new jar that does not get healthy is swapped back
  for the previous one. `OOMScoreAdjust=-800`, which its children inherit: the runs on the host (judge,
  brief, chat) and the docker clients; containers are dockerd's children and keep their own.
- **Postgres 18 and ntfy** (`compose.yaml`, project `orange`), published on 127.0.0.1 only.
  ntfy needs an account for everything: the user `orange` publishes, the user `phone` reads.
  Postgres has `oom_score_adj: -800`: without swap the kernel's OOM killer would otherwise choose
  among orange, Postgres and the runs; the runs have memory limits of their own.
- **The registry mirror** `orange-mirror` (`compose.yaml`, `mirror.yml`; R5 spec §7.3): the pinned
  `registry:2` as a pull-through cache of Docker Hub, which the daemons in sysbox containers pull through
  (`ORANGE_RUNNER_MIRROR`). Host networking, bound to the run gateway at port 5000 only, so runs reach it
  as they reach orange (ufw admits the run bridge to that port) and nothing else does. It runs as
  `orange`, with its data in `/var/lib/orange/mirror`. It only proxies: content is stored by digest, so
  no run can plant an image for another. Its size is bounded three ways: `ttl: 168h`, a weekly
  `garbage-collect` (`orange-mirror-gc.timer`: stop, collect, start), and orange's `ImageRetention`,
  which empties it when it passes `orange.images.mirror-max` (15 GB; `ORANGE_IMAGES_MIRROR_DIR`,
  `ORANGE_IMAGES_MIRROR_CONTAINER`).
- **The memory budget** `ORANGE_RUNNER_MEMORY_BUDGET` (R5 spec §6.7): the sum of the memory limits of
  the containers orange runs at once. Computed at the first deploy that has none, once orange is up:
  `MemAvailable` with orange, Postgres and ntfy running, less 1.5 GiB (for the runs on the host, judge,
  decide, chat and brief, and orange's heap growth), rounded down to 0.5 GiB: 5 GiB on a host with
  6.5 GiB available. It is kept after that; delete its line from `/etc/orange/orange.env` and rerun
  `setup.sh` to compute it again. The deploy prints it as `memory-budget`, and `MemAvailable` beside it
  when it computes one; with too little memory it leaves the budget unset (no memory gate) and says so. The per-kind container
  limits stay at orange's defaults (`orange.runner.container.limits`).
- **The run network** `orange-runs`: a fixed subnet, bridge `orange-runs0`, ICC off. orange listens
  on 127.0.0.1 and on that bridge's gateway, and runs call the gateway `host.docker.internal`.
- **Claude Code** at the worker image's pinned version as `/usr/local/bin/claude`, for the runs
  that stay on the host (plan, brief, judge). **The worker image** `orange-worker:local`, built as
  `orange` whenever `orange/worker/` changes.
- **The tailnet entry**: `tailscale serve` gives HTTPS on the host's MagicDNS name: port 443 is
  orange, port 8443 is ntfy.
- **Firewall and SSH**: ufw denies everything incoming but SSH, Tailscale (the `tailscale0`
  interface and its UDP port) and the run bridge to orange's port (not to sshd). sshd takes keys
  only, and only once root is known to have a key.
- **What runs may not reach** (`run-egress.sh`, kept by `orange-run-egress.service`): the tailnet
  (100.64.0.0/10), link-local addresses (a provider's metadata service) and the private ranges,
  dropped in the raw table as they come off the run bridge. Filtering in FORWARD would not hold:
  Tailscale's chain there accepts everything bound for `tailscale0` first, and Docker forwards
  bridge traffic past ufw. The internet stays open to runs.
- **Checks**:
  - the API wants the token;
  - a container on the run network gets 403 everywhere but `/mcp/worker`, and cannot reach
    Postgres, ntfy, sshd, the tailnet or link-local addresses, but does reach the internet and the
    mirror (which is not on loopback);
  - ntfy wants an account;
  - sshd and ufw are as above;
  - sysbox runs and `docker info` lists `sysbox-runc`; a sysbox container on the run network starts
    `dockerd`, pulls `hello-world` through the mirror (the mirror's catalog then has it) and runs it,
    gets 403 from the operator API, reaches neither Postgres, the tailnet nor link-local addresses,
    and its root cannot write its read-only mount;
  - a run container's `--memory` is its cgroup's `memory.max`;
  - the disk (R5 spec §8): Docker's images and build cache within 32 GB (30 for project images),
    the mirror within 15 GB, `/var/lib/sysbox` within 8 GB.

  `SysboxLiveIT` covers what these do not (orange's own entrypoint under sysbox, Testcontainers in
  it, the builder and its smoke checks): on the VPS, as `orange`, from a checkout,
  `cd orange && ./gradlew liveTest --tests '*SysboxLiveIT'`; with `SYSBOX_IT_MIRROR=http://<run
  gateway>:5000` it pulls through the mirror. Its sysbox containers (the builder at 3g, evidence-docker
  at 4g) are outside orange's memory budget and sysbox slot: pause orange first (`orange_pause`, or
  `POST /scheduler/pause`) and resume it after.
- **A failed setup keeps orange up.** Downloads and checks come before anything is stopped; a step that
  stops orange (a restart of Docker for `daemon.json`, a sysbox upgrade) is undone on any early exit:
  compose and orange are started again.

## Where things are

| What | Where |
| --- | --- |
| The secrets you rotate: `CLAUDE_CODE_OAUTH_TOKEN`, `ORANGE_GITHUB_TOKENS` | the laptop's `orange/.env`; then `deploy/push-secrets.sh` |
| orange's whole environment (generated passwords, the API token, ntfy's token and topic) | `/etc/orange/orange.env` on the VPS (root, 600) |
| The API token the plugin needs | `ORANGE_API_TOKEN` in that file |
| The phone's ntfy login | user `phone`, password `NTFY_PHONE_PASSWORD` in that file |
| The memory budget | `ORANGE_RUNNER_MEMORY_BUDGET` in that file (computed once, kept) |
| An optional Docker Hub login for the mirror (200 pulls per 6 hours instead of 100) | put `ORANGE_MIRROR_HUB_USER` and `ORANGE_MIRROR_HUB_TOKEN` (a read-only token) in `/etc/orange/orange.env` and rerun `setup.sh`: it moves them to `/etc/orange/mirror-hub.env` (root, 600), out of orange's environment, and writes them only into the mirror's config, `/etc/orange/mirror.yml` (root:orange, 640). To remove the login, delete `/etc/orange/mirror-hub.env` and rerun `setup.sh` (empty values in `orange.env` are ignored) |
| The mirror's cache | `/var/lib/orange/mirror` |
| sysbox's inner stores | `/var/lib/sysbox` |
| Logs | `journalctl -u orange` and `/var/lib/orange/logs/orange.log` |
| Mirrors, worktrees, runs | `/var/lib/orange/{repos,worktrees,runs}` |

## On the laptop

The plugin reads `ORANGE_URL` (the `public-url` the deploy prints) and `ORANGE_API_TOKEN` from
Claude Code's environment, e.g. the `env` block of `~/.claude/settings.json`. The phone subscribes in
the ntfy app to the attention topic at the `ntfy-url` the deploy prints, logged in as `phone`. The
steering tab is a Claude Code session started with `ORANGE_STEERING=1` or in `~/.orange/steering`
(the alias in `plugin/README.md`).

## The chat app

The steering chats app is at `https://<vps>.<tailnet>.ts.net/app/` (the same name `tailscale serve`
gives orange). Open it on the laptop or the phone (on iOS, Share, Add to Home Screen) and paste the
`ORANGE_API_TOKEN` from `/etc/orange/orange.env` once per browser: orange then sets a cookie that
lasts 30 days and is renewed whenever the app is used. Nothing else is deployed for it: the app is
built into the jar. With `ORANGE_PUBLIC_URL` set, ntfy pushes open the chat they are about.
