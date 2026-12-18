# Deploying orange to the VPS

orange runs on one always-on Linux host (remote-first spec §6, R3). The laptop runs only the Claude
Code plugin. Everything here is idempotent: rerun it for every new version. Since R7 orange also deploys
its own new jar (see "orange deploys itself" below); the laptop deploy stays how everything else changes.

```
deploy/deploy.sh [host]               # build, copy, send the secrets, set up, check (default host: orange-vps)
deploy/deploy.sh --check-only [host]  # only the refusals below, then exit (0: this tree may be deployed)
deploy/push-secrets.sh [host]         # only send the secrets again, then restart orange
```

`deploy.sh` deploys only what is on GitHub. Before it builds anything it refuses:
- a tree that is not clean: a changed or an untracked file (commit or remove it first);
- an ignored file under `orange/src`: it would go into the jar all the same;
- a `HEAD` that is not on `origin/orange-e2e-base` (fetched first; it refuses too when that fetch fails):
  push it, and merge it there, first.

The jar goes up as `/opt/orange/orange.jar.laptop` with its sha256 and the head it was built from;
`setup.sh` puts it in place only when the sha256 matches, and writes the deploy record once it is healthy.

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
- **orange's directories** in its home (`runs`, `worktrees`, `repos`, `logs`, `mirror`, `releases`):
  made and given to `orange` through `orange-dirs.py`, which refuses a link or anything but a directory
  instead of following it (orange owns its home and could plant a link where root would write). Such a
  refusal stops setup: remove what it names and rerun.
- **Claude Code** at the worker image's pinned version as `/usr/local/bin/claude`, for the runs
  that stay on the host (brief, judge, chat, decide). Root installs it itself, never from orange's home:
  the pinned version's `manifest.json` from Claude Code's releases gives the linux-x64 sha256, and the
  binary downloaded beside it must match it. Root never runs it: its version is asked as `orange`.
  **The worker image** `orange-worker:local`, built as `orange` whenever `orange/worker/` changes (what it
  was built from is kept in `/etc/orange/worker-inputs`; the build log, written by orange, in
  `/var/lib/orange/logs/worker-build.log`).
- **The supervisor** of orange's self-deploy (R7): `orange-deployer` as `/usr/local/sbin/orange-deployer`
  (root, 755), `orange-deployer.service` and `orange-deployer.timer`, `/opt/orange` and
  `/opt/orange/releases` root's alone (the supervisor refuses to deploy otherwise),
  `/var/lib/orange-deployer` and its `dumps` (root, 700) and `/var/log/orange/deploys.log`; `python3`,
  `flock` and `timeout` are installed when missing. While setup changes the host, the supervisor holds
  still: its timer is stopped and its lock taken (setup waits up to an hour for a tick under way). After
  that the timer runs again on the first install, or when it was enabled before; a timer you disabled
  stays disabled across setup.
- **A laptop deploy's record**: once the uploaded jar is healthy, still with the supervisor held, every
  deploy orange had between `approved` and `ready` is superseded ("a laptop deploy replaced it"; an
  older jar would otherwise go over this one), and so is a `deploying` row a dead tick left (setup holds
  the supervisor's lock, so no tick is under way; the tick's phase file is removed too). Their deploy
  hold is deleted (never a failed rollback's), a `laptop` row goes into `deploys` and the head into
  `/opt/orange/DEPLOYED`. orange then counts that head as deployed and does not deploy it again. After a
  laptop deploy of a head older than the base branch's, `orange_deploy_now` asks for the base head again.
- **setup refuses** while the supervisor's phase file (`/var/lib/orange-deployer/phase`) says
  `restoring` or `leave_stopped`, or `/var/lib/orange-deployer/restoring` exists: the database or the
  version must be checked first (see "When a deploy goes wrong" below).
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
  - the supervisor: its timer active and enabled (or still disabled, as you left it), its script parses
    and is root's, its directories and `orange.jar` have their owners and modes, and `pg_dump`,
    `pg_restore` and its `psql` work in the Postgres container;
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

## orange deploys itself (R7)

The design is `docs/superpowers/specs/2026-12-14-orange-r7-self-deploy-design.md`; `CLAUDE.md` ("orange
deploys itself") is how the code does it.

**What deploys itself: orange's jar.** For the one project whose `self-deploy` convention is `auto` or
`ask` (default `off`; only you turn it on, from a chat with a tap), every new head of its base branch on
GitHub (orange's integrations and your own merges) becomes a deploy. orange checks it has passing
evidence on that exact head (or verifies it first), builds the jar in a container, holds new work and
waits up to 30 minutes for running runs, and marks the deploy `ready`. The supervisor, a root script
ticked every 30 s by `orange-deployer.timer`, then copies the jar into `/opt/orange/releases`, stops
orange, dumps the database when the change touches a migration, swaps the jar, starts orange and checks
it (healthy within 180 s, still healthy after 120 s more). A version that is not healthy is rolled back
(the previous jar, and the database from the dump) with a push. Under `auto` a change that adds a
migration or touches a guard path (the project's `risk-paths`), or whose diff cannot be read, asks you
first with one `deploy_approval` item; under `ask` every deploy does, and so does `auto` while the
project has no `risk-paths` convention of its own in force (the global defaults and
`orange.routing.risk.paths` do not count: "no risk-paths set: every deploy asks until they are"). A deploy is approved in the orange web app:
the item opens a chat, and approving there (its `approve` chip, or saying so) always shows a Confirm card that
you tap; typing it alone never approves. The steering tab (Claude Code) cannot approve one, only drop it. With
the API token, `POST /attention/{id}/resolve` answers it like any item (the operator API's own trust). orange is
down for about a minute per deploy.

The supervisor is root and orange is not, but `orange` is in the `docker` group (it always was: it starts
the run containers), and the docker group is root-equivalent on the host. The split between them is
defence in depth, not a hard boundary.

**What still deploys from the laptop** (D5): this directory's VPS setup (`deploy/vps/`, the supervisor
itself among it) and the worker image (`orange/worker/`), and with them the secrets, Claude Code on the
host and the host's setup. A head that changes files there files a `deploy_needs_laptop` item naming
them; its jar still deploys by the rule, and those files go live only with `deploy/deploy.sh`.

**How to stop it.**
- `orange_set self-deploy off` on orange's project: no new head becomes a deploy, and every deploy not
  yet in the supervisor's hands (`asking` up to `ready`) is dropped ("self-deploy turned off"), its
  queued verify and build cancelled and its hold lifted; a verify or build already running finishes and
  its result is dropped. A deploy already `deploying` cannot be stopped: root owns it until it is healthy
  or rolled back (`orange_set` says so).
- `ORANGE_DEPLOY_ENABLED=false` in `/etc/orange/orange.env` (and a restart): the same for every project.
- `systemctl disable --now orange-deployer.timer` on the VPS: the supervisor no longer ticks, so nothing
  is swapped in. A timer you disabled stays disabled across `setup.sh` (`systemctl enable --now
  orange-deployer.timer` turns it on again). With `self-deploy` still on, the next deploy that gets
  `ready` holds orange (see below): set `self-deploy` off as well.

### orange's own project

orange deploys only one project: `orange-ai`, on `cesarion161/orange`, base `orange-e2e-base`. Its
conventions:
- `evidence`: `[{"command": "cd orange && ./gradlew test", "kind": "tests", "timeout": "PT110M"}]` with
  `evidence-docker: true` (the suite needs Docker; on the VPS it has taken 50 to 71 minutes, and orange
  ends any verify after 2 hours);
- `self-deploy`: `auto`, and `off` for every other project;
- `risk-paths`: the guard paths (R7 spec §5.2). Under `auto` a deploy whose diff touches one asks first,
  and so does one that adds or changes a migration, whatever this list says:
  ```json
  ["orange/src/main/java/com/ai/orange/harness/**", "orange/src/main/java/com/ai/orange/config/**",
   "orange/src/main/java/com/ai/orange/mcp/**", "orange/src/main/java/com/ai/orange/roles/**",
   "orange/src/main/resources/roles/**", "orange/src/main/java/com/ai/orange/run/RunWorkspaces.java",
   "orange/src/main/java/com/ai/orange/deploy/**", "orange/src/main/resources/db/migration/**",
   "orange/worker/**", ".orange/**", "deploy/**"]
  ```
  These globs add to `orange.routing.risk.paths`: a task's diff that touches either is risky for review
  (`review: risky`). Change the list here first, then put it in force with
  `orange_set project=orange-ai key=risk-paths`.

### When a deploy goes wrong

All of it is in `/var/log/orange/deploys.log`, one line per step, and in `orange_deploys`.

- **A `ready` deploy and no supervisor holds orange.** orange keeps its deploy hold while a deploy is
  `ready`: nothing new starts (`orange_status` shows a `deploy hold:` line) until the supervisor takes
  it, which it does not with its timer disabled. After 5 minutes orange files an urgent `deploy_stuck`
  item. Start the timer (`systemctl enable --now orange-deployer.timer`) and look at its log, or run
  `orange_resume`: it drops a deploy `ready` for more than 5 minutes and lifts its hold (`orange_deploy_now` asks for it
  again later). A deploy `deploying` for more than 70 minutes files the same item; `orange_resume`
  does not touch it (the supervisor's next tick ends it).
- **`rollback_failed`** (a critical push): the new version was not healthy and neither was the rollback,
  or the supervisor stopped half-way after the swap. orange is stopped when the rollback or a restore
  failed; when a tick stopped in another step it was started with whichever jar was in place, which may
  be the new one. A tick that stopped before the swap changed nothing: that deploy is `rolled_back`
  ("stopped before the swap; nothing changed") with a normal push, and orange runs as it did.
  The deploy hold stays, and no other deploy goes past its approval, until you lift it. Look at the log,
  `systemctl status orange` and `/opt/orange/orange.jar` (against `orange.jar.prev` and
  `/opt/orange/releases`), put the jar you want in place and start orange, check that it runs the
  version you expect (`/opt/orange/DEPLOYED` names the last healthy head), and only then run
  `orange_resume` (or `POST /scheduler/resume`): it lifts that hold, and only that one.
  After a failed restore the database may be incomplete: restore it as below (a tick killed during a
  restore) before you start orange. `setup.sh` refuses to run until `/var/lib/orange-deployer/phase`
  no longer says `restoring` or `leave_stopped` and `/var/lib/orange-deployer/restoring` is gone: remove
  both once the database and the version are checked.
- **A tick killed during a restore** (SIGKILL, out of memory, power lost): the next tick sees the
  restoring marker before it asks the database and sends one critical push ("orange is stopped and will
  not start by itself"), whether or not the database answers; it does not repeat it for the same
  incident.
  While it restores, the supervisor keeps `/var/lib/orange-deployer/restoring`, and leaves it when the
  restore failed or the tick died: `orange.service` does not start while it exists (also not at boot),
  and `setup.sh` refuses to run. Signs: `/var/lib/orange-deployer/phase` reads `<deploy id> restoring`,
  and the log's last lines say `restoring the database from <dump>` with no `database restored` after
  them. To restore by hand, use the dump the log names for that deploy (`restoring the database from
  /var/lib/orange-deployer/dumps/<head>-<id8>-<time>.dump`: the newest one with that deploy's id8, never
  an older deploy's). First note whether the timer was enabled (`systemctl is-enabled
  orange-deployer.timer`), then:
  ```
  systemctl disable --now orange-deployer.timer
  systemctl stop orange
  docker exec -i orange-postgres-1 psql -U orange -d postgres -c 'DROP DATABASE IF EXISTS orange WITH (FORCE)' -c 'CREATE DATABASE orange OWNER orange'
  docker exec -i orange-postgres-1 pg_restore -U orange -d orange --exit-on-error < /var/lib/orange-deployer/dumps/<the dump>
  docker exec -i orange-postgres-1 psql -U orange -d orange -c "UPDATE deploys SET status = 'rolled_back', note = 'restored by hand' WHERE id = '<deploy id>'" -c "DELETE FROM settings WHERE key = 'deploy_hold'"
  rm /var/lib/orange-deployer/phase /var/lib/orange-deployer/restoring
  systemctl start orange
  ```
  and only if the timer was enabled before: `systemctl enable --now orange-deployer.timer`.
  The rollback had already put the previous jar back before it restored; check `/opt/orange/orange.jar`
  all the same. Without the `UPDATE` the next tick finds the row still `deploying` and ends it as
  `rollback_failed`, which holds orange until `orange_resume`.
- **A setup killed half-way** (no exit trap ran) leaves the supervisor's timer stopped: rerun
  `deploy/deploy.sh`, or `systemctl start orange-deployer.timer`.
- **A laptop deploy supersedes open self-deploys.** Every deploy between `approved` and `ready`, and a
  `deploying` row a dead tick left, becomes `superseded` ("a laptop deploy replaced it") and its hold
  goes; a `rollback_failed` hold stays until `orange_resume`. The next new head on GitHub is a deploy
  again.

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
| The jar running, and the one before | `/opt/orange/orange.jar`, `/opt/orange/orange.jar.prev` (a rolled-back one: `orange.jar.bad`) |
| The deployed head | `/opt/orange/DEPLOYED` (written by the supervisor and by a laptop deploy) |
| Jars orange built, for the supervisor to take | `/var/lib/orange/releases/<head>-<run>.jar` (orange's; the 5 newest and those of deploys under way) |
| Jars the supervisor deployed | `/opt/orange/releases/<head>.jar` (root's; the 5 newest) |
| The supervisor's state and the database dumps | `/var/lib/orange-deployer` (`phase`: the deploy under way and its step), `/var/lib/orange-deployer/dumps/<head>-<id>-<time>.dump` (root only; the 3 newest) |
| The deploys' log | `/var/log/orange/deploys.log` and `journalctl -u orange-deployer` |
| The deploy record | the `deploys` table; `orange_deploys` lists it |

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
