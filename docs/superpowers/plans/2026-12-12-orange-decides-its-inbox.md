# orange decides its own inbox: implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** orange answers its own inbox from the project's facts. The user gets only the critical list, honest escalations and live laptop sessions. Every item ends when the thing it is about ends.

**Architecture:** Rules settle what is mechanical:
- `PlanApproval`, the evidence trial, project activation, expiry.

A short `decide` run, shaped like the judge, settles what needs judgement:
- a plan whose planner asked first;
- a stuck task.

Both end in `AttentionService.resolve(…, "orange")`, behind a closed list of answers that `CriticalActions.forOrange` checks. orange decides before it files: no item exists while a decision runs.

**Tech Stack:** Java 27, Spring Boot 4, jOOQ + Flyway (Postgres 18), JUnit 5 + Testcontainers, FakeClaude, the React SPA (unchanged).

**Spec:** `docs/superpowers/specs/2026-12-12-orange-decides-its-inbox-design.md`. Read §5–§8 and §12 before any task. Decisions D1–D3 (§10) are assumed answered as recommended:
- Tasks marked **[D1]**, **[D2]** or **[D3]** are dropped if the user answers that decision the other way.
- Everything else stands either way.

## Global Constraints
- **Migration:** one, `V29__inbox_decides.sql`. Migrations are immutable once merged.
- **Who decided:** orange's decisions record `resolved_by = 'orange'`. Resolutions are one line.
- **The `decide` run:**
  - role `decide`, small tier, low effort, timeout 3 minutes;
  - no built-in tools, only `mcp__orange__decide_item`, and an empty working directory;
  - agent text goes last, in a per-run fenced block, as in `JudgePrompt`.
- **Answers orange may act on:** exactly a plan's `approve`, a plan's revision note, a task's reopen note. Anything else is filed for the user.
- **Never acted on by orange:** approving planner-proposed evidence while none is in force, archive, drop, cancel, any convention change.
- **New config:**
  - `orange.inbox.unstick-max` (default `1`);
  - `orange.inbox.decide-grace` (default `5m`);
  - convention `auto-decide-confidence` (default `0.8`, global, overridable per project).
- **The evidence trial** runs only when `orange.runner.isolation=container`, only with commands from `EvidenceDetector`, at most once per project, repo and base head.
- **No secrets** in any new log line, prompt or item. The repo is public: no hosts or IPs in docs.
- **Tests** never call a model: new FakeClaude scenarios `decide-answer`, `decide-escalate`, `decide-low`.

## Review Focus
1. **A decision run that never ends** (killed, lease expired, orange restarted) must still put the item in front of the user. That is the grace sweep, plus restart recovery of `deciding` plans. Task 7 tests both.
2. **A user answer that arrives while orange is deciding:**
   - a REST reopen or cancel of the task, or the user resolving the plan from a chat, wins;
   - orange's later answer is dropped (the plan is no longer `deciding`, the task no longer `needs_human`).
   
   Task 7 tests it.
3. **A trial on a repo whose base head moves mid-trial** records the head it ran on, not the newest one. The next sweep tries the new head. Task 5 tests it.
4. **A project the user archived while its trial ran** gets nothing put in force. Task 5 tests it.
5. **A secret that ends exactly at a chunk boundary, or is longer than the hold-back** never shows in any `chunk` event. Task 10 tests both.

---

### Task 1: Schema and run kinds

**Files:**
- Create: `orange/src/main/resources/db/migration/V29__inbox_decides.sql`
- Modify: `orange/src/main/java/com/ai/orange/run/RunKind.java`, `orange/src/main/java/com/ai/orange/planner/Plan.java`, `orange/src/main/java/com/ai/orange/attention/AttentionItem.java` and `AttentionRepository.java`, `orange/src/main/java/com/ai/orange/task/TaskRepository.java`
- Create: `orange/src/main/java/com/ai/orange/evidence/EvidenceTrial.java`, `EvidenceTrialRepository.java`
- Test: `orange/src/test/java/com/ai/orange/evidence/EvidenceTrialRepositoryIT.java`, extend `attention/…RepositoryIT` if present, otherwise add `AttentionRationaleIT`

**Interfaces:**
- Produces:
  - `RunKind.DECIDE("decide")` and `RunKind.EVIDENCE_TRIAL("evidence_trial")`;
  - `Plan.DECIDING = "deciding"`;
  - `AttentionItem.rationale()`, a new record component, last;
  - `AttentionRepository.resolve(UUID id, String by, String resolution, String rationale)`;
  - `TaskRepository.incrementAutoUnstick(UUID taskId) -> int` (the new count) and `autoUnstick(UUID) -> int`;
  - `EvidenceTrial(UUID id, UUID projectId, UUID repoId, String headSha, List<String> commands, String result /* running|passed|failed|unavailable */, String outputTail, UUID runId, OffsetDateTime createdAt)`;
  - `EvidenceTrialRepository.insert(projectId, repoId, headSha, commands, runId) -> Optional<EvidenceTrial>` (empty when that project, repo and head was already tried), `finish(id, result, outputTail)`, `latest(projectId, repoId) -> Optional<EvidenceTrial>`.

- [ ] **Step 1: Write `V29__inbox_decides.sql`.**
  - widen `runs_kind_check` with `'decide', 'evidence_trial'`, copying the current list from `V26__run_kind_chat.sql`;
  - widen the plans status check with `'deciding'` and recreate `idx_plans_open` with `WHERE status IN ('planning','asking','deciding')`;
  - `ALTER TABLE tasks ADD COLUMN auto_unstick int NOT NULL DEFAULT 0`;
  - `ALTER TABLE attention_items ADD COLUMN rationale text`;
  - `CREATE TABLE evidence_trials` with a `uuidv7()` primary key, `project_id` and `repo_id` (FKs), `head_sha text NOT NULL`, `commands jsonb NOT NULL`, `result text NOT NULL CHECK (result IN ('running','passed','failed','unavailable'))`, `output_tail text`, `run_id uuid`, `created_at`, `updated_at` with `touch_updated_at()`, and `UNIQUE (project_id, repo_id, head_sha)`.
- [ ] **Step 2:** `./gradlew generateJooq`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Write the failing tests.**
  - `EvidenceTrialRepositoryIT.aHeadIsTriedOnce`: the second `insert` for the same project, repo and head is empty.
  - `latestIsTheNewest`.
  - `AttentionRationaleIT.resolveKeepsTheRationale`: `findById(...).rationale()` equals the value given.
- [ ] **Step 4:** Implement the enum and constant additions and the repository methods. `AttentionItem`'s mapper reads `rationale`. The existing `resolve(id, by, answer)` delegates with `null`.
- [ ] **Step 5:** `./gradlew test --tests '*EvidenceTrialRepositoryIT' --tests '*AttentionRationaleIT' --tests '*RepositoryIT'`. Expected: PASS.
- [ ] **Step 6: Commit** with the message `feat(inbox): V29 — decide and evidence_trial runs, deciding plans, trials, rationale`.

### Task 2: `PlanApproval` decides instead of asking

**Files:**
- Modify: `orange/src/main/java/com/ai/orange/planner/PlanApproval.java`
- Test: `orange/src/test/java/com/ai/orange/planner/PlanApprovalTest.java` (rewrite the cases that asked on size and risk)

**Interfaces:**
- Produces:
  - `PlanApproval.Outcome { DISPATCH, ASK, DECIDE, WAIT_TRIAL }`;
  - `record Decision(Outcome outcome, String reason)`, with `ask()` kept as `outcome == ASK`;
  - `static Decision decide(String convention, Evidence evidence, PlanJson plan)`;
  - `enum Evidence { IN_FORCE, TRIAL_PENDING, NONE }`.
  
  `askAboveTasks` leaves the signature. `PlannerProperties.askAboveTasks` stays for the brief's size line.

- [ ] **Step 1: Write the failing tests**, first match wins:
  - `noEvidenceAndPlannerCommandsAsks`: `NONE` with `plan.evidence()` non-empty gives `ASK`, with reason `"approving puts its proposed tests in force"`.
  - `noEvidenceAndNoCommandsAsks`: `NONE` with empty evidence gives `ASK`, with reason `"no tests in force yet"`.
  - `trialPendingWaits`: `TRIAL_PENDING` gives `WAIT_TRIAL`.
  - `alwaysAsks`, `neverDispatches`.
  - `askFirstGoesToADecision`: under `auto`, `askFirst=true` gives `DECIDE`, with the planner's reason.
  - `riskyDispatches`, `largeDispatches` (12 tasks).
  - `blankConventionIsAuto`.
- [ ] **Step 2:** `./gradlew test --tests '*PlanApprovalTest'`. Expected: FAIL to compile.
- [ ] **Step 3:** Implement the table above. Callers are updated in Task 7: for now `PlanService` maps `DECIDE` and `WAIT_TRIAL` to the old ask path, so the build stays green.
- [ ] **Step 4:** Run the test. Expected: PASS. Then run `./gradlew test --tests '*PlanFlowIT'` and update its size and risk asserts to dispatch.
- [ ] **Step 5: Commit** with the message `feat(inbox): plans dispatch unless they trip the critical list; ask_first goes to a decision`.

### Task 3: Session items expire; idle notes move to the brief **[D3 for the idle half]**

**Files:**
- Modify: `orange/src/main/java/com/ai/orange/session/SessionReactor.java` (the `Sweep` record and `onSweep`), `SessionService.java` (`sweep`), `orange/src/main/java/com/ai/orange/attention/AttentionRepository.java`
- Test: `SessionReactorTest`, and a new `orange/src/test/java/com/ai/orange/session/SessionExpiryIT.java`

**Interfaces:**
- Produces:
  - `AttentionRepository.openSessionItemsOfStaleSessions(Duration staleAfter) -> List<AttentionItem>` (it joins `sessions.last_event_at`);
  - `AttentionService.expireStaleSessionItems(Duration staleAfter) -> int`, which resolves them with `by="orange"` and resolution `"stale: no word from the session since <last_event_at>"`;
  - `SessionReactor.Sweep` loses `raiseIdle`.

- [ ] **Step 1: Write the failing tests.**
  - `SessionReactorTest.finishedNeverRaises`: `onSweep(FINISHED, 2h, …)` gives `Sweep(false)`.
  - `SessionExpiryIT.aStaleSessionsItemsResolve`:
    - a session with an open `session_waiting` item and `last_event_at` 13 h ago;
    - `sessions.sweep()` leaves the item `resolved`, with `resolvedBy="orange"` and the resolution starting `"stale:"`.
  - `freshSessionKeepsItsItem`: 1 h ago, the item stays open.
  - `noIdleItemIsFiled`: a stop with nothing to ask, swept after `idle-after`, files no `session_idle` item.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3: Implement.**
  - `SessionService.sweep` calls `attention.expireStaleSessionItems(props.staleAfter())` first.
  - Remove the idle filing.
  - Keep `AttentionItem.SESSION_IDLE` as a constant for old rows.
  - The brief already carries sessions that are `stopped` and `finished` in its facts: check `BriefSnapshots` lists them, and add the session's last message line if it does not.
- [ ] **Step 4:** Run the tests, plus `--tests '*JudgeIT' --tests '*SessionCloseIT' --tests '*BriefSnapshotIT'`. Expected: PASS. Fix the tests that expected an idle item.
- [ ] **Step 5: Commit** with the message `feat(inbox): a stale session's items resolve; idle sessions go to the brief, not the inbox`.

### Task 4: Proposed projects become active **[D2]**

**Files:**
- Modify: `orange/src/main/java/com/ai/orange/project/ProjectService.java` (the new-repo branch at about line 79)
- Test: `orange/src/test/java/com/ai/orange/project/ProjectReposIT.java`

**Interfaces:**
- Produces:
  - a new repo **with** a GitHub key gives an `active` project, no item, and a space note authored `orange`: `"orange is tracking <name> (<owner/name>) since <date>; archive it from a chat to stop"`;
  - an `ApplicationEvent` `ProjectActivated(UUID projectId)`, published after commit, which Task 5 listens to;
  - a repo **without** a key stays `proposed`, with no item.

- [ ] **Step 1: Write the failing tests.**
  - `aGithubRepoBecomesAnActiveProject`: status `active`, no `project_proposed` item, one note.
  - `aRepoWithoutGithubStaysProposedSilently`: status `proposed`, no item.
  - `activationIsPublished`: capture the event.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement. `AttentionService.resolve`'s handling of `project_proposed` answers stays for old items.
- [ ] **Step 4:** Run `--tests '*ProjectReposIT' --tests '*SessionServiceIT*' --tests '*ChatInboxIT'`. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(inbox): a repo the user works in on GitHub becomes an active project`.

### Task 5: The evidence trial **[D1]**

**Files:**
- Create: `orange/src/main/java/com/ai/orange/evidence/EvidenceTrials.java`
- Modify: `orange/src/main/java/com/ai/orange/run/EvidenceRunner.java` (it runs the `EVIDENCE_TRIAL` kind), `orange/src/main/java/com/ai/orange/run/RunScheduler.java` (trial runs take a `verify` slot), `orange/src/main/java/com/ai/orange/evidence/EvidenceAsk.java`, `orange/src/main/java/com/ai/orange/chat/CriticalActions.java` (Javadoc §7.4 note only)
- Test: `orange/src/test/java/com/ai/orange/evidence/EvidenceTrialIT.java` (container mode, as `ContainerRunIT` does), `EvidenceTrialsTest.java`

**Interfaces:**
- Consumes: `EvidenceTrialRepository` (Task 1) and `ProjectActivated` (Task 4).
- Produces:
  - `EvidenceTrials.request(UUID projectId) -> Optional<UUID>` (the queued run id; empty when not eligible);
  - `EvidenceTrials.state(UUID projectId) -> PlanApproval.Evidence`;
  - `EvidenceTrials.sweep()`, called from the attention sweep;
  - an `ApplicationEvent` `TrialFinished(UUID projectId, boolean passed)`, after commit;
  - `EvidenceAsk.trialFailed(Project, EvidenceTrial)`, which files or updates the item.

  **Eligible** means all of these: container mode; the project is active; no `evidence` convention in force; the user never dropped one (no `dropped` evidence item authored by the user); `EvidenceDetector` finds commands at the mirror's `origin/<base>` head; and no trial exists yet for that head.

- [ ] **Step 1: Write the failing tests.**
  - `EvidenceTrialsTest.notEligibleInProcessMode`, `notEligibleWhenUserDroppedEvidence`, `notEligibleWhenInForce`.
  - `EvidenceTrialIT.passingTrialPutsCommandsInForce`:
    - a bare repo standing in for GitHub, with `test.sh` exiting 0 and `Makefile` `test:` calling it;
    - the convention in force is `["make test"]`, authored `orange`;
    - a decision note cites the head;
    - the open `evidence_missing` item is resolved by `orange`.
  - `failingTrialFilesTheItemWithOutput`: `exit 3` leaves nothing in force; the item body contains `make test` and the output tail.
  - `archivedMeanwhileGetsNothing`: archive the project before the run ends; nothing goes in force.
  - `movedBaseIsTriedAgain`: a new commit on the base, then `sweep()`, queues a second trial for the new head; the first trial records the old head.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3: Implement.**
  - `EvidenceRunner` runs a trial like a session's check: a clone of the head under the run's directory, each command in its own container. Reuse `SessionChecks`'s clone-and-run path, factored out if needed.
  - It records the result in `evidence_trials`, not in `evidence`.
  - On a pass, under the project's row lock, re-check eligibility, then put the convention in force through `SpaceService`, authored `orange`.
- [ ] **Step 4:** Run the tests, plus `--tests '*ContainerRunIT' --tests '*SessionCloseIT'`. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(inbox): orange puts detected tests in force once they pass on the base`.

### Task 6: The `decide` run

**Files:**
- Create:
  - `orange/src/main/java/com/ai/orange/inbox/DecidePrompt.java`
  - `orange/src/main/resources/roles/decide.md`
  - `orange/src/main/java/com/ai/orange/inbox/InboxProperties.java` (`orange.inbox`: `unstickMax` 1, `decideGrace` 5m)
- Modify: `orange/src/main/java/com/ai/orange/mcp/WorkerTools.java` (`decide_item`), `orange/src/main/java/com/ai/orange/roles/ToolPolicy.java` (`DECIDE`), `orange/src/main/java/com/ai/orange/run/RunPreparer.java`, `application.yaml` (the routing rule for role `decide`, `orange.runs` timeout `decide: 3m`), `orange/src/test/resources/fake-claude/FakeClaude.java`
- Test: `DecidePromptTest`, `WorkerToolsDecideIT` (or extend the existing worker MCP IT)

**Interfaces:**
- Produces:
  - `DecidePrompt.forPlan(Plan, PlanJson, ProjectFacts) -> String` and `DecidePrompt.forTask(Task, List<TaskEvent>, String lastReport, ProjectFacts) -> String`, where `ProjectFacts` reuses `JudgePrompt`'s project block (extract it into a shared `ProjectFactsText`);
  - the run's `input`: `{"subject":"plan"|"task","plan_id"|"task_id":…}` (a task run also sets `runs.task_id`);
  - the `decide_item` arguments `{verdict:"answer"|"escalate", answer:string, confidence:number 0..1, rationale:string}`, stored as the run's outcome `{"decision":{…}}`. A second call is refused, and a call missing `answer` when `verdict=answer` is refused.
  - FakeClaude, when `decide_item` is allowed:
    - by default, `answer`, `"approve"` for a plan or `"retry with smaller steps"` for a task, confidence 0.9;
    - `[[fake:decide-escalate]]`;
    - `[[fake:decide-low]]` (confidence 0.3).

- [ ] **Step 1: Write the failing tests.**
  - `DecidePromptTest.agentTextIsFencedLast`: the planner's reason and the task's report sit after the project facts, inside `<<<…id…` fences with the run's id.
  - `planPromptListsTasksAndRequest`.
  - `WorkerToolsDecideIT.oneCallOnly`, `answerNeedsText`, `confidenceIsClamped`.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3: Implement.**
  - The role prompt says, in orange's voice: decide as the user would from the facts below; escalate only when the facts do not settle it; never escalate to be safe; never approve tests or settings (those are not yours to approve); answer in one short line.
  - `ToolPolicy.DECIDE` has no built-in tools, only `mcp__orange__decide_item`, and permission mode `dontAsk`.
  - The run starts in an empty directory under its run root, as the judge's does.
- [ ] **Step 4:** Run the tests. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(inbox): the decide run — a judge-shaped run for plans and stuck tasks`.

### Task 7: `InboxDecisions`: decide first, file if not

**Files:**
- Create: `orange/src/main/java/com/ai/orange/inbox/InboxDecisions.java`, `InboxSweeper.java`
- Modify: `orange/src/main/java/com/ai/orange/planner/PlanService.java` (`decide`, `failLeftovers`, `fail`), `orange/src/main/java/com/ai/orange/task/TaskAttention.java` (`stuck`), `orange/src/main/java/com/ai/orange/run/PostRunSteps.java` (`DECIDE` → `InboxDecisions.after`), `orange/src/main/java/com/ai/orange/chat/CriticalActions.java` (`forOrange`), `orange/src/main/java/com/ai/orange/attention/AttentionService.java` (`resolve(id, answer, by, rationale)`)
- Test: `orange/src/test/java/com/ai/orange/inbox/InboxDecisionsTest.java` (pure act and file rules), `InboxDecisionsIT.java`

**Interfaces:**
- Consumes:
  - `PlanApproval.Decision` (Task 2);
  - `EvidenceTrials.state` and `request`, plus `TrialFinished` (Task 5; without D1, `state` is always `NONE`);
  - `RunKind.DECIDE` (Task 6);
  - `TaskRepository.incrementAutoUnstick` (Task 1).
- Produces:
  - `InboxDecisions.decidePlan(UUID planId)`, which queues a decide run (the plan is already `deciding`);
  - `InboxDecisions.decideTask(Task task, String why, long eventId) -> boolean`: true when a run was queued; false means file now;
  - `InboxDecisions.after(Run run, RunResult result)`;
  - `InboxDecisions.sweep() -> int`, which files what outlasted `decideGrace` or has no live run;
  - `static Act InboxDecisions.judge(Subject subject, Verdict v, double threshold, boolean answerIsCritical)`, where `Act = ACT | FILE_WITH_ANSWER | FILE`;
  - `CriticalActions.forOrange(Subject subject, String answer, boolean evidenceInForce, boolean planCarriesEvidence) -> boolean` (critical).

- [ ] **Step 1: Write the failing pure tests** (`InboxDecisionsTest`):
  - `highConfidenceAnswerActs`;
  - `lowConfidenceFilesWithAnswer`;
  - `escalateFiles`;
  - `approveOfPlanCarryingEvidenceWithNoneInForceIsCriticalAndFiled`;
  - `answerOutsideTheClosedListFiles`: `"cancel"` for a task gives `FILE_WITH_ANSWER`, and `"archive"` likewise.
- [ ] **Step 2: Write the failing ITs** (`InboxDecisionsIT`, the run loop on, FakeClaude):
  - `askFirstPlanIsApprovedByOrangeAndDispatches`:
    - a plan with `[[fake:plan-ask]]` under `auto`, evidence in force;
    - it ends `dispatched` with no open `plan_approval` item;
    - the resolved item, or the plan's chat, has `resolvedBy="orange"` and a rationale.
  - `escalatedPlanAsksWithOrangesAnswer` (`[[fake:decide-escalate]]`): an urgent `plan_approval` item exists, with `proposedAnswer` set.
  - `stuckTaskIsReopenedOnceThenAsks`:
    - a task with `[[fake:report-blocked]]`;
    - the first `needs_human` gives a decide run, and the task is reopened by `orange` with the note;
    - the second `needs_human` files an urgent item;
    - `auto_unstick` is 1.
  - `userReopenWhileDecidingWins`: reopen over REST before the decide run ends; orange's answer is dropped; no item.
  - `restartFilesADecidingPlan`: a plan left `deciding` plus `failLeftovers()` gives an `asking` plan with an item, not `failed`.
  - `graceFilesWhenTheRunNeverEnds`: a decide run left `queued` past `decideGrace`; `sweep()` files the item.
  - `trialEndRedecidesWaitingPlans` **[D1]**: a plan in `deciding` with reason `waiting for the evidence trial` dispatches after a passing trial, and asks after a failing one.
  - `planFailedIsRetriedOnce`: `[[fake:error]]` on the planner once, then success: no `plan_failed` item. Twice: the item is filed.
- [ ] **Step 3:** Run them. Expected: FAIL.
- [ ] **Step 4: Implement.**
  - **`PlanService.decide`** maps the outcomes:
    - `DISPATCH` as today;
    - `ASK` as today;
    - `DECIDE` gives the status `deciding`, then `decidePlan`;
    - `WAIT_TRIAL` gives `deciding` with the reason `"waiting for the evidence trial"`, plus `EvidenceTrials.request`.
  - **`failLeftovers`** turns `deciding` plans into an ask.
  - **`PlanService` revises once** on a planner failure before `fail(...)` files the item. Mark the retry in the revision's note `"orange retried: <failure>"`, and allow only one such revision per request chain.
  - **`TaskAttention.stuck`** calls `decideTask` first and files only when it returns false.
  - **Non-fixable reasons** are never decided: `worktree_moved`, `repo_unavailable`, integration git errors (read the task's last event's reason), and cap reached.
  - **`after`** re-checks the subject under its lock: the plan still `deciding`, the task still `needs_human`. Anything else drops the answer.
  - **The sweeper** runs every `orange.attention.sweep`.
- [ ] **Step 5:** Run the ITs, plus `--tests '*PlanFlowIT' --tests '*TaskAttention*' --tests '*RunLoopE2EIT'`. Expected: PASS.
- [ ] **Step 6: Commit** with the message `feat(inbox): orange decides plans and stuck tasks before asking; the critical list guards its answers`.

### Task 8: Showing what orange decided

**Files:**
- Modify: `orange/src/main/java/com/ai/orange/chat/ChatInbox.java` (the closing line), `orange/src/main/java/com/ai/orange/brief/BriefSnapshots.java` and `BriefSnapshot` (`decided` facts), `orange/src/main/java/com/ai/orange/brief/BriefText.java`, `orange/src/main/java/com/ai/orange/status/StatusText.java` (the start-context line), `orange/src/main/java/com/ai/orange/brief/BriefService.java` (`brief_urgent` superseded)
- Test: `ChatInboxIT`, `BriefSnapshotIT`, `BriefTextTest`, `StatusText` tests

**Interfaces:**
- Produces:
  - `BriefSnapshot.decided: List<Decided(String kind, String title, String answer, String rationale, OffsetDateTime at)>`: the items resolved by `orange` since the window's start, at most 20, oldest first;
  - a start-context line: `orange decided N things since <time>; orange_attention status=resolved lists them`, omitted when N is 0.

- [ ] **Step 1: Write the failing tests.**
  - `ChatInboxIT.orangesDecisionPostsWhy`: the closing message equals `"orange decided: approve. Why: <rationale>"`.
  - `BriefSnapshotIT.listsOrangesDecisions`.
  - `BriefTextTest.decidedBlockIsPrintedByRule`.
  - `briefUrgentIsSupersededByTheNextBrief`: an open `brief_urgent` item ends `resolved` with resolution `"superseded by the brief of <time>"` after the next scheduled brief.
  - The status line test.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement. The steering context stays at most 8 lines, so the new line replaces the hint when the limit is reached.
- [ ] **Step 4:** Run `--tests '*Brief*' --tests '*ChatInbox*' --tests '*Status*'`. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(inbox): what orange decided shows in its chat, the brief and the start context`.

### Task 9: Applying the new rules once at start

**Files:**
- Create: `orange/src/main/java/com/ai/orange/inbox/InboxStartSweep.java` (`@EventListener(ApplicationReadyEvent)`)
- Test: `InboxStartSweepIT`

**Interfaces:**
- Consumes: Tasks 3, 4 and 5.
- Behaviour:
  - open `session_idle` items resolve with `by="orange"` and resolution `"moved to the brief"` **[D3]**;
  - stale session items expire (Task 3);
  - open `project_proposed` items whose project has a GitHub repo resolve with `"confirm"` by `orange`, which activates them **[D2]**;
  - each activated project gets a trial request **[D1]**.
  
  Idempotent: a second start changes nothing.

- [ ] **Step 1: Write the failing test** `startSweepAppliesTheRulesOnce`: seed one item of each kind, run it twice, then assert the states, and that the second run resolved 0 items.
- [ ] **Step 2:** Run it. Expected: FAIL.
- [ ] **Step 3:** Implement. It runs in its own transaction, and an error is logged and never stops the start.
- [ ] **Step 4:** Run it. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(inbox): open items are brought under the new rules once at start`.

### Task 10: PR #45 follow-ups

**Files:**
- Modify: `orange/src/main/java/com/ai/orange/chat/ChatService.java` (`Reply.delta` and the chunk emitter), `orange/src/main/java/com/ai/orange/chat/TypedCommands.java` and wherever the run's `Turn` is built (`ChatPrompt` / `SteeringTools` lookups), `REPO_SHAPE` handling
- Test: `ChatServiceIT`, `TypedCommandsTest`, `SteeringAuditIT`

**Interfaces:**
- Produces:
  - `RunSecrets.maxLength(UUID runId) -> int`;
  - `Reply.delta` emits only `turnSafe` minus its last `maxLength - 1` characters until the turn finishes;
  - the `Turn` for a critical call is read at call time: the chat's user messages after the last finished reply, up to now;
  - `TypedCommands.typed(..., Set<String> knownRepoKeys)`: a bare `owner/name` without the noun is typable only when it is in `knownRepoKeys`; a GitHub URL or absolute path stays typable.

- [ ] **Step 1: Write the failing tests.**
  - `ChatServiceIT.secretSplitAcrossChunksNeverStreams`: the secret `s3cr3t-XYZ` arrives as `"… s3cr"` + `"3t-XYZ …"`, and no `chunk` event contains `s3cr`.
  - `secretAtChunkBoundary`.
  - `secretLongerThanAChunk`.
  - `SteeringAuditIT.aMessageStoredAfterTheRunStartedIsTyped`: store the user's `attach repo me/new` after the run starts, then the call; it acts without a card, as `typed`.
  - `TypedCommandsTest.unknownBareOwnerNameNeedsATap` (`attach docs/api`), `knownBareOwnerNameIsTyped`, `githubUrlIsTyped`, `absolutePathIsTyped`.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement as in the Interfaces block. Final messages are unchanged: they are already redacted whole.
- [ ] **Step 4:** Run `--tests '*ChatService*' --tests '*TypedCommands*' --tests '*SteeringAudit*' --tests '*CriticalActions*'`. Expected: PASS.
- [ ] **Step 5: Commit** with the message `fix(chat): hold back a secret's length of streamed text; late messages count as typed; bare owner/name must be a known repo`.

### Task 11: Docs, full suite, PR

**Files:**
- Modify: `CLAUDE.md` (Architecture: a new "orange decides its own inbox" section; the attention, plans and stuck-tasks paragraphs, the evidence paragraph, the data model for V29, the config knobs), `docs/superpowers/specs/2026-12-11-orange-steering-chats-design.md` §7.4 item 2 (the D1 exception, pointing to the new spec), `plugin/skills/orange/SKILL.md` if it tells the user to confirm proposed projects

- [ ] **Step 1:** Update the docs to say what the code now does, in the files' existing style.
- [ ] **Step 2:** `cd orange && ./gradlew test`. Expected: BUILD SUCCESSFUL, 0 failures.
- [ ] **Step 3: Commit** with the message `docs: orange decides its own inbox`. Push the branch and open the PR against `orange-e2e-base`.
- [ ] **Step 4: After the merge, deploy** (`deploy/deploy.sh`) and run the live checks of spec §9:
  - the proposed projects become active;
  - orange-sandbox keeps its evidence;
  - orange-ai's trial fails and is filed with the reason (Docker is needed until R5);
  - the old idle and stale session items are resolved;
  - `orange_attention` lists only what the user alone can answer.
