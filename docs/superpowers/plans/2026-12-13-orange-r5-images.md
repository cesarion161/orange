# orange R5: the right image per project, and Docker for evidence: implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** every tracked project's runs start from an image with its toolchain, which orange detects and builds itself; a project's evidence may get a Docker daemon of its own under sysbox; orange-ai's `cd orange && ./gradlew test` passes as evidence on the VPS.

**Architecture:**
- A new `images/` package detects a base from the repo (pure), writes a context tar and a Dockerfile (pure), and builds it in an `image_build` run: a sysbox builder container on the run network, `docker save` piped into the host's `docker load`, then smoke checks. `worker_images` records each build, keyed by project, input hash and variant.
- Every container gets orange's entrypoint (`/opt/orange/bin/entry`, which prints a per-container nonce first), a memory and CPU limit per kind, and the project's image where §6.1 says so. The scheduler admits runs by the sum of those limits, one sysbox container at a time, and holds a project's runs while it has no ready image.
- Evidence under `evidence-docker: true` runs in one sysbox container per run, commands by `docker exec`. Image-input changes on a task branch build a candidate first, and always get a diff review.

**Tech Stack:** Java 27, Spring Boot 4, jOOQ + Flyway (Postgres 18), JUnit 5 + Testcontainers, the Docker CLI, sysbox CE, `registry:2`, FakeClaude and the worker-test image.

**Spec:** `docs/superpowers/specs/2026-12-13-orange-r5-images-design.md`. Read §3, §5, §6 and §7 before any task. The user's decisions are assumed answered as recommended: **U1 (a)** builds in a sysbox builder container, **U2 (a)** a 5 GiB budget. Tasks a different answer changes are marked:
- **[U1]** under (b), builds run `docker build` on the host's daemon: the `host` builder becomes the production path, builds take no sysbox slot, and the builder image is not pulled.
- **[U2]** under (b) or (c), only the budget value `setup.sh` computes changes (and (b) adds a swap file). The admission code stands either way.

## Global Constraints
- **Migration:** one, `V30__worker_images.sql`. Migrations are immutable once merged.
- **The isolation rule stands:** no container gets write access to a directory orange runs git in; orange never runs git in a directory a container wrote; no container gets the Docker socket; the export container (`RunWorkspaces.bringHome`) keeps `--network none` and the default image.
- **Secrets never enter an image:** build arguments are orange's own (uid, gid, pinned versions); no `--secret`, no environment pass-through. The context tar holds regular files only (links skipped, never followed), at most **200 MB**.
- **Tag:** `orange-project-<project short id>:<variant>-<hash 16>`; the short id is the last 8 hex of the project's id (orange's short-id rule); variants are `plain` and `docker`.
- **orange's layer comes after the repo's.** Everything orange owns is in `/opt/orange/bin`: `entry`, `claude` (pinned, called by absolute path `/opt/orange/bin/claude`), and in the docker variant Docker's static binaries. Final `PATH` is `/opt/orange/bin` then the base's own. `USER <uid>:<gid>`, `ENTRYPOINT []`. Every container orange starts gets `--entrypoint /opt/orange/bin/entry`, except the builder (its image is the pinned dind image).
- **Exit codes:** 125, 126 and 127 are docker's own only when the nonce never appeared. Project-image trouble is `image_unavailable` (not counted, not pausing). Only the default image missing or `docker version` failing is `container_unavailable` (pausing).
- **Limits** (`orange.runner.container.limits.<kind>`, with `--memory-swap` equal to `--memory`):

  | key | memory | cpus |
  |---|---|---|
  | `implement`, `ci_fix` | `2560m` | `2` |
  | `verify` (per command; also trials) | `3g` | `2` |
  | `evidence-docker` | `4g` | `3` |
  | `builder` | `3g` | `3` |
  | `diff_review`, `plan` | `1g` | `1` |
  | `export`, `smoke` | `256m` | `1` |
- **Admission:** `orange.runner.memory-budget` (blank = no memory gate; the VPS sets `5g`); a heavy run at the head holds back runs below it except runs of 1 GiB or less; `orange.runs.slots.sysbox: 1`, shared by builds and evidence-docker runs, builds first.
- **Builds:** run kind `image_build`, timeout **30m**, priority `40` (ahead of trials' 50 and task work), never `task_id`. Builder: `docker run --runtime=sysbox-runc --rm -i`, image `orange-builder:local`, run network, `3g`/`3`, no mounts. No cache between builds. Transient failures retry after **2, 10 and 30 minutes**; an item only after the **fourth** attempt fails. An unknown failure is transient once, then deterministic. A deterministic failure's hash is never built again.
- **Smoke checks:** plain (`--network none`, agent uid, `--cap-drop ALL`, orange's entrypoint): `sh -c 'exit 7'` returns 7, `sh -c true` returns 0, `/opt/orange/bin/claude --version` equals the pin, `git init` + `git commit` in a temp dir, `id -u` is orange's uid, `$HOME` writable. Docker (sysbox, `--user 0`): `entry` brings `dockerd` up within **60 s**; as the agent `docker version` reaches the server and `sh -c 'exit 7'` returns 7.
- **Evidence-docker:** one sysbox container per run, `--user 0`, no `--cap-drop`, never `--privileged`, never the socket, one **read-only** mount (the run's clone), label `orange.run=<id>`; `dockerd --registry-mirror=<mirror> --feature containerd-snapshotter=false`; ready within **90 s** or `evidence_docker_unavailable` (not counted, not pausing, a **10-minute** hold on that project's evidence-docker runs, one item after **3** in a row). Each command: `docker exec -u <uid> -w /work` with exactly `DOCKER_HOST`, `TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1`, `TESTCONTAINERS_RYUK_DISABLED=true`, `HOME` and `ORANGE_NONCE`.
- **Verify deadline:** `min(2h, max(kind timeout, sum of the commands' timeouts + 5m))`, for task verifies, session verifies and trials.
- **Items:** `worker_image_failed` (normal, one per project, opened as a chat, last **40** log lines), `evidence_docker_unavailable` (normal, one per project), `sysbox_unavailable` (critical, one per deployment). Attention kinds are text: no constraint changes.
- **Conventions** (space items, no schema): `worker-image` (an image reference or `default`; no leading `-`, no whitespace, not starting `orange-project-`), `evidence-docker` (only the user sets `true`; critical; typable), `risk-paths` (adds to the global list; removing entries or dropping it is critical).
- **Disk:** `orange.images.max-disk` **30 GB**, `orange.images.mirror-max` **15 GB**, mirror `ttl: 168h`, retention daily, unused images and cancelled candidates go after **7 days**.
- **Default risk paths gain** `.orange/**`, `.devcontainer/**`, `.devcontainer.json`.
- **Re-detection** reuses `orange.evidence.trial-recheck` (10m). `sysbox-runc` is checked at start and every **5 minutes**.
- **Process mode is unchanged:** no project images, no sysbox, no admission by memory.
- **The repo is public:** no hosts, addresses or tailnet names in any file, note or commit. Pins (sysbox `.deb` sha256, dind digest, Docker static version and sha256) are public values and go in as constants.
- **Tests never call a model** and never need sysbox: ITs set `orange.images.builder: host` and the test layer (`orange.images.layer: worker-test/orange-layer.Dockerfile`). FakeClaude is unchanged.
- **Per-task tests** run the named classes and touched packages only. The full suite (about 30 min) runs once, in Task 16.

## Review Focus
1. **A committed link in an image input** (`.devcontainer/x -> /etc/orange/orange.env`, or a link in `.orange/`) is skipped, never followed, never shipped, and does not change the hash. Task 6 tests it.
2. **A base whose `/bin/sh` is broken, so `entry` never runs:** exit 127 without the nonce is the project's `image_unavailable`, never a pause and never counted. A command that prints its own fake nonce line after exiting early cannot turn a 125 into docker's: only the first line from `entry` counts. Task 4 tests both.
3. **The base branch moves on every push while the image keeps failing:** one `worker_image_failed` item, rewritten in place, never one per head or per attempt; the project keeps its last ready image meanwhile. Task 8 tests it.
4. **A build or evidence-docker run that is cancelled, loses its lease or dies with orange:** no sysbox container is left, the sysbox slot and the memory are freed, and a `building` record whose run ended goes `retrying` instead of holding the project's runs forever. Tasks 7 and 8 test builds, Task 9 the freed slot, `SysboxLiveIT` (Task 15) the evidence-docker container.
5. **A devcontainer whose `build.context` is the repo root:** only the Dockerfile and the files its `COPY`/`ADD` name are shipped; an `ARG` in a source path, an `ADD <url>` or a `COPY --from` of an outside image fails deterministically with the fix named. Task 6 tests it.

## Where the spec was silent (planner's rulings, for the user to check)
1. **"A changed `worker-image`" holds runs** by retiring the project's earlier rows (`removed`) when the user sets or drops `worker-image`, or detection falls to the default. A project is held while it has non-retired rows and none `ready`. A base move only adds a row, so the last ready image stays in use.
2. **Holds are applied in Java** (`queuedInOrder` + `Admission.pick` + `claim` by id), not as a `NOT EXISTS` in the claim SQL: the variant a verify needs depends on a convention.
3. **`evidence-docker` is not added to the drop list `GUARDS`** (§9 says it is): dropping it tightens (§7.1). `risk-paths` is added. Setting `evidence-docker: true` is critical in `set`.
4. **Two contexts, two builds:** a devcontainer `build` is built against its own context first, then orange's Dockerfile (`FROM` that, the fragment, the layer) against `.orange/`. So no `COPY` line of the repo is rewritten.
5. **orange's layer has one source:** `orange/worker/orange-layer.Dockerfile` and `orange/worker/entry`, on the classpath for `WorkerDockerfile` and assembled by `build.sh` for the default image. `entry` goes in by a Dockerfile heredoc, so it needs no place in the repo's context.
6. **Defaults the spec leaves open:** Python without a version is `python:3-bookworm`; Rust without a numeric channel is `rust:1-bookworm`; the project short id in a tag is the last 8 hex (orange's short-id rule).
7. **`sysbox_unavailable` is filed only when a sysbox run is held for it**, so development hosts without sysbox stay quiet.
8. **Under the `host` builder the docker smoke check is skipped**, with a note on the record (no sysbox to run it).
9. **Session work** gets the image-input review rule too, in `SessionClosing`.

---

### Task 1: The VPS spike (needs the user's go-ahead)

**Files:**
- Create: `docs/superpowers/notes/2026-12-13-r5-spike.md`

This task changes the VPS (installs sysbox, edits `/etc/docker/daemon.json`, may restart Docker). **Ask the user before Step 2 and again before any fallback that restarts Docker or changes the image store.** Use only what the deploy would do anyway. Write no host, address or tailnet name into the note.

- [ ] **Step 1: Read only.** On the VPS as root: `docker version`, `docker info` (store, runtimes, cgroup), `free -m`, `df -h /`, `cat /etc/docker/daemon.json`, `systemctl show docker -p ActiveEnterTimestamp`. Record the values the spec's §3 lists and any that changed.
- [ ] **Step 2: Install sysbox v0.7.2** after asking. Set `bip` and `default-address-pools` in `daemon.json` first, keeping the run network's subnet outside the pools. Download the `.deb`, check its published sha256, install. Compare Docker's start time before and after.
- [ ] **Step 3: Check each unknown of spec §5** and record the result:
  1. `docker run --runtime=sysbox-runc --rm` the `docker:<host version>-dind` image (pin its digest), on the run network; inside, `docker run hello-world`. This is the containerd store question.
  2. Whether the installer restarted Docker (Step 2's timestamps).
  3. A throwaway `registry:2` proxy on the run gateway with host networking; inner `dockerd --registry-mirror=http://<gateway>:<port>`; does a pull go through it without `insecure-registries`?
  4. In a sysbox container with a JDK and the static Docker binaries: a one-class Testcontainers Postgres check with `TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1` and `TESTCONTAINERS_RYUK_DISABLED=true`.
  5. `--memory 1g` on the sysbox container; an inner container allocating 1.5 GiB is killed inside, and `journalctl -k` shows no host OOM outside it.
  6. orange-ai's `cd orange && ./gradlew test` in the spike container, on `eclipse-temurin:27-jdk` plus `python3`, with `--memory 4g --cpus 3`: wall time, peak memory (`memory.peak` of its cgroup), and every failing test with its cause.
  7. Measure the Docker 29 static tarball (`docker-<v>.tgz`) sha256 from download.docker.com, and the dind digest.
- [ ] **Step 4: Remove the spike's containers and the throwaway registry.** Leave sysbox installed (the deploy keeps it), unless the user says otherwise.
- [ ] **Step 5: Write the note**, short:
  - one row per unknown: result, the fallback taken or not, and **its trigger** ("classic store: taken when inner `docker run` fails under the containerd store"; "orange stopped during install: taken when the installer restarts Docker"; "`insecure-registries`: taken when the pull refuses plain HTTP"; "stop R5 at images without `evidence-docker`: taken when Testcontainers cannot reach Postgres"; "lower evidence-docker limit: taken when nested memory is not charged to the sysbox container"; "Linux IT fixes: one line per failing test");
  - the pins for later tasks: sysbox version and `.deb` sha256, the dind image digest, the Docker static version and sha256;
  - the suite's time and peak memory, and whether `PT60M` and `4g` hold.
- [ ] **Step 6: Tell the user the results before Task 2.** If Testcontainers cannot work in sysbox at all, stop here: Task 11, the docker half of Task 15 and Task 17's exit 2 wait (spec §5).
- [ ] **Step 7: Commit** `docs/superpowers/notes/2026-12-13-r5-spike.md` with the message `docs: R5 sysbox spike findings`.

### Task 2: Schema, run kind and the image records

**Files:**
- Create: `orange/src/main/resources/db/migration/V30__worker_images.sql`, `orange/src/main/java/com/ai/orange/images/WorkerImage.java`, `orange/src/main/java/com/ai/orange/images/WorkerImageRepository.java`
- Modify: `orange/src/main/java/com/ai/orange/run/RunKind.java`, `orange/src/main/java/com/ai/orange/run/RunsProperties.java` (default slot 1 and timeout 30m for `IMAGE_BUILD`), `orange/src/main/java/com/ai/orange/evidence/EvidenceTrial.java`, `EvidenceTrialRepository.java`
- Test: `orange/src/test/java/com/ai/orange/images/WorkerImageRepositoryIT.java`, extend `orange/src/test/java/com/ai/orange/evidence/EvidenceTrialRepositoryIT.java`

**Interfaces:**
- Produces:
  - `RunKind.IMAGE_BUILD("image_build")`;
  - `WorkerImage(UUID id, UUID projectId, UUID taskId, String inputsHash, Variant variant, String tag, String source, String baseRef, String baseDigest, String headSha, List<String> notes, String status, int attempts, OffsetDateTime nextAttemptAt, String failureKind, String logTail, UUID runId, OffsetDateTime lastUsedAt, OffsetDateTime createdAt, OffsetDateTime updatedAt)`, with `enum Variant { PLAIN("plain"), DOCKER("docker") }` and status constants `BUILDING`, `RETRYING`, `READY`, `FAILED`, `REMOVED`, failure kinds `TRANSIENT`, `DETERMINISTIC`;
  - `WorkerImageRepository`:
    - `ensure(UUID projectId, UUID taskIdOrNull, String hash, Variant v, String tag, String source, String baseRef, String headSha, List<String> notes) -> WorkerImage`: inserts as `building`; an existing row is returned as it is, except that a `removed` row goes back to `building` with `attempts` 0, and a candidate row seen again with `taskIdOrNull == null` loses its `task_id` (it became the base's);
    - `current(UUID projectId, Variant v) -> Optional<WorkerImage>`: the newest `ready` row with `task_id IS NULL`;
    - `held(UUID projectId, Variant v) -> boolean`: a non-candidate row that is not `removed` exists, and none is `ready`;
    - `candidate(UUID taskId, String hash, Variant v) -> Optional<WorkerImage>`;
    - `startBuild(UUID id, UUID runId) -> boolean` (only from `building` or `retrying`; `attempts + 1`);
    - `ready(UUID id, String baseDigest)`, `retrying(UUID id, OffsetDateTime next, String logTail)`, `failed(UUID id, String kind, String logTail)`;
    - `retire(UUID projectId) -> int`: every non-candidate row not yet `removed` becomes `removed`;
    - `removeCandidates(UUID taskId) -> int`;
    - `dueRetries(OffsetDateTime now) -> List<WorkerImage>`, `buildingWithEndedRun() -> List<WorkerImage>`;
    - `touch(UUID id)` (sets `last_used_at`), `findAll() -> List<WorkerImage>`, `findById`, `findByRun(UUID runId)`.
  - `EvidenceTrial` gains `String imageTag` (last component; null = the default image). `EvidenceTrialRepository.insert(…, String imageTag)` and `findByHead(projectId, repoId, headSha, imageTag)`.

- [ ] **Step 1: Write `V30__worker_images.sql`.**
  - widen `runs_kind_check` with `'image_build'`, copying the list from `V29__inbox_decides.sql`;
  - `CREATE TABLE worker_images` with the §9 columns: `id uuid PRIMARY KEY DEFAULT uuidv7()`, `project_id` (FK, `ON DELETE CASCADE`), `task_id` (FK to tasks, `ON DELETE SET NULL`), `inputs_hash text NOT NULL`, `variant text NOT NULL CHECK (variant IN ('plain','docker'))`, `tag text NOT NULL`, `source text NOT NULL`, `base_ref text NOT NULL`, `base_digest text`, `head_sha text`, `notes jsonb NOT NULL DEFAULT '[]'`, `status text NOT NULL CHECK (status IN ('building','retrying','ready','failed','removed'))`, `attempts int NOT NULL DEFAULT 0`, `next_attempt_at timestamptz`, `failure_kind text CHECK (failure_kind IN ('transient','deterministic'))`, `log_tail text`, `run_id uuid`, `last_used_at timestamptz`, `created_at`, `updated_at` with `touch_updated_at()`;
  - `UNIQUE (project_id, inputs_hash, variant)`; partial index on `(next_attempt_at)` `WHERE status IN ('building','retrying')`;
  - a trigger `pg_notify('image_changed', project_id::text)` on insert and on a status change;
  - `ALTER TABLE evidence_trials ADD COLUMN image_tag text`, drop V29's unique constraint and add `UNIQUE NULLS NOT DISTINCT (project_id, repo_id, head_sha, image_tag)`.
- [ ] **Step 2:** `cd orange && ./gradlew generateJooq`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Write the failing tests** (`WorkerImageRepositoryIT`):
  - `ensureIsOneRowPerProjectHashAndVariant`: two `ensure` calls with the same key return the same id; another variant is another row.
  - `aCandidateSeenOnTheBaseBecomesCurrent`: `ensure(p, task, h, PLAIN, …)`, `ready`, then `ensure(p, null, h, PLAIN, …)`: same id, `taskId()` null, `current(p, PLAIN)` is it.
  - `heldUntilOneIsReady`: a `building` row gives `held = true`; `ready` gives `false`; a project with no rows is not held.
  - `retireReleasesTheHold`: `retire(p)` then `held(p, PLAIN)` is false, `current` is empty.
  - `removedRowComesBackAsBuilding`: after `retire`, `ensure` of the same key gives `building`, `attempts` 0.
  - `startBuildCountsAttempts`.
  - `statusChangeNotifies`: listen on `image_changed` and receive the project id.
  - `EvidenceTrialRepositoryIT.aHeadIsTriedOncePerImage`: the same head with tags `a` and `b` is two trials; the same head and tag twice is one; two `null` tags are one.
- [ ] **Step 4:** Implement the enum constant, defaults, records and repository methods. Callers of the old `EvidenceTrialRepository.insert`/`findByHead` pass `null` for now.
- [ ] **Step 5:** `./gradlew test --tests '*WorkerImageRepositoryIT' --tests '*EvidenceTrialRepositoryIT' --tests '*RunRepositoryIT' --tests '*EvidenceTrialIT'`. Expected: PASS.
- [ ] **Step 6: Commit** with the message `feat(images): V30 — image_build runs, worker_images, trials keyed by image`.

### Task 3: orange's entrypoint, per-kind limits and the system container command

**Files:**
- Create: `orange/worker/orange-layer.Dockerfile`, `orange/worker/entry`, `orange/src/test/resources/worker-test/orange-layer.Dockerfile`
- Modify: `orange/worker/Dockerfile` (deleted: `build.sh` assembles `FROM <base>` + the layer), `orange/worker/build.sh`, `orange/build.gradle.kts` (`processResources` copies `worker/orange-layer.Dockerfile` and `worker/entry` to the classpath under `worker/`), `orange/src/main/java/com/ai/orange/harness/container/ContainerSpec.java`, `DockerCommand.java`, `RunnerProperties.java`, `ContainerRuntime.java`, `orange/src/main/java/com/ai/orange/harness/Sandbox.java`, `orange/src/main/java/com/ai/orange/harness/claude/ClaudeCodeAdapter.java`, `orange/src/main/java/com/ai/orange/run/EvidenceRunner.java` (`startInContainer`), `orange/src/main/java/com/ai/orange/run/RunWorkspaces.java` (the export), `orange/src/main/resources/application.yaml`, `orange/src/test/resources/worker-test/Dockerfile` (adds `/opt/orange/bin/entry`), `ContainerTestSupport.java` (copies `entry` into the build context), `deploy/vps/setup.sh` (its image hash reads the new files)
- Test: `orange/src/test/java/com/ai/orange/harness/container/DockerCommandTest.java`, `RunnerPropertiesTest.java`, `ContainerRuntimeIT.java`, `ContainerAdapterIT.java`

**Interfaces:**
- Produces:
  - `ContainerSpec` gains `String image` (null = the default), `Limits limits` (required), `String nonce` (null = none; set as `--env ORANGE_NONCE=<nonce>`), `boolean system`. The old constructor goes; every caller passes the new fields.
  - `record ContainerSpec.Limits(String memory, String cpus)`.
  - `RunnerProperties.Container.limits(String key) -> ContainerSpec.Limits` for the keys in Global Constraints; `memory` and `cpus` (the single global limit) go. New fields: `Map<String, Limit> limits`, `String builderImage` (default `orange-builder:local`), `String mirror` (blank = none), `String dockerStaticVersion`, `String dockerStaticSha256` (from Task 1's note).
  - `RunnerProperties` gains `DataSize memoryBudget` (`orange.runner.memory-budget`, blank = none).
  - `DockerCommand.ENTRY = "/opt/orange/bin/entry"`, `DockerCommand.CLAUDE = "/opt/orange/bin/claude"`.
  - `DockerCommand.run(ContainerSpec, Container, String user)` always adds `--entrypoint /opt/orange/bin/entry`, `--memory M --memory-swap M --cpus C` from `spec.limits()`, and the spec's image or the default. It refuses a `system` spec.
  - `DockerCommand.runSystem(ContainerSpec c, Container p, String entrypoint, boolean detached) -> List<String>`: `run --rm` (`-i` or `-d`), `--runtime=sysbox-runc`, `--pull never`, name, labels, `--user 0`, the run network and `--add-host`, limits, `--pids-limit`, read-only mounts only, `--entrypoint <entrypoint>`, image, command. It refuses a writable mount, a mount whose path contains `docker.sock`, and a non-`system` spec. No `--cap-drop`, `--security-opt` or `--privileged`.
  - `Sandbox` gains `String image` (null = default) and `String limitsKey`.
  - `entry` (POSIX sh): prints `orange-entry <ORANGE_NONCE>` to stderr as its first act, then `exec "$@"`. (Task 11 adds the docker branch.)
  - the default `claude-command` becomes `[/opt/orange/bin/claude]`.

- [ ] **Step 1: Write the failing tests.**
  - `DockerCommandTest.entrypointAndLimitsAlways`: the argv contains `--entrypoint /opt/orange/bin/entry`, `--memory 2560m`, `--memory-swap 2560m`, `--cpus 2`, in that order before the image.
  - `projectImageReplacesTheDefault`, `nullImageIsTheDefault`.
  - `nonceIsAnEnvValue`: `--env ORANGE_NONCE=abc`.
  - `runRefusesASystemSpec`, `runSystemRefusesAWritableMount`, `runSystemRefusesTheSocket` (a mount at `/var/run/docker.sock`), `runSystemNeverPrivileged`: no argument equals `--privileged`, `--cap-add` or names `docker.sock`; it contains `--runtime=sysbox-runc` and `--user 0`.
  - `RunnerPropertiesTest.limitsDefaultPerKind`: every key of the table resolves to its values; an unknown key throws.
  - `ContainerRuntimeIT.entryPrintsTheNonceFirst`: a container with nonce `n1` running `sh -c 'echo out'` prints `orange-entry n1` as its first stderr line, and exits 0.
  - `entrypointOfTheImageNeverWraps`: build a throwaway image `FROM orange-worker-test:local` with `ENTRYPOINT ["false"]`; `sh -c 'exit 3'` in it returns 3.
- [ ] **Step 2:** `./gradlew test --tests '*DockerCommandTest' --tests '*RunnerPropertiesTest'`. Expected: FAIL to compile.
- [ ] **Step 3: Implement.**
  - `orange-layer.Dockerfile`, after `USER root`: `apt-get install ca-certificates curl git ripgrep`; Claude Code at `ARG CLAUDE_CODE_VERSION` installed to `/opt/orange/bin/claude`, the build checks `--version`; the agent user from `ARG AGENT_UID`/`AGENT_GID` with `--non-unique` and home `/home/agent`; a line `# @ENTRY@` that the assembler replaces with `COPY --chmod=0755 <<'ORANGE_ENTRY_EOF' /opt/orange/bin/entry` + the script + `ORANGE_ENTRY_EOF`; `ENV PATH=/opt/orange/bin:$PATH HOME=/home/agent LANG=C.UTF-8 DISABLE_AUTOUPDATER=1`; `USER ${AGENT_UID}:${AGENT_GID}`; `ENTRYPOINT []`; `WORKDIR /home/agent`.
  - `build.sh` writes `FROM $base`, then the layer with `# @ENTRY@` replaced, into a temp file and builds with `-f`; its options are unchanged.
  - The test layer is Alpine-shaped: `adduser`, the entry heredoc, a `/opt/orange/bin/claude` shim that prints the pinned version for `--version` and otherwise runs FakeClaude.
  - Every container start in the code passes limits: agent runs by kind, review and plan `1g`, a verify command `verify`, the export `export`.
- [ ] **Step 4:** Run the Step 1 tests plus `--tests '*ContainerAdapterIT' --tests '*ContainerRunIT' --tests '*ContainerRuntimeIT'`. Expected: PASS (the worker-test image is rebuilt with `entry`).
- [ ] **Step 5: Commit** with the message `feat(containers): orange's entrypoint on every container, limits per kind, sysbox command line`.

### Task 4: An exit code is the command's once the nonce appeared

**Files:**
- Create: `orange/src/main/java/com/ai/orange/harness/container/Nonce.java`
- Modify: `DockerCommand.java` (`dockerFailed`), `ContainerRuntime.java` (`answers()`), `orange/src/main/java/com/ai/orange/harness/ProcessRunHandle.java` (stderr watch), `orange/src/main/java/com/ai/orange/run/WorkerRunner.java` (`failureReason`), `EvidenceRunner.java` (`runCommand`, `NoContainer`), `RunWorkspaces.java` (export), `FailureReasons.java`
- Test: `orange/src/test/java/com/ai/orange/harness/container/NonceTest.java`, `orange/src/test/java/com/ai/orange/run/ContainerFailureTest.java`, `ContainerRunIT.java`

**Interfaces:**
- Produces:
  - `Nonce.fresh() -> String` (16 random hex), `Nonce.line(String nonce) -> String` (`"orange-entry " + nonce`);
  - `Nonce.Watch`: `accept(String line)` sets `seen()` only when **the first line it is given** equals `line(nonce)`; `strip(String output) -> String` removes that first line;
  - `DockerCommand.dockerFailed(int exitCode, boolean nonceSeen) -> boolean`: `exitCode ∈ {125,126,127} && !nonceSeen` (the one-argument form goes);
  - `ContainerRuntime.answers() -> boolean`: `docker version` succeeds within 15 s;
  - `WorkerRunner.failureReason(RunExit exit, String lastAssistant, boolean contained, boolean nonceSeen, boolean projectImage) -> String`: docker's own failure is `image_unavailable` for a project image when docker still answers, otherwise `container_unavailable`;
  - `FailureReasons.NOT_COUNTED` gains `image_unavailable`.

- [ ] **Step 1: Write the failing tests.**
  - `NonceTest.firstLineOnly`: `seen()` is false when the nonce line comes second, true when first.
  - `ContainerFailureTest.exit125AfterTheNonceIsTheCommands`: `failureReason(new RunExit(125, null, null), null, true, true, false)` equals `"exit_125"`.
  - `exit127WithoutNonceOnTheDefaultImagePauses`: gives `"container_unavailable"`.
  - `exit127WithoutNonceOnAProjectImageIsTheProjects`: gives `"image_unavailable"`; `FailureReasons.pauseFor("image_unavailable", …)` is empty and `isModelFailure` false.
  - `ContainerRunIT.anEvidenceCommandThatExits125IsAFailedCommand`: a task whose evidence command is `exit 125` ends its verify with one evidence row, exit 125, `passed=false`; the scheduler is not paused; the task goes back for a `ci_fix`.
  - `ContainerRunIT.aBrokenShellIsNotAPause`: an image whose `/bin/sh` is removed (built in the test from the worker-test image) as the verify's image gives reason `image_unavailable`, no evidence row and no pause. (Uses the verify image override that Task 8 wires; until then, drive `EvidenceRunner` with a package-private image argument.)
  - `nonceLineIsNotInTheEvidenceOutput`: the stored `output_tail` does not contain `orange-entry`.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3: Implement.** Every `ContainerSpec` orange builds gets a fresh nonce. The watch sees the first stderr line of an agent run (`ProcessRunHandle`) and the first output line of an evidence command (merged output). The nonce line is dropped before redaction, `run_events` and the evidence tail.
- [ ] **Step 4:** Run `--tests '*NonceTest' --tests '*ContainerFailureTest' --tests '*ContainerRunIT' --tests '*SchedulerPauseIT' --tests '*EvidenceRunnerIT'`. Expected: PASS.
- [ ] **Step 5: Commit** with the message `fix(containers): an exit code is the command's once entry printed the nonce; a project image's trouble never pauses`.

### Task 5: `ImageDetector`

**Files:**
- Create: `orange/src/main/java/com/ai/orange/images/ImageDetector.java`, `orange/src/main/java/com/ai/orange/images/Detection.java`
- Test: `orange/src/test/java/com/ai/orange/images/ImageDetectorTest.java` (temp directories as repos)

**Interfaces:**
- Produces:
  - `Detection(Source source, String baseRef, Path devcontainerDir, Path dockerfile, Map<String,String> buildArgs, Path context, List<String> notes, Optional<String> refusal)`, `enum Source { CONVENTION, DEVCONTAINER, BUILD_FILES, DEFAULT }`; `baseRef` is null for `DEFAULT` and for a devcontainer `build`; `dockerfile`/`context` are null unless a devcontainer `build`;
  - `ImageDetector.detect(Path root, String convention /* null = unset */, List<String> evidenceCommands) -> Detection`;
  - `ImageDetector.validConvention(String value) -> Optional<String>`: the reason it is refused, empty when valid.

  First match wins: the convention (`default` gives `DEFAULT`); a devcontainer in the spec's order (`.devcontainer/devcontainer.json`, `.devcontainer.json`, then the first `.devcontainer/<dir>/devcontainer.json` in sorted order), read as JSONC (comments, trailing commas); build files at the root, else one level down; else `DEFAULT`.

- [ ] **Step 1: Write the failing tests**, one per rule, asserting `source`, `baseRef` and notes:
  - `conventionWins` (`node:20-bookworm` with a `package.json` present); `conventionDefault`; `conventionRefused`: `-x`, `a b`, `orange-project-1234:plain-x` each give a reason.
  - `devcontainerImage`; `devcontainerOrder` (both `.devcontainer/devcontainer.json` and `.devcontainer.json`: the first); `devcontainerSubfolderFirstSorted` (`b/` and `a/`: `a/`); `devcontainerJsonc` (comments and a trailing comma parse).
  - `devcontainerBuild`: `build.dockerfile` `Dockerfile`, `build.args {V: "1"}`, `build.context ".."` gives `dockerfile` and `context` paths and the args.
  - `localEnvArgRefused`: `${localEnv:HOME}` in an arg gives source `DEVCONTAINER` and `refusal` `"build.args uses ${localEnv:…}: use .orange/worker.Dockerfile or set worker-image"` (a deterministic build failure later, never the host's environment).
  - `composeSkippedWithNote`: `dockerComposeFile` goes on to build files; a note says why. `featuresIgnoredWithNote`.
  - `gradleToolchain`: `JavaLanguageVersion.of(27)` gives `eclipse-temurin:27-jdk`; `javaVersionFile` (`.java-version` `17`); `mavenRelease` (`<maven.compiler.release>21`); `javaDefault21`.
  - `nodeNvmrc` (`v22.3.0` gives `node:22-bookworm`); `nodeVersionFile`; `nodeEngines` (`>=20.1` gives `node:20-bookworm`); `nodeDefaultLts` (`node:lts-bookworm`).
  - `pythonVersionFile` (`3.12.4` gives `python:3.12-bookworm`); `pythonRequires` (`>=3.11`); `pythonDefault` (`python:3-bookworm`).
  - `goMod` (`go 1.22.3` gives `golang:1.22-bookworm`); `rustToolchain` (`1.83` gives `rust:1.83-bookworm`; `stable` or none gives `rust:1-bookworm`).
  - `oneLevelDownWhenRootHasNone`; `rootWinsOverOneLevelDown`.
  - `evidenceDirectoryPicks`: `orange/gradlew` and `snake/Cargo.toml` with evidence `cd orange && ./gradlew test` give `eclipse-temurin:<N>-jdk` and a note naming `snake/ (rust)` as left out.
  - `withoutEvidenceTheFirstDetectedCommandPicks`: `EvidenceDetector`'s first command decides the language; `fallbackOrder` (no command: Java before Node before Python before Go before Rust).
  - `rootDockerfileIsNotAnInput`: only a `Dockerfile` gives `DEFAULT`.
  - `nothingIsDefault`.
- [ ] **Step 2:** `./gradlew test --tests '*ImageDetectorTest'`. Expected: FAIL to compile.
- [ ] **Step 3:** Implement. JSONC via Jackson with `ALLOW_COMMENTS`, `ALLOW_TRAILING_COMMA`, `ALLOW_SINGLE_QUOTES` off. Files are read only when regular (`NOFOLLOW_LINKS`); a link counts as absent. The evidence directory is `^cd\s+(\S+)\s*&&` of the first evidence command.
- [ ] **Step 4:** Run it. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(images): detect a project's base image from what its repo says`.

### Task 6: `ImageInputs`, the context tar and `WorkerDockerfile`

**Files:**
- Create: `orange/src/main/java/com/ai/orange/images/ImageInputs.java`, `orange/src/main/java/com/ai/orange/images/Tar.java`, `orange/src/main/java/com/ai/orange/images/WorkerDockerfile.java`, `orange/src/main/java/com/ai/orange/images/ImagesProperties.java` (`orange.images`)
- Test: `ImageInputsTest.java`, `WorkerDockerfileTest.java`, `TarTest.java` (all in `orange/src/test/java/com/ai/orange/images/`)

**Interfaces:**
- Consumes: `Detection` (Task 5).
- Produces:
  - `ImagesProperties(String builder /* sysbox|host, default sysbox */, String layer /* classpath, default worker/orange-layer.Dockerfile */, String claudeVersion /* default 2.1.322 */, DataSize maxDisk /* 30GB */, DataSize mirrorMax /* 15GB */, Path mirrorDir, String mirrorContainer, Duration unusedAfter /* 7d */)`;
  - `ImageInputs.of(Path root, Detection d, Variant v, Layer layer) -> Inputs`; `Inputs(String hash, String baseRef, List<String> shippedPaths /* repo-relative */, Optional<String> refusal)`; `Inputs.tag(UUID projectId, Variant v) -> String`; `Inputs.writeContext(OutputStream out)`;
  - `Layer(String text /* with @ENTRY@ resolved */, String claudeVersion, String dockerStaticVersion, String dockerStaticSha256, String uidGid)`;
  - `WorkerDockerfile.render(Detection d, String fragmentOrNull, Variant v, Layer layer, String fromRef) -> String` and `WorkerDockerfile.refusal(String fragment) -> Optional<String>`;
  - `Tar.write(OutputStream out, SortedMap<String, Entry> files)`: POSIX ustar with PAX names over 100 bytes, mtime 0, uid/gid 0, mode `0644` or `0755` (the executable bit kept).

  The context tar's layout: `Dockerfile.base` and `base/` (a devcontainer `build`: its Dockerfile and its shipped files at context-relative paths), `fragment/` (the files under `.orange/` other than `worker.Dockerfile`), `Dockerfile` (orange's: `FROM <base ref, or the base stage's tag>`, the fragment's lines, orange's layer). The builder builds `Dockerfile.base` against `base/` when present, then `Dockerfile` against `fragment/`: two builds, so neither Dockerfile's `COPY` is rewritten.

- [ ] **Step 1: Write the failing tests.**
  - `ImageInputsTest.sameFilesSameHash`; `aByteChangesTheHash`; `variantChangesTheHash`; `layerChangesTheHash` (the Claude pin, and the uid:gid).
  - `linksAreSkipped`: `.devcontainer/env -> /etc/passwd` and `.orange/x -> ../secret` are not in `shippedPaths`, not in the tar, and do not change the hash.
  - `contextIsItsFolder`: `build.context "."` ships every regular file under `.devcontainer/`.
  - `outsideContextShipsOnlyCopySources`: `build.context ".."` and `COPY package.json scripts/*.sh /x/` ships the Dockerfile, `package.json` and the two matching scripts, nothing else.
  - `argInSourceRefused`, `addUrlRefused`, `copyFromOutsideImageRefused`, `escapingTheRepoRefused` (`COPY ../../etc/passwd`): each `refusal` contains `"use .orange/worker.Dockerfile or set worker-image"`.
  - `capRefused`: 201 MB of shipped files gives a refusal naming 200 MB.
  - `tagShape`: `orange-project-<last 8 hex>:plain-<16 hex>`.
  - `WorkerDockerfileTest.layerAfterFragment`: the fragment's lines come before `USER root` of orange's layer; `ENTRYPOINT []` and `USER <uid>:<gid>` are the last instructions; `PATH` starts `/opt/orange/bin`.
  - `fragmentWithFromRefused`; `dockerVariantAddsStaticBinariesAndIptables`: the docker variant's text holds the pinned tarball's version and sha256 check and `iptables`; the plain one holds neither.
  - `TarTest.readsBackWithTar`: write, then `tar -tvf` lists the entries with mode and size; a 150-byte name survives.
- [ ] **Step 2:** `./gradlew test --tests 'com.ai.orange.images.*Test'`. Expected: FAIL.
- [ ] **Step 3:** Implement. Globs expand with `PathMatcher` relative to the context directory; every file is opened with `NOFOLLOW_LINKS` and must be regular; sources resolve inside the repo root. The hash is sha256 over, in order: the layer text and its pins, uid:gid, the base ref, the build args sorted, each shipped path and its bytes sorted by path, the fragment text, the variant.
- [ ] **Step 4:** Run it. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(images): the image's inputs, its hash and its Dockerfile; regular files only`.

### Task 7: `ImageBuilder`: the `image_build` run, smoke checks and failures **[U1]**

**Files:**
- Create: `orange/src/main/java/com/ai/orange/images/ImageBuilder.java`, `BuildFailures.java`, `SmokeChecks.java`, `BuildBackend.java` (with `SysboxBackend` and `HostBackend` as nested or sibling classes)
- Modify: `orange/src/main/java/com/ai/orange/run/RunExecutors.java` (register it), `orange/src/main/java/com/ai/orange/mcp/EventLines.java` (words `build_log`), `application.yaml` (`orange.images`)
- Test: `orange/src/test/java/com/ai/orange/images/BuildFailuresTest.java` (with captured logs under `orange/src/test/resources/images/logs/`), `ImageBuilderIT.java`

**Interfaces:**
- Consumes: `WorkerImageRepository` (Task 2), `ImageInputs`, `WorkerDockerfile` (Task 6), `ImageDetector` (Task 5), `RunnerProperties.Container` limits and `runSystem` (Task 3).
- Produces:
  - `ImageBuilder implements RunExecutor`, kinds `{IMAGE_BUILD}`; the run's `input` is `{"project_id","task_id"?,"head_sha","hash","variant","image_id"}`;
  - `ImageBuilder.PRIORITY = 40`;
  - `BuildFailures.classify(String log, boolean unknownSeenBefore) -> Kind` with `enum Kind { TRANSIENT, DETERMINISTIC, UNKNOWN }`; `BuildFailures.next(int attempts, Kind k, boolean unknownSeenBefore) -> Next` where `Next(String status, Duration retryAfter)` gives `retrying` after 2m, 10m, 30m for attempts 1–3 and `failed` from attempt 4, or `failed` at once for deterministic;
  - `SmokeChecks.plain(String tag) -> Optional<String>` and `SmokeChecks.docker(String tag) -> Optional<String>` (the failure, empty when passed);
  - `BuildBackend.build(Run run, InputStream contextTar, String tag, Consumer<String> logLine) -> BuildResult(boolean ok, String logTail)`.
  - run events of type `build_log`, `{"line": …}`, one per builder log line, redacted like any other.

- [ ] **Step 1: Write the failing pure tests** (`BuildFailuresTest`, each log a resource file): `registry429IsTransient`, `registry5xxIsTransient`, `tlsTimeoutIsTransient`, `connectionResetIsTransient`, `aptTemporaryFailureResolvingIsTransient`, `apt503IsTransient`, `parseErrorIsDeterministic`, `runNonZeroIsDeterministic`, `unknownIsTransientOnceThenDeterministic`, `retriesAfter2Then10Then30ThenFails`.
- [ ] **Step 2: Write the failing ITs** (`ImageBuilderIT`: container mode, `orange.images.builder=host`, the test layer, `worker-image` base `orange-worker-test:local`):
  - `buildsLoadsAndPassesTheSmokeChecks`: the record ends `ready`, `docker image inspect <tag>` succeeds, the run succeeded, `build_log` events exist.
  - `aRunThatFailsIsDeterministic`: fragment `RUN exit 3` gives `failed`, `deterministic`, `log_tail` holds the last 40 lines and names `exit code: 3`.
  - `aFragmentThatRemovesGitFailsTheSmokeCheck`: `RUN rm -f $(command -v git)` gives `failed`, `deterministic`, `log_tail` contains `smoke: git`.
  - `aFragmentThatBreaksExitCodesFails`: a fragment replacing `/bin/sh` with a script that always exits 0 fails `smoke: exit 7`.
  - `aTransientFailureRetries`: fragment `RUN echo "Temporary failure resolving 'deb.debian.org'" && exit 100` gives `retrying`, `attempts` 1, `next_attempt_at` about 2 minutes on, no attention item.
  - `aCancelLeavesNoContainer`: cancel the run mid-build (fragment `RUN sleep 60`); `ContainerTestSupport.containersOf(runId)` is empty and the record is `retrying`.
  - `contextHoldsNoLink`: a link in `.orange/` is absent from the built image (`docker run … test ! -e /x`).
- [ ] **Step 3:** Run them. Expected: FAIL.
- [ ] **Step 4: Implement.**
  - The executor clones `head_sha` from the project's mirror into the run directory with orange's own git (`RunWorkspaces.cloneRef`), re-derives the inputs there and refuses (`failed`, deterministic, "the inputs changed under the build") a hash that differs from the record's.
  - `SysboxBackend`: `runSystem` with entrypoint `/bin/sh`, image `builderImage`, `builder` limits, no mounts, the context tar on stdin; the script starts `dockerd` (with `--registry-mirror` when one is set), waits for its socket, extracts the tar under `/ctx`, builds `Dockerfile.base` when present (tag `orange-base`), builds `Dockerfile` with `--build-arg` for the layer's pins and uid:gid, then `docker save <tag>` to stdout; logs go to stderr. orange pipes stdout into the host's `docker load`.
  - `HostBackend` (tests and development): extracts the tar into the run directory and runs the same two `docker build`s on the host. On Linux in container mode it logs a warning at start that builds then run as the host daemon's root.
  - Smoke checks run through `ContainerRuntime.run` with the `smoke` limits. The docker check runs only for the docker variant, and only with the sysbox backend; under `host` the record's notes say it was skipped.
  - The run carries label `orange.run=<id>` on every container, so `RunReaper` finds them.
- [ ] **Step 5:** Run `--tests 'com.ai.orange.images.*' --tests '*RunReaperIT'`. Expected: PASS.
- [ ] **Step 6: Commit** with the message `feat(images): the image_build run — a sysbox builder, docker load, smoke checks, transient retries`.

### Task 8: `ProjectImages` and `ImageAsk`: detection, the current image, the item

**Files:**
- Create: `orange/src/main/java/com/ai/orange/images/ProjectImages.java`, `ImageAsk.java`, `orange/src/main/java/com/ai/orange/project/ConventionChanged.java`
- Modify: `orange/src/main/java/com/ai/orange/project/SpaceService.java` (publishes `ConventionChanged` after commit, through `ProjectEvents`), `orange/src/main/java/com/ai/orange/run/WorkerRunner.java` (implement and ci_fix get the project's plain image), `EvidenceRunner.java` (verify, trial and session commands get the project's plain image; image trouble per Task 4), `PostRunSteps.java` (`IMAGE_BUILD` → `ProjectImages.after`), `orange/src/main/java/com/ai/orange/chat/ChatInbox.java` (`KINDS` gains `worker_image_failed`), `orange/src/main/java/com/ai/orange/attention/AttentionItem.java` (the three kind constants), `orange/src/main/java/com/ai/orange/project/WorkConventions.java` (`workerImage`, `evidenceDocker`)
- Test: `orange/src/test/java/com/ai/orange/images/ProjectImagesIT.java`, `ImageAskTest.java`

**Interfaces:**
- Consumes: Tasks 2, 5, 6, 7.
- Produces:
  - `ConventionChanged(UUID projectId, String key)`, after commit, for any convention that goes in force or is dropped;
  - `WorkConventions.workerImage(UUID projectId) -> Optional<String>`, `evidenceDocker(UUID projectId) -> boolean`;
  - `ProjectImages`:
    - `ensure(UUID projectId) -> void`: fetch the mirror, clone `origin/<base>` (orange's git, no container sees it), detect, and for each variant in use (`plain`; `docker` too when `evidence-docker`) `ensure` the row and queue an `image_build` unless one is active for it. A `DEFAULT` detection, or a `worker-image` set or dropped by the user, first `retire`s the project's rows. A deterministically failed row is never queued;
    - `imageFor(UUID projectIdOrNull, Variant v) -> Optional<String>`: the current tag; empty = the default image; also `touch`es the row;
    - `held(UUID projectId, Variant v) -> boolean` (delegates);
    - `unavailable(UUID projectId, String tag)`: the row goes back to `building` and a build is queued;
    - `after(Run run, RunResult result)`: files or resolves the item;
    - `sweep()` every 30 s: due retries are queued; `building` rows whose run ended go `retrying` (a restart or a lost lease is transient); every `orange.evidence.trial-recheck`, each active project's `ensure`;
    - listeners: `ProjectActivated`, `ConventionChanged` for `worker-image` and `evidence-docker`.
  - `ImageAsk.failed(Project p, WorkerImage row, String meanwhile)`: one open `worker_image_failed` item per project, dedupe key `worker_image_failed:<project id>:<hash>`. An open item of that kind for the project is rewritten in place (title, body, key) instead of filing another. The body says what was built from what (source, base ref, notes), the last 40 log lines, what the project uses meanwhile (`"still the image from <date>"` or `"nothing: its runs wait"`), and the fix (`"fix .orange/worker.Dockerfile or the devcontainer, or set worker-image (default releases the runs)"`);
  - `ImageAsk.built(UUID projectId, String tag)`: resolves it by `orange` with `"built <tag>"`;
  - `ImageAsk.open(UUID projectId) -> boolean`.

- [ ] **Step 1: Write the failing tests.**
  - `ImageAskTest.bodyNamesSourceTailAndMeanwhile`: the body contains the base ref, the 40th-from-last log line and not the 41st, and `"nothing: its runs wait"` when there is no current image.
  - `ProjectImagesIT` (container mode, host builder, the test layer; the project's repo is a bare repo standing in for GitHub; `worker-image` set to `orange-worker-test:local`):
    - `firstImageHoldsRunsThenRunsOnIt`: a ready task's implement stays `queued` while the build runs; once `ready`, the implement runs, and with the `probe` scenario and a `probe: /opt/orange/project-marker` line (the test layer writes that file) `fake-probe.txt` says it is visible.
    - `aDeterministicFailureFilesOneItemAndAFixResolvesIt`: commit `RUN exit 3`, `ensure`: one open `worker_image_failed` item. Commit another failing change, `ensure`: still one open item, its body changed. Commit a fix, `ensure`, build: the item is resolved by `orange` with resolution starting `"built orange-project-"`.
    - `meanwhileTheLastReadyImageIsUsed`: after a ready image, a failing change leaves `imageFor` at the old tag and the item says `"still the image from"`.
    - `aTransientFailureRetriesAndFilesNothing`: a transient-shaped failure, `next_attempt_at` set to the past, `sweep()`: a second build run is queued, `attempts` 2, no item.
    - `aBuildEndedByARestartRetries`: a `building` row whose run is `failed`/`coordinator_restart`, `sweep()`: `retrying`.
    - `settingWorkerImageDefaultReleasesTheRuns`: a held project; set `worker-image` to `default`: `held` is false and the queued implement runs on the default image.
    - `aMissingProjectImageIsImageUnavailable`: `docker rmi` the project's tag, run an implement: reason `image_unavailable`, the scheduler not paused, the row `building` and a build queued.
    - `planAndReviewUseTheDefault`: a plan run's and a diff review's container image is the default (assert on the `docker run` argv `WorkerRunner` builds, through a package-private hook).
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3: Implement.** The export (`bringHome`) passes no image. `EvidenceRunner` records `last_used_at` once per run. The detection clone is the same `RunWorkspaces.cloneRef` path `EvidenceTrials.detect` uses; factor it into a shared helper if both need it.
- [ ] **Step 4:** Run `--tests '*ProjectImagesIT' --tests '*ImageAskTest' --tests '*ChatInbox*' --tests '*ContainerRunIT' --tests '*EvidenceTrialIT'`. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(images): each project's runs start from its image; one item when it does not build`.

### Task 9: Admission by memory, the sysbox slot and holds **[U2: the budget's value only]**

**Files:**
- Create: `orange/src/main/java/com/ai/orange/run/Admission.java`, `RunFootprints.java`, `RunHolds.java`
- Modify: `orange/src/main/java/com/ai/orange/run/RunScheduler.java`, `RunRepository.java`, `RunsProperties.java` (`sysbox` slots, default 1)
- Test: `orange/src/test/java/com/ai/orange/run/AdmissionTest.java`, `RunFootprintsTest.java`, `RunSchedulerIT.java`

**Interfaces:**
- Consumes: `ProjectImages.held` (Task 8), `RunnerProperties.memoryBudget` and limits (Task 3).
- Produces:
  - `RunRepository.queuedInOrder(int limit) -> List<QueuedRun>`, `QueuedRun(UUID id, RunKind kind, int priority, OffsetDateTime queuedAt, UUID projectId)`, ordered by priority then age; `projectId` is `COALESCE(tasks.project_id, sessions.project_id, (input->>'project_id')::uuid)`;
  - `RunRepository.claim(UUID id, String workerId, Duration leaseTtl) -> Optional<Run>` (only while `queued`; `SKIP LOCKED`);
  - `record Footprint(long memoryBytes, boolean sysbox)`; `RunFootprints.of(RunKind kind, boolean evidenceDocker) -> Footprint`: in container mode `implement`/`ci_fix` 2560 MiB, `verify`/`evidence_trial` 3 GiB, or 4 GiB and sysbox under `evidence-docker`, `image_build` 3 GiB and sysbox (with the `host` builder: no sysbox), `diff_review`/`plan` 1 GiB, everything else 0; in process mode always `(0, false)`;
  - `RunHolds.held(QueuedRun r, Footprint f) -> Optional<String>`: the reason it waits (`no_image`, `sysbox_missing`; Task 11 adds `evidence_docker_hold`); agent kinds need the plain image, verify and trials the variant their convention asks for; plans never wait;
  - `Admission.pick(List<Candidate> queued, State s) -> List<UUID>`, `Candidate(QueuedRun run, Footprint f, boolean held)`, `State(long usedBytes, long budgetBytes /* ≤0 = none */, boolean sysboxBusy, Map<RunKind,Integer> freeSlots, int freeTotal)`;
  - `RunScheduler.fillSlots()` claims what `pick` returns, by id; it keeps the in-flight footprint of each run it started, and judge and decide runs still bypass `max-concurrent`.

- [ ] **Step 1: Write the failing pure tests** (`AdmissionTest`, budget 5 GiB unless said):
  - `aRunThatDoesNotFitWaits`: used 3 GiB, an implement (2.5 GiB) queued: nothing picked.
  - `heavyHeadHoldsBackHeavierBelowButNotLight`: used 2.5 GiB, queue `[verify 3 GiB, implement 2.5 GiB, diff_review 1 GiB]`: only the review is picked, though the implement would fit.
  - `inPriorityOrder`: two that fit are both picked, the higher priority first.
  - `sysboxSlotIsOne`: two `image_build`s queued: one picked; `sysboxBusy` true: none.
  - `buildsBeforeEvidenceDocker`: an `image_build` (priority 40) and an evidence-docker verify: the build.
  - `heldRunsAreSkippedNotBlocking`: a held 3 GiB run at the head does not hold back the implement behind it.
  - `noBudgetMeansNoMemoryGate`; `kindSlotsAndTotalStillApply`.
  - `RunFootprintsTest.processModeIsFree`, `evidenceDockerIsFourGigabytesAndSysbox`, `hostBuilderTakesNoSysboxSlot`.
- [ ] **Step 2: Write the failing ITs** (`RunSchedulerIT`, container-mode properties with stub executors that block until released):
  - `admitsByBudget`: budget `5g`, three implements queued: two run, the third stays `queued` until one ends.
  - `aHeldProjectsRunsStayQueuedWhileAnothersRun`: project A with a `building` image row, project B with none: B's implement runs, A's stays `queued`.
  - `directRunsCountButAreNotGated`: a running plan (1 GiB) counts towards `usedBytes`.
- [ ] **Step 3:** Run them. Expected: FAIL.
- [ ] **Step 4:** Implement. `fillSlots` reads `queuedInOrder(200)`, resolves footprints (one `evidenceDocker` lookup per project per fill) and holds, calls `pick`, then `claim`s each id; a lost race is skipped. `image_changed` and `run_queued` wake it.
- [ ] **Step 5:** Run `--tests '*AdmissionTest' --tests '*RunFootprintsTest' --tests '*RunSchedulerIT' --tests '*RunLoopE2EIT' --tests '*SchedulerPauseIT'`. Expected: PASS.
- [ ] **Step 6: Commit** with the message `feat(run): admit runs by their memory limits; one sysbox container at a time; hold a project without its image`.

### Task 10: Candidates on a task branch, and image inputs always reviewed

**Files:**
- Modify: `orange/src/main/java/com/ai/orange/run/ReactorDecision.java`, `TaskReactor.java`, `ReviewPolicy.java`, `EvidenceRunner.java` (the candidate's image, the `image` gap), `orange/src/main/java/com/ai/orange/run/TaskCancellation.java`, `orange/src/main/java/com/ai/orange/session/SessionClosing.java` (the review rule), `orange/src/main/java/com/ai/orange/run/RunPreparer.java` (the reviewer is told), `orange/src/main/resources/roles/reviewer.md`, `ProjectImages.java`, `application.yaml` (risk paths)
- Test: `ReactorDecisionTest.java`, `ReviewPolicyTest.java`, `orange/src/test/java/com/ai/orange/images/CandidateIT.java`

**Interfaces:**
- Consumes: Tasks 6, 7, 8.
- Produces:
  - `ProjectImages.forHead(Task t, String head) -> HeadImage`, `enum HeadImage { SAME, NEEDED, PENDING, READY, FAILED }`, read from the task's worktree at `head` (regular files only, as in Task 6; orange's own directory); `SAME` also for tasks of no project and in process mode;
  - `ProjectImages.buildCandidate(Task t, String head)`: `ensure` with `task_id`, then a detached `image_build`;
  - `ProjectImages.candidateFor(UUID taskId, String head) -> Optional<WorkerImage>`;
  - `ProjectImages.imageInputPaths(Task t, String head) -> Set<String>`: `.orange/**`, `.devcontainer/**`, `.devcontainer.json` and the files a devcontainer Dockerfile copies;
  - `TaskSnapshot` gains `HeadImage image` (last component); `Action.QueueImageBuild(String headSha)`;
  - `ReviewPolicy.required(Mode mode, boolean taskAsks, boolean risky, boolean imageInputs) -> boolean`: `imageInputs` gives true under every mode, `never` included;
  - evidence kind `image`, command `worker image`, exit null.

- [ ] **Step 1: Write the failing pure tests.**
  - `ReactorDecisionTest.newImageInputsBuildACandidateFirst`: `VERIFYING`, not verified, `NEEDED` gives `QueueImageBuild(head)`.
  - `pendingCandidateWaits`: `PENDING` gives `None`.
  - `readyOrFailedCandidateQueuesVerify`: both give `QueueVerify(head)`.
  - `sameImageQueuesVerifyAsBefore`.
  - `ReviewPolicyTest.imageInputsAreReviewedEvenUnderNever`; `withoutImageInputsNeverStaysNever`.
- [ ] **Step 2: Write the failing ITs** (`CandidateIT`, the run loop on, container mode, host builder, a project with a ready image and evidence `test -f /opt/candidate-marker`):
  - `aCandidateBuildsAndItsEvidenceRunsOnIt`: the fake commits `.orange/worker.Dockerfile` with `RUN touch /opt/candidate-marker` (through a `probe`-style file in the prompt's repo); a detached `image_build` with `task_id` in its input runs; the verify passes; a diff review ran although the project's `review` is `never`; the reviewer's prompt contains `"changes the worker image"`.
  - `aBrokenCandidateIsAGapRecordedByVerify`: the fragment is `RUN exit 3`: an `evidence` row of kind `image`, `passed=false`, output starting `"the worker image does not build: "`; the task goes back for a `ci_fix`; `failures` is 1; no `worker_image_failed` item.
  - `implementUsesTheCurrentImageNotTheBranchs`: the ci_fix's container image is the project's current tag.
  - `afterIntegrationNoRebuild`: once integrated, `ProjectImages.ensure`: the candidate's row has `task_id` null and is `current`; the count of `image_build` runs is unchanged.
  - `aCancelledTasksCandidateIsRemoved`: cancel the task; its candidate row is `removed`.
- [ ] **Step 3:** Run them. Expected: FAIL.
- [ ] **Step 4:** Implement. The reactor computes `forHead` only for a `VERIFYING` task with no passing verify of `head`. `image_changed` wakes the reactor's sweep for the project's verifying tasks. Session work uses `imageInputPaths` the same way in `SessionClosing`. The default `orange.routing.risk.paths` gains `.orange/**`, `.devcontainer/**`, `.devcontainer.json`.
- [ ] **Step 5:** Run `--tests '*ReactorDecisionTest' --tests '*ReviewPolicyTest' --tests '*CandidateIT' --tests '*TaskReactorIT' --tests '*DiffReviewIT' --tests '*SessionCloseIT'`. Expected: PASS.
- [ ] **Step 6: Commit** with the message `feat(images): a task's image changes build a candidate before verify and always get a review`.

### Task 11: Evidence with a Docker daemon of its own

**Files:**
- Create: `orange/src/main/java/com/ai/orange/run/DockerEvidence.java`, `orange/src/main/java/com/ai/orange/images/SysboxWatch.java`
- Modify: `orange/worker/entry` (the docker branch), `orange/worker/orange-layer.Dockerfile` (the docker variant's part), `EvidenceRunner.java`, `ContainerRuntime.java` (`sysboxAvailable()`), `SmokeChecks.java` (the docker check), `RunHolds.java`, `FailureReasons.java` (`evidence_docker_unavailable` not counted), `RunReaper.java` (nothing new if labels hold; check it)
- Test: `orange/src/test/java/com/ai/orange/run/DockerEvidenceTest.java`, `EvidenceDeadlineTest.java`, `orange/src/test/java/com/ai/orange/images/SysboxWatchIT.java`

**Interfaces:**
- Consumes: `runSystem` (Task 3), the docker variant (Tasks 6–8), `RunHolds` (Task 9).
- Produces:
  - `entry`, when uid 0 and `ORANGE_DOCKERD=1`: starts `/opt/orange/bin/dockerd --registry-mirror=$ORANGE_MIRROR --feature containerd-snapshotter=false` (no mirror flag when unset), waits for `/var/run/docker.sock` up to 60 s, copies `$ORANGE_WORK_FROM` to `/work` as the agent (`setpriv --reuid --regid --init-groups`), writes `/run/orange/ready`, then `exec`s its command as the agent. As uid ≠ 0 it prints the nonce and `exec`s, as before;
  - `DockerEvidence.start(Run run, Path clone, String tag) -> Started` (`docker run -d`, `evidence-docker` limits, the clone mounted read-only, waits for the marker and `docker exec … docker version` within 90 s, else throws `Unavailable`);
  - `DockerEvidence.exec(Started s, String command, Duration timeout, String nonce) -> CommandResult` (`docker exec -u <uid> -w /work -e DOCKER_HOST=unix:///var/run/docker.sock -e TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1 -e TESTCONTAINERS_RYUK_DISABLED=true -e HOME=<home> -e ORANGE_NONCE=<nonce> <name> /opt/orange/bin/entry sh -c <command>`);
  - `DockerEvidence.argv(...)` package-private and pure, for the test;
  - `EvidenceRunner.deadline(Duration kindTimeout, List<Duration> commandTimeouts) -> Duration`;
  - `ContainerRuntime.sysboxAvailable() -> boolean`, refreshed at start and every 5 minutes (`docker info --format '{{json .Runtimes}}'` names `sysbox-runc`);
  - `SysboxWatch`: files one critical `sysbox_unavailable` item (dedupe `sysbox_unavailable:<first held at>`) when a sysbox run is held for it, resolves it by `orange` when sysbox is back; keeps the 10-minute `evidence_docker_hold` per project and files one `evidence_docker_unavailable` item after 3 in a row (a pass resets the count).

- [ ] **Step 1: Write the failing pure tests.**
  - `DockerEvidenceTest.startIsSysboxReadOnlyAndLabelled`: the start argv has `--runtime=sysbox-runc`, `-d`, `--user 0`, `--memory 4g`, `--memory-swap 4g`, `--cpus 3`, one `--mount` ending `,readonly`, `--label orange.run=<id>`, and no `--privileged`, `--cap-drop` or socket.
  - `execCarriesExactlyItsEnvironment`: the exec argv's `-e` values are exactly the five above; nothing of the host's environment.
  - `EvidenceDeadlineTest.growsWithCommands`: kind 30m and one 60m command give 65m; `cappedAtTwoHours` (three 60m commands); `kindTimeoutWhenLarger`.
- [ ] **Step 2: Write the failing ITs** (no sysbox on the test host):
  - `SysboxWatchIT.sysboxMissingHoldsEvidenceDockerRuns`: a project with `evidence-docker` and a ready docker-variant row (inserted directly), a verify queued: it stays `queued`; one critical `sysbox_unavailable` item; another project's verify runs.
  - `threeUnavailableInARowFileOneItem`: record three `evidence_docker_unavailable` ends for a project: one item, and the project's evidence-docker runs are held for 10 minutes after each.
- [ ] **Step 3:** Run them. Expected: FAIL.
- [ ] **Step 4: Implement** the `EvidenceRunner` docker path: start once per run on the clone; each command by `exec` with its own row, timeout and tail; the nonce rule per command, and `docker inspect` when it did not appear (container gone or nonce missing: `evidence_docker_unavailable`, no row). A timed-out command removes the container; the remaining commands get rows `"not run: an earlier command timed out"` and the verify ends with those gaps. A lost lease, a cancel or a shutdown removes it too; the end always `docker rm -f`s it. Task verify, session verify and trials use `deadline(...)`.
- [ ] **Step 5:** Run `--tests '*DockerEvidenceTest' --tests '*EvidenceDeadlineTest' --tests '*SysboxWatchIT' --tests '*EvidenceRunnerIT' --tests '*ContainerRunIT'`. Expected: PASS. The real sysbox path is `SysboxLiveIT` (Task 15).
- [ ] **Step 6: Commit** with the message `feat(evidence): evidence-docker — one sysbox container per run, commands by docker exec`.

### Task 12: Conventions, the critical list and the evidence trial

**Files:**
- Modify: `orange/src/main/java/com/ai/orange/chat/CriticalActions.java`, `TypedCommands.java`, `orange/src/main/java/com/ai/orange/routing/RiskPaths.java` (per project), `TaskReactor.java` and `SessionClosing.java` (pass the project), `orange/src/main/java/com/ai/orange/project/WorkConventions.java` (`riskPaths`), `orange/src/main/java/com/ai/orange/evidence/EvidenceTrials.java`, `EvidenceAsk.java`, `orange/src/main/java/com/ai/orange/mcp/SteeringTools.java` (`orange_project`), `orange/src/main/java/com/ai/orange/status/StatusText.java`
- Test: `CriticalActionsTest.java`, `TypedCommandsTest.java`, `orange/src/test/java/com/ai/orange/routing/RiskPathsTest.java`, `EvidenceTrialsTest.java`, `EvidenceTrialIT.java`, `StatusText` tests

**Interfaces:**
- Produces:
  - `WorkConventions.riskPaths(UUID projectId) -> List<String>`;
  - `RiskPaths.touches(UUID projectIdOrNull, Path repo, String from, String to)`: the global globs plus the project's;
  - `CriticalActions`:
    - `set evidence-docker` to `true` is critical and typable; to `false` is not critical;
    - `set risk-paths` is critical when the new list lacks an entry of the active one (`Lookups.activeConvention(project, key) -> Optional<JsonNode>`), otherwise free;
    - `GUARDS` gains `risk-paths` (dropping it is critical). Dropping `evidence-docker` is not (it tightens);
  - `TypedCommands`: `set evidence-docker [of|for|in [project] P] to true` is typed for the matching `orange_set` call;
  - `EvidenceTrials.request` keys the trial by the project's image tag for the variant its convention asks for, and waits (returns empty) while that image is not ready; `image_changed` and `ConventionChanged` for `worker-image`/`evidence-docker` call it again, so a head failed on one image is tried on the next;
  - `EvidenceTrials.EXIT_127 = "the image lacks this tool: add it in .orange/worker.Dockerfile, or set worker-image"`;
  - `EvidenceTrials.dockerHint(String output, Path checkout) -> Optional<String>`: `"these tests need Docker; set evidence-docker to true to run them under sysbox"` when the output holds `Could not find a valid Docker environment` or `docker: not found` and a build file names `testcontainers` or `docker-compose`;
  - `EvidenceAsk` files no `evidence_missing` while `ImageAsk.open(project)`;
  - one image line for `orange_project` and the status: `image: <tag> (<source>: <base ref>)[, evidence-docker][; left out: <notes>]`, or `image: default`, or `image: building` / `image: failed (see the item)`.

- [ ] **Step 1: Write the failing tests.**
  - `CriticalActionsTest.evidenceDockerTrueIsCriticalAndTypable`, `evidenceDockerFalseIsFree`, `droppingEvidenceDockerIsFree`, `riskPathsAddingIsFree`, `riskPathsRemovingIsCritical`, `droppingRiskPathsIsCritical`, `orangeNeverSetsConventions` (`forOrange` unchanged).
  - `TypedCommandsTest.setEvidenceDockerIsTyped`; `setEvidenceDockerOfAnotherProjectIsNot`.
  - `RiskPathsTest.projectPathsAdd`: `orange/src/main/java/com/ai/orange/harness/X.java` is risky with orange-ai's list and not without it.
  - `EvidenceTrialsTest.exit127NamesTheFragment`, `dockerShapedFailureSuggestsEvidenceDocker`, `dockerShapedWithoutTestcontainersSaysNothing`.
  - `EvidenceTrialIT.settingWorkerImageRunsTheTrialAgain`: the repo's `make test` runs `test -f /opt/orange/project-marker`, so its trial fails on the default image; set `worker-image` to `orange-worker-test:local` (the test layer writes the marker); after the build, a second trial runs on the same head with the new tag and passes; the commands go in force.
  - `settingEvidenceDockerQueuesATrialOnTheDockerImage`: set `evidence-docker`; a docker-variant `image_build` is queued and held (`sysbox_missing`); no new trial until it is ready.
  - `noEvidenceMissingWhileTheImageItemIsOpen`.
  - The status test: the image line for a ready, a building and a default project.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--tests '*CriticalActions*' --tests '*TypedCommands*' --tests '*RiskPaths*' --tests '*EvidenceTrial*' --tests '*Status*' --tests '*SteeringAuditIT' --tests '*ChatActionsIT'`. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(images): worker-image, evidence-docker and risk-paths conventions; trials keyed by image`.

### Task 13: `ImageRetention`

**Files:**
- Create: `orange/src/main/java/com/ai/orange/images/ImageRetention.java`
- Test: `orange/src/test/java/com/ai/orange/images/ImageRetentionTest.java`, `ImageRetentionIT.java`

**Interfaces:**
- Produces:
  - `ImageRetention.plan(List<WorkerImage> rows, Map<String, Long> sizes, Map<UUID, String> projectStatus, Set<UUID> openTasks, Instant now, long maxDisk) -> List<WorkerImage>` (pure: the rows to remove);
  - `ImageRetention.run()`, daily: `docker rmi` the planned tags and mark their rows `removed`; `docker image prune -f`; `docker builder prune -f`; `docker container prune -f --filter label=orange.run`; then the mirror cap;
  - `ImageRetention.mirrorOverCap(long bytes, long cap) -> boolean`; over it: `docker stop <mirror container>`, delete the contents of `orange.images.mirror-dir`, `docker start` it.

  Current = per project and variant in use, the ready non-candidate row for the base head's inputs plus the one before it.

- [ ] **Step 1: Write the failing tests** (`ImageRetentionTest`):
  - `candidatesNeverCountAsCurrent`: the newest ready row with a `task_id` is not kept as current.
  - `currentAndOneBeforeStay`: three ready rows: the oldest goes after 7 days unused, the other two stay.
  - `openTasksCandidateStays`; `closedTasksCandidateGoes`; `candidateOlderThanSevenDaysGoes`.
  - `unusedSevenDaysGo`; `archivedProjectsImagesGoAfterSevenDays`.
  - `overBudgetLeastRecentlyUsedNonCurrentFirst`: budget 30 GB, 33 GB of images: non-current rows go, oldest `last_used_at` first, until under; current ones stay.
  - `mirrorOverCap`.
  - `ImageRetentionIT.removesThePlannedTag`: a test tag and its row; after `run()`, `docker image inspect` fails and the row is `removed`.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement. Sizes come from `docker image inspect --format '{{.Size}}'`. A `docker rmi` that fails (image in use) leaves the row as it is.
- [ ] **Step 4:** Run `--tests '*ImageRetention*'`. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(images): retention — current images and candidates kept, the rest by age and disk budget`.

### Task 14: orange-ai on Linux and its fragment

**Files:**
- Create: `.orange/worker.Dockerfile` (`RUN apt-get update && apt-get install -y --no-install-recommends python3 && rm -rf /var/lib/apt/lists/*`)
- Modify: what the spike's note lists as Linux-specific in orange's ITs (expected: `ExtraListenAddressesIT` and `::1`, `host-gateway` in the inner daemon); nothing else

This task's scope is exactly the spike note's "Linux IT fixes" list. If the list is empty, it is only the fragment.

- [ ] **Step 1:** For each failing test in the note, make the test pass on Linux without weakening what it checks (a condition on the platform only where the behaviour itself differs).
- [ ] **Step 2:** Run each touched test class on the Mac: `./gradlew test --tests '<class>'`. Expected: PASS. (They are checked on Linux in Task 17.)
- [ ] **Step 3: Commit** with the message `fix(test): orange's suite on Linux; orange-ai's worker fragment adds python3`.

### Task 15: The deploy, and `SysboxLiveIT` **[U1: the builder image step] [U2: the budget's value]**

**Files:**
- Create: `orange/src/test/java/com/ai/orange/e2e/SysboxLiveIT.java`, `deploy/vps/mirror.yml` (the registry's config), `deploy/vps/orange-mirror-gc.service`, `deploy/vps/orange-mirror-gc.timer`
- Modify: `deploy/vps/setup.sh`, `deploy/vps/compose.yaml` (the mirror service; Postgres `oom_score_adj: -800`), `deploy/vps/orange.service` (`OOMScoreAdjust=-800`), `deploy/README.md`

**Interfaces:**
- `SysboxLiveIT` (tagged `live`; skipped unless `docker info` lists `sysbox-runc`). Run on the VPS as `orange`:
  - `innerDockerdComesUpThroughEntry`;
  - `testcontainersPostgresAnswersOnLoopback` (a one-class Testcontainers check inside, with the docker variant of a temurin test image);
  - `twoCommandsShareWork`;
  - `aTimedOutCommandRemovesTheContainer`;
  - `nothingRootOwnedIsLeftInTheRunDirectory`;
  - `theBuilderBuildsAndBothSmokeChecksPass`.

- [ ] **Step 1: Write `SysboxLiveIT`.** On the Mac: `./gradlew liveTest --tests '*SysboxLiveIT'`. Expected: every test SKIPPED.
- [ ] **Step 2: Extend `setup.sh`**, in this order, with the spike's pins and fallbacks:
  1. sysbox: the pinned `.deb` and sha256; `bip` and `default-address-pools` in `daemon.json` first; when the spike found the installer restarts Docker, stop orange first and bring compose and orange back after; an upgrade removes `orange.run` containers first. Idempotent: nothing happens when the pinned version is installed. When the spike took the classic-store fallback, `"features": {"containerd-snapshotter": false}` too.
  2. `docker pull` the pinned dind digest and tag it `orange-builder:local`. **[U1]**
  3. The mirror: a `registry:2` compose service with `network_mode: host`, `REGISTRY_HTTP_ADDR` the run gateway and its port, proxying `https://registry-1.docker.io`, `ttl: 168h`, storage `/var/lib/orange/mirror`, running as the `orange` uid; a ufw rule for the run bridge to its port; the weekly garbage-collect timer; an optional Docker Hub read-only token (`ORANGE_MIRROR_HUB_TOKEN` in `/etc/orange/orange.env`) goes only into the registry's proxy config, never into orange's environment.
  4. The environment: `ORANGE_RUNNER_MEMORY_BUDGET` = available memory with orange, Postgres and ntfy up, minus 1.5 GiB, rounded down to 0.5 GiB (5 GiB today) **[U2]**; `ORANGE_RUNNER_MIRROR`; `ORANGE_IMAGES_MIRROR_DIR` and container name; the limits stay at their defaults.
  5. The checks, beside today's: `docker info` lists `sysbox-runc`; a sysbox container on the run network starts `dockerd`, pulls `hello-world` through the mirror and runs it; the same container gets 403 from the operator API and reaches neither the tailnet, link-local nor Postgres; it cannot write its read-only mount; a run container's `--memory` shows in its cgroup (`memory.max`); `docker system df` and `/var/lib/sysbox` within §8's caps.
- [ ] **Step 3:** `sh -n deploy/vps/setup.sh` and `shellcheck deploy/vps/*.sh` (when installed). Expected: no errors. `docker compose -f deploy/vps/compose.yaml config` with dummy variables. Expected: valid.
- [ ] **Step 4:** Update `deploy/README.md`: sysbox, the builder image, the mirror and its cap, the memory budget and how it is computed, the OOM settings.
- [ ] **Step 5: Commit** with the message `feat(deploy): sysbox, the builder image, a pull-through mirror and a memory budget`.

### Task 16: Docs, the full suite, the PR

**Files:**
- Modify: `CLAUDE.md` (the layout's `images/` entry; "Running Claude Code" and "In a container": the entrypoint, the nonce rule, project images, limits; "Isolation": builds and evidence-docker under sysbox, the builder, the mirror; "Verification": candidates, the image gap, the review rule, the verify deadline; the data model for V30; the config knobs `orange.images`, `orange.runner.memory-budget`, limits, `slots.sysbox`; the Deploy section; the live tests list with `SysboxLiveIT`), `docs/superpowers/specs/2026-11-12-orange-remote-first-design.md` (§7.8 and §11: a pointer to the R5 spec where it amends them), `plugin/skills/orange/SKILL.md` (only if it describes images or evidence that now differ)

- [ ] **Step 1:** Update the docs to say what the code now does, in the files' existing style.
- [ ] **Step 2:** `cd orange && ./gradlew test`. Expected: BUILD SUCCESSFUL, 0 failures.
- [ ] **Step 3: Commit** with the message `docs: R5 images per project and evidence-docker`. Push the branch and open the PR against `orange-e2e-base`.

### Task 17: Deploy, live checks and the R5 exit (needs the user's go-ahead)

Every step here changes the VPS or runs work on it. **Ask the user before Step 1**, and again before anything that restarts Docker or changes the image store.

- [ ] **Step 1: After the merge, deploy:** `deploy/deploy.sh`. Expected: `setup.sh`'s checks all `ok`, including the new ones.
- [ ] **Step 2: Live tests on the VPS as `orange`:** `./gradlew liveTest --tests '*SysboxLiveIT' --tests '*ContainerLiveIT'`. Expected: PASS, none skipped.
- [ ] **Step 3: Exit 1.** Two throwaway repos (a Node one with `.nvmrc`, a Gradle one with a toolchain version), tracked with `/orange:track`: each gets its image; its detected tests pass the trial and go in force; an implement task in each runs to `integrated`. Nobody touches the VPS.
- [ ] **Step 4: Exit 2.** orange-ai tracked with evidence `[{"command": "cd orange && ./gradlew test", "timeout": "PT60M"}]`, `evidence-docker: true` (the user's tap), `risk-paths` with `orange/src/main/java/com/ai/orange/{harness,config,mcp,roles}/**`, `**/RunWorkspaces.java`, `**/db/migration/**`, `orange/worker/**`, `.orange/**`, `deploy/**`, and the committed `.orange/worker.Dockerfile`. A small orange-ai task runs to `integrated` with that command passing as its evidence on the VPS.
- [ ] **Step 5: Exit 3.** A task whose branch commits a broken fragment: a diff review runs, the verify records the `image` gap, and it never merges.
- [ ] **Step 6: Exit 4.** `setup.sh`'s checks pass. After a week of use: `journalctl -k` shows no OOM kill outside a run's own cgroup, and `docker system df` plus `/var/lib/sysbox` stay within §8. Report both to the user.
