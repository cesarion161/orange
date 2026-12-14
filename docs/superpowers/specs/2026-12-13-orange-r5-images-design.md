# orange R5: the right image per project, and Docker for evidence

2026-12-13 · Status: draft for the user's approval, revised after a builder's check · Amends: `2026-11-12-orange-remote-first-design.md` (the "remote-first spec") §7.8, §8 R5 and §11. Reads with `2026-12-11-orange-steering-chats-design.md` (the critical list, §7.4) and `2026-12-12-orange-decides-its-inbox-design.md` (the "inbox spec": the evidence trial, D1, and explicit tracking from 2026-12-13).

## 1. Intent

Today every contained run starts from one image, `orange-worker:local`. On the VPS that image is `debian:bookworm-slim` plus Claude Code, git and ripgrep. It has no JDK, no Node and no Python. (The remote-first spec's §11 says it carries JDK 27, Node LTS and Python 3. The code and the deploy do not: `setup.sh` runs `build.sh` with no `--base`.) So on the VPS:
- an agent in a Java or Node repo cannot build or test what it writes;
- a detected `./gradlew test` or `npm test` fails its evidence trial with exit 127, and the project files `evidence_missing`;
- evidence that needs Docker cannot run at all. orange-ai's own suite is Testcontainers, so orange cannot gate its own work.

R5 fixes all three:
1. **Each tracked project gets an image with its toolchain.** orange works it out from the repo and builds it. The user prepares nothing (remote-first decision 11).
2. **Evidence may get a Docker daemon of its own** under sysbox, per project, without the host's socket (remote-first decision 9).
3. **orange-ai's `cd orange && ./gradlew test` passes as evidence on the VPS.** R7 (orange deploys itself, remote-first §7.9) rests on this.

### Success
- A Node repo and a Java repo, tracked with `/orange:track`, each get the right image. Their detected tests pass the evidence trial. Nobody touched the VPS.
- orange-ai's full suite runs as the evidence of an orange-ai task on the VPS and passes.
- An image that does not build files one item for its project. Retries absorb transient failures. orange resolves the item when a build passes.
- No container gets the host's Docker socket, a writable view of a directory orange runs git in, or a secret. No run can pause other projects, and the OOM killer never takes orange or Postgres.

## 2. Goals, non-goals, anti-goals

**Goals**
1. **Image detection** from what the repo says, with a `worker-image` convention to override it.
2. **orange builds images itself**: tagged by a hash of their inputs, built once, retried when the failure was transient, garbage-collected.
3. **`.orange/worker.Dockerfile`**: extra layers a repo carries, built and tested before merge, merged only through evidence and a diff review.
4. **`evidence-docker: true`**: that project's evidence runs under sysbox with its own Docker daemon.
5. **A memory budget**: every container has a limit, and the scheduler admits runs by the sum of their limits.
6. **The deploy** installs sysbox and a pull-through image mirror, and checks both.
7. **orange-ai is set up as a project**: its evidence, `evidence-docker`, its image and its guard paths.

**Non-goals**
- Docker for agent runs (implement, ci_fix). Unchanged from §7.8: an agent that needs Docker to test learns it through evidence, as `ci_fix` feedback.
- Docker Compose services from `devcontainer.json` (`dockerComposeFile`), devcontainer Features and lifecycle hooks.
- Non-Debian bases (Alpine, distroless). orange's layer uses `apt-get`.
- Rebuilding images on a timer for security updates of their bases.
- Images or sysbox in process mode. Process mode stays as it is.
- GPU, multi-arch and Kubernetes.

**Anti-goals.** These count as failure even if everything works:
- A repo's file chooses what runs with the host's Docker socket, as root on the host, or with a secret it would not otherwise reach.
- Evidence that a previous run could have forged. For example, an inner Docker cache that one head's tests wrote and a later head's tests trust.
- A repo can pause every project, by an exit code or by a broken image.
- Builds, nested daemons or toolchains fill the disk, or push the VPS into the OOM killer.
- The inbox gets an item per failed build attempt, or per base head.

## 3. Constraints

- **The isolation rule stands** (CLAUDE.md, "Isolation"). No container gets write access to a directory in which orange runs git. orange never runs git in a directory a container wrote. No container gets the host's Docker socket. The export container (`RunWorkspaces.bringHome`) keeps `--network none` and the default image.
- **A build executes the repo's code.** `.devcontainer/Dockerfile` and `.orange/worker.Dockerfile` have `RUN` lines. Even a base image named by the repo brings its own `/bin/sh` and `apt-get`, which run orange's `RUN` lines. So a build is treated like an agent run: in a container, never with the host's socket, on the run network (so `run-egress.sh` applies), with no secret.
- **Secrets never enter an image.** Build arguments are orange's own (uid, gid, the versions it pins). There is no `--secret` and no environment pass-through. The build context is a tar that orange writes from regular files only: links are skipped, never followed. Otherwise a committed link to `/etc/orange/orange.env` would put the environment file in every container.
- **Sysbox root writes as host root on a bind mount.** Sysbox maps a bind-mounted host uid to the same uid inside, with ID-mapped mounts. The docs say plainly that "root in the container acts as root on the host when writing to them" ([storage](https://github.com/nestybox/sysbox/blob/master/docs/user-guide/storage.md), [design](https://github.com/nestybox/sysbox/blob/master/docs/user-guide/design.md)). So a sysbox container gets **read-only mounts only**.
- **Sysbox CE shares one uid mapping across all system containers.** Only the Enterprise edition gives each container its own range ([security](https://github.com/nestybox/sysbox/blob/master/docs/user-guide/security.md)). orange therefore runs **one sysbox container at a time** (§6.7).
- **The VPS, read 2026-12-13:**
  - x86_64, Ubuntu 24.04.5, kernel 6.8.0, 4 vCPU;
  - 7.8 GiB RAM, **no swap**, about 6.5 GiB available at idle with orange, Postgres and ntfy running;
  - 96 GB disk, 90 GB free. Docker holds 1.6 GB of images and 0.76 GB of build cache;
  - Docker 29.9.3 with the **containerd image store** (snapshotter `overlayfs`), cgroup v2 with the systemd driver, and only `runc` runtimes;
  - `ORANGE_RUNNER_MEMORY` and `ORANGE_RUNNER_CPUS` are not set, so today's run containers have no limits.
- **Migrations** start at `V30`.
- **The repo is public.** No hosts, addresses or tailnet names.

## 4. What sysbox gives us (checked 2026-12-13)

- **Support.** Sysbox CE supports Ubuntu 24.04 on kernel 6.8 or later, with no shiftfs needed ([distro compat](https://github.com/nestybox/sysbox/blob/master/docs/distro-compat.md)). v0.7.1 (2026-07-31) fixed Ubuntu 24.04 with kernel 6.8+ under containerd 2.x. v0.7.2 (2026-11-23) is the latest and adds fixes for read-only bind mounts ([releases](https://github.com/nestybox/sysbox/releases)). Open issues report it in use on Ubuntu 24.04, kernel 6.8, with host Docker 29.8.2 and 29.9.3 ([#1060](https://github.com/nestybox/sysbox/issues/1060), [#1069](https://github.com/nestybox/sysbox/issues/1069)). No Docker version requirement is documented, and nothing says whether the host's containerd image store works with it (the spike, §5).
- **Install.** A `.deb` per version, with a published sha256. The installer adds `sysbox-runc` to `/etc/docker/daemon.json` and signals Docker. Per the docs, it restarts Docker when `bip` and `default-address-pools` are missing. Upgrading means uninstall and reinstall, with no sysbox containers left ([install](https://github.com/nestybox/sysbox/blob/master/docs/user-guide/install-package.md)).
- **Docker inside.** The inner daemon must use `/var/lib/docker` and no `userns-remap`. Pulled images go when the container is removed. A persisted store "must only be mounted on a single system container at any given time" ([dind](https://github.com/nestybox/sysbox/blob/master/docs/user-guide/dind.md)) and has been reported to break on re-creation ([#1021](https://github.com/nestybox/sysbox/issues/1021)).
  - About 1 in 200 inner container starts fail when several start at once ([#1069](https://github.com/nestybox/sysbox/issues/1069)).
  - With host Docker 28 or later, inner containers fall back to public DNS ([#1063](https://github.com/nestybox/sysbox/issues/1063)). That is harmless here: `run-egress.sh` leaves public DNS open.
  - `docker cp` into a sysbox container fails ([#1017](https://github.com/nestybox/sysbox/issues/1017)).
- **Privileges inside.** Root's init process has all capabilities, confined to the container's user namespace. `no-new-privileges` has no effect on it. Sysbox ignores AppArmor ([security](https://github.com/nestybox/sysbox/blob/master/docs/user-guide/security.md)).
- **Networks.** Sysbox containers join user-defined bridges like any container (#1063 and #1069 use them), so the run network and its egress rules apply. Containers that need no Docker keep `runc`.
- **Testcontainers.** I found no source on Testcontainers inside sysbox in particular. Testcontainers documents that inside a container it uses the default gateway's IP for mapped ports ([patterns](https://github.com/testcontainers/testcontainers-java/blob/main/docs/supported_docker_environment/continuous_integration/dind_patterns.md)). Under sysbox that gateway is the VPS, which is wrong, so `TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1`. `TESTCONTAINERS_RYUK_DISABLED=true` turns Ryuk off, and cleanup still happens at JVM exit ([configuration](https://github.com/testcontainers/testcontainers-java/blob/main/docs/features/configuration.md)).
- **Image pulls.** Docker Hub allows 100 pulls per 6 hours per IPv4 address without an account, and 200 with a free one ([limits](https://docs.docker.com/docker-hub/usage/pulls/)). A pull-through cache mirrors one upstream, and Docker's `registry-mirrors` applies only to Docker Hub ([mirror recipe](https://distribution.github.io/distribution/recipes/mirror/)).

## 5. First step: a spike on the VPS (builder's call)

Before any code, one read-mostly session on the VPS settles what the docs do not. It changes only what the deploy would change anyway: sysbox, `daemon.json`, a test container. Each unknown has a fallback and a price:

| Unknown | How it is checked | Fallback if it fails | What the fallback costs |
|---|---|---|---|
| sysbox v0.7.2 with the host's containerd image store | install; `docker run --runtime=sysbox-runc` the pinned dind image; inner `docker run hello-world` | switch the host to the classic store (`"features": {"containerd-snapshotter": false}`) | a Docker restart (about 1 min: Postgres and ntfy restart, running runs reaped as `coordinator_restart`, which does not count). The 1.6 GB of images become invisible: re-pull Postgres and ntfy, rebuild the default worker image (about 10 min). Volumes are kept |
| whether the installer restarts Docker | set `bip` and `default-address-pools` first, install, compare Docker's start time | `setup.sh` installs sysbox with orange stopped, then brings compose and orange back | about 2 minutes of downtime per install or upgrade; nothing else |
| an `http://` mirror without `insecure-registries` | inner `dockerd --registry-mirror=http://<run gateway>:<port>`, then pull | list the gateway address in the inner daemon's `insecure-registries` | nothing: it is orange's own config of a throwaway daemon |
| Testcontainers Postgres in sysbox, with the host override | a JDK, a one-class Testcontainers check, port reached on 127.0.0.1 | fix by settings (socket path, host override) | if it cannot work at all: R5 ships images without `evidence-docker`, and orange-ai's gate and R7 wait. The user is told before more is built |
| cgroup v2 nesting: inner containers count against the sysbox container's `--memory` | inner `stress`-like allocation past the limit kills inside, not on the host | evidence-docker gets a lower limit and Testcontainers' own limits | slower tests |
| orange-ai's suite on Linux: time and peak memory | run `cd orange && ./gradlew test` in the spike container | fix what is Linux-specific in orange's ITs (`host-gateway` in the inner daemon, `::1` in `ExtraListenAddressesIT`) as part of R5 | R5 grows by those fixes |

## 6. The design

### 6.1 Which runs use the project image

| Run | Image | Why |
|---|---|---|
| `implement`, `ci_fix` | the project's current image (never a branch's) | they build and test what they write |
| `verify` of a task or a session, `evidence_trial` | the project's, or the head's candidate (§6.5); the docker variant under sysbox when `evidence-docker` | evidence is the project's toolchain |
| `diff_review`, `plan` | default | no Bash; no toolchain needed |
| the export container (`bringHome`) | default | it runs git on what the agent left: a repo-chosen base could carry its own `git` |
| `judge`, `brief`, `decide`, `chat` | host, unchanged | no container |

"Default" is today's `orange.runner.container.image`. Project images exist only in container mode.

### 6.2 Detection

**Inputs**, read from a clone of `origin/<base>` that orange makes with its own git and no container sees (as `EvidenceTrials.detect` does). First match wins:
1. **The `worker-image` convention**, set by the user: an image reference, or `default`.
   - It is validated: no leading `-`, no spaces, not orange's tag prefix.
   - It is only ever a `FROM`, so orange's layer always goes on top.
   - The user may also set `evidence` explicitly. Neither needs detection.
   - Only the user sets it (final review I6): from a chat, any value but `default` is on the critical list (a tap, or the typed `set worker-image [of P] to <image>`; audited, with undo). It repoints the base of every run and every check of the project, as a fragment does. `default` takes no fragment: it is the way out of one that does not build.
2. **`devcontainer.json`**, in the spec's order: `.devcontainer/devcontainer.json`, `.devcontainer.json`, `.devcontainer/<one folder>/devcontainer.json` (the first in sorted order) ([spec](https://containers.dev/implementors/spec/), [reference](https://containers.dev/implementors/json_reference/)). It is JSONC.
   - `image` becomes the base.
   - `build.dockerfile` with `build.args` becomes the base stage. `${localEnv:…}` in the args is refused.
   - `build.context` (§6.3, "context") decides what is hashed and shipped.
   - `dockerComposeFile` is unsupported: detection goes on to step 3, and the record says why. Features and lifecycle hooks are ignored, and the record says so.
3. **Build files**, at the repo root, or one level down when the root has none:
   - Gradle or Maven: `eclipse-temurin:<N>-jdk`. N comes from `JavaLanguageVersion.of(N)`, else `.java-version`, else the Maven release, else 21;
   - `package.json`: `node:<major>-bookworm`, from `.nvmrc`/`.node-version`, else `engines.node`, else `lts`;
   - Python: `python:<3.x>-bookworm`, from `.python-version` or `requires-python`;
   - `go.mod`: `golang:<1.N>-bookworm`;
   - `Cargo.toml`: `rust:<channel>-bookworm`.
   
   **Several candidates** (orange-ai has `orange/gradlew` and `snake/Cargo.toml`): the directory the project's `evidence` command enters (`cd orange && …` picks `orange/`). Without one, the language of the first command `EvidenceDetector` finds. Failing that, the first in this order: Java, Node, Python, Go, Rust. The record names the others it left out. They come from `.orange/worker.Dockerfile`, or the user sets `worker-image`.
4. **A committed `.orange/worker.Dockerfile` and nothing above** (final review I5): a plain image on `debian:bookworm-slim` with the fragment, and candidates for changes of it, like any other source.
5. **Nothing found:** the default image. That is no failure and files no item.

**Settled as builder's calls:**
- A root `Dockerfile` is **not** an input. An app's Dockerfile builds a runtime image, often a JRE or distroless one.
- Detection is **not** stored as the `worker-image` convention (this changes §7.8). A stored guess would stop re-detection when `.nvmrc` moves to Node 24. The convention is the user's override; orange's guess lives in `worker_images` (§9). `orange_project` and the status show it in one line.

**Re-detected:**
- when a project becomes active (`ProjectActivated`);
- when `origin/<base>` moved and the input hash changed, checked by the sweep that rechecks trials (10 min);
- when the user sets or drops `worker-image` or `evidence-docker`;
- when orange's own layer changes. Every hash then changes, and each project is rebuilt the next time it needs an image.

### 6.3 The image

```
FROM <base>                          # or the devcontainer Dockerfile's stages
<.orange/worker.Dockerfile, if any>  # the repo's extra layers, as root
<orange's layer>                     # after the repo's: apt git ripgrep ca-certificates curl iptables(docker variant);
                                     # /opt/orange/bin: claude (pinned version, checked by --version), entry, and for the docker
                                     # variant Docker's static binaries; the agent user with orange's uid:gid
USER <uid>:<gid>
ENTRYPOINT []                        # reset; orange passes --entrypoint on every run anyway
```

- **orange's layer comes after the repo's** (a change from the first draft), so no fragment line can override what orange's layer sets. A fragment still runs first, as root, and shapes what that layer's commands and every later process run with (`/bin/sh`, `/etc/ld.so.preload`, `ENV`): the mandatory review of a fragment change (§6.5) is the guard, not the order. (Final review: `claude` is installed by its installer at the pinned version and checked by `--version`; there is no checksum of its own.)
- **The entrypoint is always orange's.** `DockerCommand` passes `--entrypoint /opt/orange/bin/entry` on every container it starts, project image or default. A base's or a fragment's `ENTRYPOINT` (eclipse-temurin's, node's, or a malicious one) never wraps a command.
- **`entry`** does three things:
  1. prints a per-container nonce (from orange, in the environment) to stderr before anything else. That is the out-of-band signal of §6.6;
  2. in the docker variant, when started as uid 0, starts `dockerd`, waits for its socket and drops to the agent (`setpriv --reuid --regid --init-groups`);
  3. `exec`s the command.
- **orange calls `claude` by absolute path** (`/opt/orange/bin/claude`), so a fragment's `ENV PATH` cannot put another `claude` first. A wrapped `claude` would only reach the run's own token, which the agent can already read (CLAUDE.md, "What the network does not hold"). The final `PATH` is `/opt/orange/bin` followed by the base's own.
- **The docker variant's daemon** is Docker's static binaries (`docker-<v>.tgz` from download.docker.com: `dockerd`, `containerd`, `runc`, `docker`, `docker-proxy`, `docker-init`), pinned by version and sha256 in orange's layer, in `/opt/orange/bin`. `iptables` comes from the base's apt (builder's call).
  - These are reproducible and independent of the base's distro packages (Debian's `docker.io` is older, and Docker's apt repo needs per-distro sources).
  - They are installed after the fragment, so a repo cannot swap them.
  - A base without a working `iptables` fails the docker smoke check below, which names the cause.
- **Context.** The tar holds regular files only, never links, at most 200 MB.
  - A devcontainer whose `build.context` is the devcontainer's folder ships and hashes that folder.
  - A context outside it (`..`, the repo root) does **not** ship the repo. orange parses the Dockerfile's `COPY`/`ADD` sources, expands their globs itself, and ships and hashes only those files and the Dockerfile.
  - A source it cannot resolve (an `ARG` in a path, `ADD <url>`, `COPY --from` of an outside image) fails the build deterministically, with "use `.orange/worker.Dockerfile` or set `worker-image`".
  - So a base move rebuilds only when files the image is made of changed, and the context stays small.
  - `.orange/worker.Dockerfile`'s context is `.orange/`.
- **The input hash** is a sha256 of:
  - orange's layer and its pins (Claude Code, Docker static version) and the uid:gid;
  - the base reference;
  - each shipped file's path and bytes;
  - the variant (`plain` or `docker`).
  
  The tag is `orange-project-<project short id>:<variant>-<hash 16>`.
- **Smoke checks after a build** (the build fails if one fails):
  - **plain**, run like an agent: `--network none`, the agent uid, `--cap-drop ALL`, orange's entrypoint. Checks:
    - `sh -c 'exit 7'` returns 7, and `sh -c true` returns 0;
    - `/opt/orange/bin/claude --version` equals the pin;
    - `git init` and `git commit` work in a temp directory;
    - `id -u` is orange's uid;
    - `$HOME` is writable.
  - **docker**, run under sysbox with `--user 0`, as evidence-docker runs it: `entry` brings `dockerd` up within 60 s; as the agent, `docker version` reaches the server and `sh -c 'exit 7'` returns 7.
  
  This catches a fragment that breaks `sh`, removes git, or leaves the daemon unable to start. It cannot catch a fragment that makes `java` or `node` lie. That is what the mandatory review is for (§6.5).

### 6.4 The build

- **A run kind of its own, `image_build`.** It gets the lease, the reaper, `run_events` for `orange_tail`, a 30-minute timeout and the shared sysbox slot (§6.7). Its priority is ahead of task work.
  - It **never carries `task_id`**, even for a candidate: `idx_runs_one_active_per_task` allows one active run per task, and the task's verify comes after it. Its `input` names the project, the task for a candidate, the head, the hash and the variant.
- **Where.** In a **sysbox builder container** (the user's decision U1):
  - `docker run --runtime=sysbox-runc --rm -i` on the run network, from `orange-builder:local`. That is the pinned `docker:<v>-dind` digest, which the deploy pulls (orange still never pulls by itself);
  - `--memory 3g --cpus 3` and no mounts;
  - orange writes the context tar to its stdin. Inside, a fresh `dockerd` builds the unpacked context (`docker build` of `/ctx/base`, then `/ctx/fragment`), then `docker save`s to stdout, with logs on stderr;
  - orange writes stdout to a file under the run's directory and reads the names in it (`manifest.json`, `index.json`, `repositories`; only POSIX ustar headers of regular files and directories, as `docker save` writes them, are read, and an archive with any other header is refused, since a PAX `size` record or a GNU header could make `docker load` see other entries): only an archive that names exactly the tag it built is given to the host's `docker load -i`, anything else fails the build for good (final review I4: an escape from a build into its builder could otherwise overwrite any image of the host, the default image among them). Then the smoke checks.
  
  `docker load` parsing a tar that repo code produced is the remaining surface. It is the daemon's own image parsing, as for any pulled image.
- **Root in sysbox for every build** (builder's call, accepted explicitly). A Dockerfile's `RUN` lines run as root in every builder there is. The alternatives are worse or unusable:
  - the host's BuildKit runs them as real root in a `runc` container on the default network;
  - rootless BuildKit needs seccomp and AppArmor unconfined.
  
  Sysbox root is root of a user namespace, on the run network, with no mounts. Two things keep it contained: one sysbox container at a time (so CE's shared uid mapping has no neighbour to reach), and no host mounts. This is the same boundary `evidence-docker` uses. The difference that keeps `evidence-docker` a user's tap (§7.1) is repetition: a build runs only when inputs change, while `evidence-docker` puts every verify of the project's own tests there, with a daemon that can start privileged inner containers.
- **Base pulls** go through the mirror for Docker Hub (§7.3). Other registries (`mcr.microsoft.com/devcontainers/…`, `ghcr.io`) are pulled directly: a run has the internet anyway.
- **No cache between builds.** A build costs one base pull from the mirror plus orange's layer (about a minute). Builds happen only when inputs change, and no build can poison the next one's cache.
- **Failures, transient or not** (builder's call):
  - The build log is classified. Registry 429 and 5xx, TLS or connect timeouts, "connection reset", DNS failure, apt's "Temporary failure resolving" or "503", and a lease lost or a restart are **transient**. A Dockerfile parse error, a `RUN` that exits non-zero without one of those markers, a context orange cannot resolve, and a failed smoke check are **deterministic**. An unknown failure counts as transient once, then as deterministic.
  - **Transient:** the record goes `retrying`, and the build is queued again after 2, 10 and 30 minutes. No item is filed until the fourth attempt fails. Nothing counts against a task.
  - **Deterministic:** the record goes `failed`. That hash is never built again.
- **While a project has no ready image** (its first build, a changed `worker-image`, or a failed first build): the scheduler does not claim that project's agent and verify runs. They stay `queued` (a `NOT EXISTS` on `worker_images` in the claim query), and `image_changed` releases them. Plans still run on the default image. A project with a ready image keeps using its newest ready one while the next builds.
- **A failed first image: the runs wait** (builder's call, following §7.8's "not a silent fallback"). On a toolchain-less image they would fail in ways that count against tasks. The user releases them with `worker-image: default`, or by fixing the inputs.
- **One item per project, `worker_image_failed`** (normal urgency, opened as a chat like the other items about orange's own work, steering-chats §6.2):
  - it says what was built from what, the last 40 lines of the log, what the project uses meanwhile ("still the image from <date>" or "nothing: its runs wait"), and what fixes it;
  - its dedupe key carries the input hash. New failing inputs rewrite the open item instead of filing another;
  - a passing build resolves it as orange ("built <tag>");
  - while it is open, the project's evidence trial files no `evidence_missing` as well.
- **A candidate that fails** never files this item. It is the task's gap (§6.5).

### 6.5 `.orange/worker.Dockerfile` and other input changes, before merge

An agent that needs a system package (orange-ai needs `python3` for `SessionReporterIT`) commits the fragment on its task branch. Until merged, it changes nothing but its own task's evidence:
- **Implement and ci_fix use the project's current image**, never a branch's.
- **The reactor, on `verifying`,** compares the head's input hash with the current image's. When they differ and there is no `ready` or `failed` candidate for that hash, it queues a detached `image_build` for the candidate (no `task_id`) instead of the verify. The task stays `verifying` with no active run. `image_changed` wakes the reactor:
  - `ready`: verify is queued, and its evidence runs on the candidate;
  - `failed` (deterministic): verify is queued, and **the verify run records the gap**. That is an `evidence` row of kind `image` ("the worker image does not build: <tail>"), so the task goes back for a `ci_fix` and the failure counts;
  - `retrying`: the task waits. Nothing counts.
- **After integration** the base's inputs equal the candidate's: same hash, same tag. The record becomes the project's current image without a rebuild.
- **A diff review is required for any change to the image inputs**: `.orange/**`, `.devcontainer/**`, `.devcontainer.json` and the files a devcontainer Dockerfile copies. This holds whatever the `review` convention says, `never` included (builder's call, flagged: it overrides the user's `never` for this one case). The reason: a merged fragment shapes the sandbox of every later run, and can make `java` or `node` report success, which no smoke check can see. The reviewer's prompt says so.
  - These paths also join the default `orange.routing.risk.paths`.

### 6.6 What an exit code means (fixes an existing hole)

Today `EvidenceRunner` reads exit 125 from a command's container as "docker could not start it". The result is `container_unavailable`, which **pauses the whole scheduler**, and any evidence command can `exit 125`. (`WorkerRunner` does the same for 125, 126 and 127 when a run has no result.) So one repo can pause every project.

From R5:
- **A command's exit code is its own once `entry` has printed the container's nonce.** Exit 125, 126 or 127 counts as docker's own failure only when the nonce never appeared. A repo cannot unprint it: `entry` prints it before the repo's code runs.
- **docker's own failure for a project image is that project's.** The reason is `image_unavailable`: not counted, not pausing. It holds the project's runs and asks for a rebuild. Only the **default** image missing, or `docker` itself not answering (`docker version` fails), is still `container_unavailable`, which pauses.

### 6.7 Memory, CPU and admission

7.8 GiB, no swap, about 6.5 GiB free at idle. Agent runs and plain verify now run real toolchains (Gradle or npm take 1.5 to 3 GB each), and `max-concurrent` is 6. Unlimited containers would let the kernel's OOM killer choose among orange, Postgres and the runs. So, as builder's calls:
- **Every container gets `--memory` (with `--memory-swap` equal to it) and `--cpus`:**

  | Container | Memory | CPUs |
  |---|---|---|
  | implement, ci_fix | 2.5 GiB | 2 |
  | verify, plain (per command) | 3 GiB | 2 |
  | evidence-docker | 4 GiB, inner containers included (cgroup nesting, checked in the spike) | 3 |
  | builder | 3 GiB | 3 |
  | diff_review, plan | 1 GiB | 1 |
  | export, smoke check | 256 MiB | 1 |

  The values are set per kind, `orange.runner.container.limits.<kind>`.
- **Admission by budget.** The scheduler claims a run only when the sum of the limits of the containers running now, plus the new one's, fits `orange.runner.memory-budget`.
  - `setup.sh` sets the budget to the memory available at deploy (with orange, Postgres and ntfy up) minus 1.5 GiB for host-side runs (judge, decide, chat, brief: `claude` processes of a few hundred MB) and orange's heap growth. That is **5 GiB** today.
  - Runs are taken in priority order. A heavy run at the head of the queue holds back runs below it, except runs of 1 GiB or less, so it is not starved.
- **One sysbox container at a time** (`slots.sysbox: 1`, shared by builds and evidence-docker runs; builds go first). This bounds memory, and it keeps sysbox CE's shared uid mapping from mattering.
- **Belts:** `orange.service` gets `OOMScoreAdjust=-800`, and Postgres in compose `oom_score_adj: -800`. Host-side `claude` runs are left as they are.
- **What it costs:** at most two heavy runs at once (2 × 2.5 GiB), or one evidence-docker run plus a review. `max-concurrent` 6 becomes a ceiling that memory rarely allows. That is the user's decision U2.

## 7. Docker for evidence

### 7.1 The `evidence-docker` convention

- `evidence-docker: true` on a project: its `verify` and `evidence_trial` commands run in the docker variant of its image, under sysbox.
- **Only the user sets it to `true`** (builder's call, flagged). It goes on the critical list (steering-chats §7.4, group 3: loosening a guard).
  - From a chat it takes a Confirm, or a typed `set evidence-docker [of P] to true` (`TypedCommands`). From the API token it acts at once.
  - orange never sets it. `CriticalActions.forOrange` stays a closed list.
  - Dropping it, or setting `false`, tightens and needs no tap.
  
  Asking once per project is cheap. It keeps the rule that orange never loosens a sandbox by itself (§6.4 explains why builds still run there).
- **Detection suggests it.** When a trial fails with a Docker-shaped error ("Could not find a valid Docker environment", `docker: not found`) and the build files name Testcontainers or docker-compose, the `evidence_missing` item says: "these tests need Docker; set `evidence-docker` to true to run them under sysbox".
- **Setting it re-runs the trial.** A trial is keyed by project, repo, head **and image** (tag). So setting `evidence-docker` or `worker-image` makes the current head eligible again, even after a failed trial there. A pass puts the commands in force and resolves `evidence_missing`, as D1 does today.

### 7.2 One sysbox container per run, commands by `docker exec`

Today a verify's commands share one writable clone, and state carries from one to the next (a `build` then a `test`). The docker variant keeps that within a run (builder's call):
1. **Start, once per run:**
   - `docker run -d --runtime=sysbox-runc --user 0 --entrypoint /opt/orange/bin/entry` on the run network, with the evidence-docker limits;
   - no `--cap-drop`, never `--privileged`, never the socket;
   - one mount, **read-only**: the run's clone;
   - labels `orange.run=<id>`, so the reaper finds it.
   
   `entry` starts `dockerd` (`--registry-mirror`, `--feature containerd-snapshotter=false`, as in #1069) and copies the clone to `/work` as the agent. orange waits for a ready marker, then checks `docker exec … docker version` within 90 s.
   - Not ready: `evidence_docker_unavailable`, not counted and not pausing, with a 10-minute hold on that project's evidence-docker runs. After 3 in a row it files one item for the project.
2. **Each command**: `docker exec -u <uid> -w /work` with `DOCKER_HOST`, `TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1`, `TESTCONTAINERS_RYUK_DISABLED=true`, `HOME` and the nonce. Nothing of orange's environment goes in.
   - Each command keeps its own `evidence` row, timeout and output tail, as today.
   - Its exit code is the command's once the nonce appears (§6.6). Without the nonce, or when the container is gone (`docker inspect`), the end is infra (`evidence_docker_unavailable`), and no evidence row is written.
3. **A command that times out** removes the container, because `docker exec` cannot kill what it started. The remaining commands get rows "not run: an earlier command timed out", and the verify ends with those gaps. A lost lease, a cancel or a shutdown also removes the container.
4. **The end** removes the container (`docker rm -f`). Its inner store goes with it.

**Sysbox missing on the host** (`docker info` lists no `sysbox-runc`, checked at start and every 5 minutes) **holds** the claims of evidence-docker runs, as the image wait does: no hot loop of re-queue and re-clone. It also files one critical item, `sysbox_unavailable`, for the deployment.

### 7.3 Image pulls: a mirror on the VPS

Each evidence run starts with an empty inner Docker. orange-ai's suite pulls at least 3 images, which is about 600 MB, and Docker Hub's 100 pulls per 6 hours would run out in a busy afternoon. Builder's call:
- **A pull-through registry** (`registry:2`, proxying Docker Hub) runs with **host networking, bound to the run gateway's address only.** It is a host process as far as runs can tell, like orange.
  - Runs reach it at the gateway, which `run-egress.sh` already exempts as part of the run subnet.
  - ufw admits the run bridge to its port, as it does for orange's.
  - No DNAT and no inter-bridge path is involved.
- **It only proxies.** It stores upstream content by digest, so no run can plant an image for another (§2's forged-evidence anti-goal). A persisted inner Docker per project would allow that, and it breaks on re-creation (#1021).
- **Its storage is capped.** `ttl: 168h`, a weekly `garbage-collect`, and `ImageRetention` wiping the cache when it passes `orange.images.mirror-max` (15 GB): stop, delete, start. It is only a cache. Agents can reach it too (plain HTTP to the gateway), and the cap is what bounds that.
- **An optional Docker Hub read-only token** in its config raises the limit to 200 per 6 hours. The token stays in that container.
- **Gradle, npm and Maven downloads are not cached for evidence.** Each orange-ai verify downloads its dependencies: minutes, not a failure. Per-project caches are later work (§13).

### 7.4 orange-ai

- **Evidence** (set by the user, because the detector does not look below the root): `[{"command": "cd orange && ./gradlew test", "timeout": "PT60M"}]`.
  - A verify run's deadline becomes the larger of the kind's timeout and the sum of its commands' timeouts plus 5 minutes, capped at 2 h (builder's call). Today's `verify: 30m` would cut it short.
- **Image:** `eclipse-temurin:27-jdk`, picked from `orange/` by the evidence command, with `snake/` noted as left out. `.orange/worker.Dockerfile` adds `python3`.
  - The docker variant brings `docker` for the container ITs.
  - Gradle finds the image's JDK 27, so foojay downloads nothing. Gradle fetches its own Node for `orange/web`, and embedded Postgres has linux binaries.
- **`evidence-docker: true`**, set by the user with a tap.
- **Guard paths.** A per-project `risk-paths` convention adds to the global list. For orange-ai it holds builder's call 14's guards: `orange/src/main/java/com/ai/orange/{harness,config,mcp,roles}/**`, `**/RunWorkspaces.java`, `**/db/migration/**`, `orange/worker/**`, `.orange/**`, `deploy/**`.
  - Setting it is free. Removing entries loosens a guard: critical, a tap.
  - R5 gives such diffs a review. "Ask first" for plans that touch them is R7's.
- **Inner starts that fail** (#1069): no retry in orange. Testcontainers' own start retries are the place for it, if the spike shows the race.

## 8. Disk

The budget (builder's call), with 90 GB free:

| What | Cap |
|---|---|
| project images, all variants and candidates (`orange.images.max-disk`) | 30 GB |
| the mirror (`orange.images.mirror-max`) | 15 GB |
| sysbox inner stores under `/var/lib/sysbox` | transient, one sysbox container at a time, about 8 GB peak |
| mirrors, worktrees, run directories | as today, about 10 GB |
| headroom | the rest, about 25 GB |

`ImageRetention`, daily:
- **The project's current image** is the ready image for its base head's inputs, plus the one before (rollback), per variant in use.
- **A candidate** (a record with `task_id`) is never "current". It stays while its task is open. On integration its record becomes current when its hash matches, else it goes. On cancel it goes, or after 7 days.
- Other `orange-project-*` images go after 7 days unused (`last_used_at`), and all of an archived project's go after 7 days.
- Over the budget, the least recently used non-current images go first.
- Dangling images, the host's build cache (orange no longer builds there) and stopped `orange.run` containers are pruned.
- `setup.sh` checks `docker system df` and `/var/lib/sysbox` against the budget.

## 9. Data model (`V30__worker_images.sql`)

- `runs_kind_check` gains `image_build`.
- **`worker_images`**: `id` (uuidv7), `project_id`, `task_id` (a candidate's), `inputs_hash`, `variant`, `tag`, `source`, `base_ref`, `base_digest`, `head_sha`, `notes`, `status` (`building`, `retrying`, `ready`, `failed`, `removed`), `attempts`, `next_attempt_at`, `failure_kind` (`transient`, `deterministic`), `log_tail`, `run_id`, `last_used_at`, timestamps (`touch_updated_at`).
  - Unique `(project_id, inputs_hash, variant)`. A candidate whose hash the base reaches later is the same row.
  - Partial index on `status IN ('building', 'retrying')`.
  - `pg_notify('image_changed', project_id)` on status change. The scheduler and the reactor listen to it.
- **`evidence_trials`** gains `image_tag`, and its unique key becomes `(project_id, repo_id, head_sha, image_tag)`.
- Conventions need no schema: `worker-image`, `evidence-docker` and `risk-paths` are space items. `CriticalActions.GUARDS` gains `risk-paths` only: *as built, `evidence-docker` is not in `GUARDS`; §7.1 governs (setting it true takes a tap, dropping it none).*
- Attention kinds `worker_image_failed`, `evidence_docker_unavailable` and `sysbox_unavailable` are text. No constraint changes.

## 10. Code

- **`images/`** (new):
  - `ImageDetector` (pure: files in, a base and notes out);
  - `ImageInputs` (the hash; the context: regular files, no links, the parsed `COPY`/`ADD` sources, the cap);
  - `WorkerDockerfile` (pure: §6.3);
  - `BuildFailures` (pure: transient or deterministic);
  - `ImageBuilder` (the `image_build` executor and the smoke checks);
  - `ProjectImages` (current image per project, held runs, candidates, `image_changed`);
  - `ImageAsk` (the one item);
  - `ImageRetention`.
- **`harness/container/`**:
  - `ContainerSpec` gains `image` (null means the default), `system` (sysbox), `limits` and the nonce;
  - `DockerCommand` always passes `--entrypoint`, `--memory`, `--memory-swap` and `--cpus`. `DockerCommand.runSystem` is separate and refuses `--privileged`, the socket and writable mounts;
  - `RunnerProperties` gains the limits, the budget, the builder image, the mirror and the Docker static pin;
  - `ContainerRuntime` checks `sysbox-runc` at start and every 5 minutes.
- **`RunScheduler`**: admission by memory budget, the sysbox slot, and holds for missing images and missing sysbox.
- **`WorkerRunner`, `EvidenceRunner`, `ClaudeCodeAdapter`**:
  - `Sandbox` gains `image`;
  - the nonce rule (§6.6);
  - `EvidenceRunner` gets the docker variant (§7.2);
  - the export keeps the default image.
- **`TaskReactor` and `ReactorDecision`**: candidate builds and the image gap (§6.5).
- **`ReviewPolicy`**: image inputs always reviewed.
- **`EvidenceTrials`**:
  - keys trials by image;
  - waits for the image;
  - its exit-127 hint becomes "add it in `.orange/worker.Dockerfile`, or set `worker-image`";
  - files nothing while an image item is open.
- **`worker/`**: `Dockerfile` becomes orange's layer (a fragment `WorkerDockerfile` reads from the classpath) plus `entry`. `build.sh` stays for the default image.

## 11. Deploy

`setup.sh` gains, in this order:
1. **sysbox**, as the spike settled it:
   - pinned version and sha256;
   - `bip` and `default-address-pools` in `daemon.json` first;
   - with orange stopped whenever Docker may restart, then compose and orange back up;
   - an upgrade removes `orange.run` containers first.
2. **The builder image**: `docker pull` of the pinned dind digest, tagged `orange-builder:local`.
3. **The mirror**: `registry:2` with host networking on the run gateway, its storage under `/var/lib/orange/mirror`, and a ufw rule for the run bridge to its port.
4. **The environment**: `ORANGE_RUNNER_MEMORY_BUDGET` (computed as in §6.7), and the per-kind limits as defaults. `orange.service` gets `OOMScoreAdjust`, and compose gets Postgres's `oom_score_adj`.
5. **Checks**, beside today's:
   - `docker info` lists `sysbox-runc`;
   - a sysbox container on the run network starts `dockerd`, pulls `hello-world` through the mirror and runs it;
   - the same container gets 403 from the operator API and reaches neither the tailnet, link-local nor Postgres;
   - it cannot write its read-only mount;
   - a run container's `--memory` shows in its cgroup;
   - the disk is within §8.

## 12. Testing

- **Pure:**
  - `ImageDetector`: each input, the order, devcontainer variants, refused args, two languages one level down with and without an evidence command;
  - `ImageInputs`: the same files give the same hash; links skipped; `COPY` sources parsed; an unresolvable source refused; the cap;
  - `WorkerDockerfile`: orange's layer after the fragment; `ENTRYPOINT` reset;
  - `BuildFailures` on captured logs;
  - `DockerCommand`: `--entrypoint` and limits always; `runSystem` never `--privileged`, never the socket, read-only mounts only;
  - admission: the budget, the sysbox slot, the starvation rule;
  - the nonce rule: 125 after the nonce is the command's, before it is docker's;
  - `CriticalActions` for `evidence-docker` and `risk-paths`;
  - retention: candidates never count as current.
- **ITs**, on Docker Desktop with no sysbox. `orange.images.builder: host` runs the same build on the host's daemon. It is for tests and development, and refused on Linux in container mode unless set explicitly. The test layer replaces orange's layer, a classpath resource, because the test image is Alpine with the fake. The ITs cover:
  - a first image: runs held, then run on it, and the trial on it;
  - a deterministic failure files one item, and a fix resolves it;
  - a transient failure retries and files nothing;
  - a candidate builds, and its evidence runs on it; a broken candidate is a gap recorded by verify; after integration, no rebuild;
  - an evidence command that exits 125 is a failed command, not a pause;
  - a held project's runs stay queued while another project's run;
  - setting `evidence-docker` makes the trial run again.
- **FakeClaude** is unchanged: images change where it runs, not what it does.
- **Live, tagged `live`:** `SysboxLiveIT`, skipped without `sysbox-runc`. On the VPS, as `orange`:
  - inner `dockerd` comes up through `entry`;
  - Testcontainers Postgres answers on 127.0.0.1;
  - two commands share state through `/work`;
  - a timed-out command removes the container;
  - nothing root-owned is left in the run directory;
  - the builder builds, and the image loads and passes both smoke checks.
- **The R5 exit** (remote-first §8, made concrete):
  1. Two throwaway repos, a Node one with `.nvmrc` and a Gradle one with a toolchain version, are tracked with `/orange:track`. Each gets its image, its detected tests pass the trial and go in force, and an implement task runs to integrated in each.
  2. orange-ai is tracked with its evidence, `evidence-docker: true`, `risk-paths` and a committed `.orange/worker.Dockerfile`. A small orange-ai task runs to integrated with `cd orange && ./gradlew test` passing as its evidence on the VPS.
  3. A broken fragment on a task branch is a gap, after a review, and never a merge.
  4. `setup.sh`'s checks pass. Over a week of use, no OOM kill outside a run's own cgroup (`journalctl -k`), and the disk stays within §8.

## 13. Later

- Per-project dependency caches for agent runs, and whether evidence may ever use one.
- An agent that fixes a failed image itself: a `decide` run that plans a task from a `worker_image_failed` item.
- Rebuilds for base security updates.
- Compose-based devcontainers.

## 14. Decisions only the user can make

- **U1. Where image builds run.**
  - (a) In a sysbox builder container on the run network, with no mounts, the result loaded into the host's Docker. **Recommended**: a build runs repo code, and this keeps it under the egress rules and in a user namespace. It costs one sysbox slot shared with evidence-docker, and builds that may wait up to an hour behind orange-ai's suite.
  - (b) `docker build` on the host's daemon. Simpler, with a build cache, and works without sysbox. But `RUN` lines then run as real root in the host daemon's build containers, on its default network, past `run-egress.sh`.
- **U2. Memory: what the VPS runs at once.**
  - (a) Accept the 5 GiB budget: about two heavy runs at once, or one evidence-docker run plus a review. **Recommended to start with**: it costs no money and nothing new to operate. It halves throughput when several projects are busy.
  - (b) Add an 8 GB swap file. More runs fit, but a run that swaps is slow, and swap blurs the OOM guarantee.
  - (c) A larger VPS (16 GB). About twice the throughput, at the provider's monthly price.

## 15. Builder's calls (flagged so the user can check them)

1. The spike comes first (§5), with the fallbacks and costs listed there.
2. Detection is not stored as the `worker-image` convention (§6.2; changes §7.8). A root `Dockerfile` is not an input. With several languages, the evidence command's directory decides.
3. orange's layer comes after the repo's. orange owns the entrypoint and calls `claude` by absolute path. The docker variant uses Docker's static binaries, pinned.
4. A devcontainer context outside its folder ships only the files its `COPY`/`ADD` name.
5. Only Debian and Ubuntu bases.
6. Builds run as root in sysbox, one sysbox container at a time (§6.4).
7. Build failures are classified: transient ones retry 3 times with backoff before an item; deterministic ones file one item per project.
8. A failed first image: the project's runs wait.
9. Image-input changes always get a diff review, even under `review: never`.
10. `evidence-docker: true` is the user's only, on the critical list. Setting it re-runs the trial.
11. Evidence-docker: one container per run, commands by `docker exec`, and a timeout ends the run's remaining commands.
12. Exit codes: the nonce rule. Project-image trouble is `image_unavailable` and project-scoped; only the default image or Docker itself pauses.
13. Memory limits per kind, admission by budget, `OOMScoreAdjust` for orange and Postgres.
14. A pull-through mirror on the run gateway with host networking, capped at 15 GB. No dependency caches for evidence. Ryuk off, the Testcontainers host override set.
15. Disk caps (§8). Candidates are never current.
16. A verify run's deadline grows with its commands' timeouts, up to 2 h.
17. A per-project `risk-paths` convention holds orange-ai's guards. Ask-first for them waits for R7.
18. `orange.images.builder: host` exists for tests and development only.

## 16. Not verified

The spike (§5) settles these:
- sysbox v0.7.2 with the host's containerd image store;
- whether its installer restarts Docker;
- an `http://` mirror without `insecure-registries`;
- Testcontainers inside sysbox;
- memory limits holding for nested containers;
- orange-ai's suite on Linux: time and peak memory.

Also unverified: whether a proxy-mode registry refuses pushes outright. The design does not rely on it, because the cache only stores upstream content by digest.
