# orange decides its own inbox

Stage 1 of the steering-chats spec's next stages (`2026-12-11-orange-steering-chats-design.md` §11.1), with the stale items found on 2026-12-12 and the three minor follow-ups left from PR #45.

## 1. Intent

orange sits above agents that ask for approval of everything. If it forwards those approvals to the user, it is pointless. It holds every project's goals, decisions, notes and conventions, so it should decide for itself unless the action is very critical or sensitive (the user's rule, 2026-12-11).

Today it does not. On 2026-12-12 its inbox held 13 open items, none urgent:
- 7 proposed projects, the oldest waiting since 2026-11-16;
- 1 `evidence_missing`;
- 4 "finished and is idle" notes, two of them from November;
- 1 session question.

A `session_waiting` item had stayed urgent for four weeks after its session died.

None of these needed the user's judgement. Each needed either a decision orange could have made from what it knows, or nothing at all.

### Success
- The inbox holds only what the user alone can answer: the critical list (steering-chats spec §7.4), orange's honest "I can't decide this" escalations, and the user's own laptop sessions while they are live.
- Every decision orange takes is visible: who decided it, what was decided and why, on the item and in the brief. Where an operation exists that reverses it, the decision names that operation.
- No item outlives the thing it is about.

## 2. Goals, non-goals, anti-goals

**Goals**
1. **Plans.** A plan dispatches unless it trips the critical list. The planner's `ask_first` goes to a decision run before it can reach the user.
2. **Evidence.** orange puts the commands it detected in force itself, once they have passed on the project's base in a container (decision D1).
3. **Stuck tasks.** orange tries to unstick a task from the project's facts before asking. The number of tries per task is capped.
4. **Proposed projects.** ~~A repo the user works in becomes an active project without asking (decision D2).~~ Replaced by the user's decision of 2026-12-13 (§5.4): orange never tracks a repo by itself; a new repo waits as a quiet proposal, and the user tracks it with one explicit action.
5. **Session items.** Items about the user's own sessions expire when the session moves on, ends or goes stale. "Finished and idle" notes leave the inbox for the brief (decision D3).
6. **One definition of "ask the user".** The critical list (`CriticalActions`) guards orange's own decisions as it already guards a chat's calls.
7. **The PR #45 minors:**
   - redaction across streamed chunks;
   - a message that arrives late counts as typed;
   - bare `owner/name` lookalikes such as `docs/api`.

**Non-goals**
- Answering a laptop session outside its stop hook. orange cannot deliver an answer there; the judge already decides while the hook waits.
- Answering Claude Code's permission prompts through the `PermissionRequest` hook. That is a separate, riskier piece.
- Open memory, and grouping repos into one project automatically (the 4 healthara repos). A chat can do the grouping by hand.
- Changing the judge.

**Anti-goals.** These count as failure even if everything works:
- orange acts on something on the critical list because a model said so. The check is in code, never only in a prompt.
- A decision the user cannot see, or cannot find out the reason for.
- Detected commands go in force and then fail every check, blocking all of the project's work. That is why a trial run comes first.
- orange loops on a stuck task: answering, failing and answering again.
- The inbox gets quieter by hiding things the user needed to know.

## 3. Constraints
- **The critical list is unchanged in content** except for D1 (orange's own detected evidence). Every item in steering-chats §7.4 still waits for the user, whoever proposes it.
- **Agent and session text stays data.** Decision runs get it last, inside a per-run fence, as the judge does (`JudgePrompt`).
- **Subscription only.** Decision runs use the small tier at low effort, like `judge`.
- **Container mode only for D1.** In process mode (local development) detected commands are never put in force by orange.
- **Migrations** start at `V29`.
- **The repo is public.** Nothing host-specific goes into it.

## 4. Approaches

1. **Rules only.** Change the pure rule tables:
   - `PlanApproval` stops asking for size and risk;
   - `ProjectService` activates proposed projects;
   - the sweeper expires items.
   
   This is cheap and deterministic. But the planner's `ask_first` and a stuck task's question need judgement that rules cannot give, so those would still reach the user, and they are the items that matter most.
2. **A decision run for every item.** A short model run, like the judge, reads each new item with the project's facts and answers it or escalates it. This is uniform, but it pays a model run for things a rule settles exactly: a proposed project, an expired session item, evidence the trial proved. It also puts a model where a fact suffices.
3. **Rules for what is mechanical, a decision run for what needs judgement (chosen).**
   - Rules handle plans that need no judgement, detected evidence, proposed projects and expiry.
   - A `decide` run handles a plan whose planner asked first and a stuck task.
   - Both paths end in the same place: `AttentionService.resolve` with `by = 'orange'`, behind the critical-list check.

## 5. What changes, kind by kind

### 5.1 Plans (`plan_approval`)

`PlanApproval.decide` becomes, first match wins:
1. **No evidence in force:**
   - when the project has detected commands and no trial has run, the plan waits (state `planning`) for the trial (§5.2);
   - after the trial, re-decide;
   - when the plan carries the planner's own proposed commands, ask. Approving them is on the critical list.
2. **`plan-approval` is `always`:** ask, as today.
3. **`plan-approval` is `never`:** dispatch.
4. **The planner's `ask_first`:** queue a `decide` run (§6). It answers `approve`, a revision note, or `escalate`.
5. **Otherwise dispatch.** Size and risk no longer ask:
   - a risky task already gets a diff review under the `review` convention's default `risky`;
   - a plan larger than `ask-above-tasks` dispatches.

**Visibility.** A plan orange approved or dispatched has its tasks, its reason and "dispatched by orange" in the status, the brief and the plan's chat. Undo is `orange_cancel` on its tasks.

### 5.2 Evidence (`evidence_missing`), decision D1

When a project has no evidence in force and `EvidenceDetector` finds commands:
1. **The trial.** orange runs those commands once on the head of `origin/<base>` of the project's mirror. They run exactly as evidence runs: a clone under the run's directory, each command in a container of its own, the worker image, only the allowlisted environment.
2. **All pass:**
   - orange puts them in force as the project's `evidence` convention, authored `orange`;
   - it records that in the project's space as a decision;
   - it resolves any open `evidence_missing` item with "orange put in force: …, which passed on <base>@<sha>".
3. **Any fail, or the trial cannot run** (no mirror, no image, a command docker could not start):
   - nothing goes in force;
   - the `evidence_missing` item is filed, or updated, with the trial's failing command and the tail of its output;
   - it says what the user can do: set commands, or set `done` to `[committed]` or `[]`.
   - This is a real "needs you": without evidence nothing of the project integrates.
4. **Limits:**
   - only commands from `EvidenceDetector`'s fixed table qualify. They are orange's strings, never text from the repo or a model. The planner's proposed commands stay on the critical list;
   - only in container mode;
   - one trial per project per base head, retried when the base moves and only while nothing is in force;
   - a project where the user dropped an evidence convention gets no trial until the user sets one: dropping it is the user's choice.

**The critical list** (`CriticalActions` §7.4 item 2) gains one exception: orange's own trial-proven detected commands. A chat's `orange_accept` of the same proposal still needs a tap, because the chat run cannot prove the trial.

### 5.3 Stuck tasks (`task_needs_human`)

When a task goes `needs_human`:
1. **The first time for this task** (counter `tasks.auto_unstick`, cap `orange.inbox.unstick-max`, default 1), queue a `decide` run with:
   - the task;
   - its failure events and the last run's report;
   - its plan's request;
   - the project's goals, decisions, notes and conventions.
2. **The run answers one of:**
   - `reopen` with a note: the task reopens with the note, as the user's answer does today, authored `orange`;
   - `escalate` with a question.
3. **At or above `auto-decide-confidence`**, the reopen happens: the item is resolved by orange and the task goes back to `running`. Below it, or on `escalate`, the urgent item is filed as today, with orange's proposed answer.
4. **After the cap**, or when the reason is one orange cannot fix, the item goes to the user. Such reasons are a worktree that moved under orange, git trouble at integration, or `repo_unavailable`.
5. **A cancel is never orange's decision.**

**Undo.** The reopen is visible in the task's events. The user's cancel or reopen work as before.

### 5.4 Proposed projects (`project_proposed`): explicit tracking (D2 replaced, 2026-12-13)

D2 as answered on 2026-12-12 (every repo with a GitHub remote the user works in becomes an active project at once, filed and resolved by orange) is **replaced** by the user's decision of 2026-12-13: "I don't want it to be tracked automatically. Maybe let's make some simple action which I or claude can take in order for it to be tracked?"

- **A repo orange has not seen** becomes a `proposed` project, as before D2, but **quietly**: no attention item, GitHub remote or not (only critical things reach the user). A checkout on GitHub is linked to its repo. `orange_projects` lists proposed projects. A checkout of a repo already in a project joins it, as before.
- **A proposed project is muted like an archived one** (controller's ruling): its sessions are never judged and file nothing, and their work is never closed, so orange does not fetch the repo. The evidence ask and the session close refuse any project that is not active.
- **Tracking is one explicit action**, all through the usual activation path (`ProjectService.update` to `active`, so `ProjectActivated` follows and with it D1's evidence trial):
  - `orange_track {repo}` on `/mcp/steering`: `repo` is `owner/name`, a GitHub URL, or the path of a checkout orange knows. It activates that repo's project (whatever its status), creates one named after the repo when orange has none (once the mirror clones), and says so when the project is active already. It answers with the project and what happens next.
  - The plugin's `/orange:track [owner/name | URL]`, typed in any Claude Code session: with no argument Claude reads the checkout's `git remote get-url origin` and calls `orange_track` with it.
  - In a web chat, `orange_track` is on the critical list and typable: a typed "track owner/name" (or a URL or a path) acts without a tap and is audited with an undo that puts the project's status before back (archived when the track created it); otherwise it is a Confirm card that says the project's status now. The other ways to activate a project from a chat (`orange_project_update` to active, `orange_resolve` confirming a proposal) are on the list too (a Confirm card).
- **At start**, open `project_proposed` items from earlier versions stay open and answerable (`confirm`, `ignore`); a track resolves them.
- **Archiving** stays on the critical list (a tap).

### 5.5 Session items, decision D3

These are the user's own laptop sessions. orange can answer one only while its stop hook waits, and the judge already does that. What remains:
- **`session_question`, `session_waiting`, `session_loop`:**
  - stay as items and pushes, as today;
  - they resolve as `stale` when the session ends, moves on (as today), or sends no event for `orange.attention.stale-after` (12 h);
  - today the sweeper only stops escalating such a session. It never resolves its items, which is how the four-week item happened.
- **`session_idle`** ("finished and is idle") is no longer filed as an item:
  - the session's state and last message are already in the brief's facts;
  - the sweeper records it on the session (`waiting_reason = finished`, as today) and the brief lists it;
  - the existing open ones resolve as `moved_to_brief` on deploy.

### 5.6 Other kinds
- **`plan_failed`:** orange plans the request again once, with the failure as the note. A second failure files the item.
- **`brief_urgent`:** resolves as `superseded` when the next scheduled brief is written. The new brief says whether the thing still stands.
- **Every item resolved by a rule** gets `resolved_by = 'orange'` and a resolution that says why in one line.

## 6. The `decide` run

Its shape is the judge's: no tools but its MCP tool, an empty directory, facts first, agent text last in a per-run fence.
- **Kind:** `decide`. It attends what it decides about, never an item: a task through `runs.task_id`, a plan through `input.plan_id`. Migration `V29` adds it (and `evidence_trial`, §12.5) to `runs_kind_check`, and adds `auto_unstick` to `tasks`. The routing role is `decide`: small tier, low effort, 3 minutes.
- **Prompt (`DecidePrompt`):**
  - the item;
  - the project's facts (goals, milestones, decisions, notes, conventions in force);
  - for a plan, the request, its tasks and the planner's reason;
  - for a task, its intent, its failures and the last report;
  - fenced last, what agents wrote.
  
  The role prompt is `roles/decide.md`, in orange's voice. It says:
  - decide what the user would decide from the project's facts;
  - escalate when the facts do not settle it;
  - never escalate just to be safe.
- **Tool (`decide_item` on `/mcp/worker`):** `{verdict: answer|escalate, answer, confidence 0..1, rationale}`. Exactly one call; anything else is a failed run.
- **After (`InboxDecisions.after`, a post-run step):**
  1. `answer` at or above the project's `auto-decide-confidence` (a new convention, default 0.8) goes to `InboxDecisions.act`. It checks the answer against `CriticalActions` as a call by orange. A critical answer is never acted on: the item is filed with the answer as `proposed_answer`.
  2. Otherwise it resolves the item through `AttentionService.resolve(id, answer, "orange")`, which runs the existing resolvers (plan approve or note, task reopen).
  3. Below the threshold, or on `escalate`, the item is filed for the user, carrying orange's answer and its rationale.
  4. A failed run files the item as today.
- **Timing.** orange decides before it files: there is no item while it decides (§12.1).
  - The item is filed only when the run ends without acting, or after `orange.inbox.decide-grace` (5 min).
  - A paused scheduler files at once.
- **Spend:** at most one `decide` run per item, plus the cap per task.

## 7. Visibility and undo
- **The item.** Each item orange decided stays in the table with `resolved_by = 'orange'`, its answer and the rationale (a new column, `rationale`). `orange_attention status=resolved` and the item's chat show it.
- **The item's chat.** For orange's own items, orange posts a closing line in the chat: "orange decided: <answer>. Why: <rationale>." It also names the undo where one exists: cancel a plan's tasks, archive a project, set evidence.
- **The brief** gets a fact block, "orange decided since the last brief", with one line per decision. It is written by rule, never by the model.
- **The steering start context** gets one line: "orange decided N things since yesterday; orange_attention status=resolved lists them".

## 8. PR #45 follow-ups
1. **Redaction across chunks.** `ChatService` redacts a reply's streaming text per line. A secret split across two chunks can show for one chunk. The fix redacts the whole turn's text so far and sends the new safe suffix: the last secret-length worth of characters is held back until the next chunk or the end.
2. **A late message counts as typed.** A user message stored after the run started, but before the critical call, belongs to the turn. `TypedCommands` reads the turn's messages up to the moment of the call, not only those listed in the run's `input.turn`, and still only the user's own stored messages.
3. **Repo-shaped values.**
   - Without the word repo, repository or checkout, a bare `owner/name` is typable only when it names a repo orange already knows (`repos.key`) or a GitHub URL. Values like `docs/api` then need the Confirm tap.
   - An absolute path stays typable.

## 9. Testing
- **Pure tables:** `PlanApproval`, the new expiry rules (`SessionReactor.onSweep` or its successor) and `InboxDecisions` (critical answer never acted on; confidence threshold).
- **ITs:**
  - a plan with `ask_first` is approved by a `decide` run and dispatches;
  - one where the fake escalates reaches the inbox with the proposed answer;
  - a stuck task is reopened once by orange, then asks;
  - a detected `sh test.sh` passes its trial and goes in force, and a failing one files the item with the output;
  - a new repo with a GitHub remote stays proposed with no item, and `orange_track` activates it (§5.4, 2026-12-13);
  - a stale session's items resolve `stale` on sweep;
  - a decision answer that would approve planner-proposed evidence is filed, not acted on.
- **FakeClaude scenarios:** `[[fake:decide-answer]]`, `[[fake:decide-escalate]]`, `[[fake:decide-low]]`.
- **The minors:** a secret split across two chunks never appears in any SSE `chunk`; a message stored after the run started types its command; `docs/api` is not typable, while a known `owner/name` is.
- **Live on the VPS:**
  - after deploy, the 7 proposed projects stay proposed and their items stay open; the user tracks the ones they want (§5.4, 2026-12-13);
  - the trial puts `sh test.sh` in force on orange-sandbox (already in force: skipped) and fails on orange-ai (Docker needed: filed with the reason, until R5);
  - the old idle and stale session items are gone.

## 10. Decisions for the user (answered 2026-12-12: yes to D1, D2 and D3)
- **D1, orange's own evidence.** May orange put the commands it detected in force itself, once they pass on the base in a container? Recommended: yes. The commands come from orange's fixed table, not from the repo or a model, and the trial proves them. The planner's proposed commands stay a tap.
- **D2, proposed projects.** Should every repo with a GitHub remote that the user works in become an active project without asking? Recommended: yes, with archiving as a tap from a chat. The alternative is one item per new repo, as today. **Replaced on 2026-12-13 by the user: no automatic tracking and no item; an explicit track action instead (§5.4).**
- **D3, idle notes.** Should "finished and is idle" stop being an inbox item and become a line in the brief? Recommended: yes. Pushes for questions and permission prompts stay.

## 11. Left to the builder
- The exact prompt of `roles/decide.md`, and the confidence threshold's default within 0.7–0.9.
- Wording of brief lines and chat closing lines.
- Applying the new rules to the open items at deploy: a one-off sweep at start, idempotent.

## 12. Builder's questions, settled (my calls)
1. **No item while orange decides.** orange decides about the plan or the task first and files an item only if it does not act. The `attention` notification, pushes and dedupe keys are unchanged, and there is no new attention status.
   - **Plans:** a plan gets the status `deciding` (V29 widens the plans check and `idx_plans_open`). A restart's recovery files the ask for a plan left `deciding`; it does not fail it.
   - **Tasks:** a task stays `needs_human` while its `decide` run is queued or running. `TaskAttention` files the item when the run ends without acting. The `decide-grace` sweep files it if the run has not ended in time.
2. **A plan and the trial.**
   - A plan for a project with no evidence in force, where a trial could run, goes to `deciding` with the reason "waiting for the evidence trial".
   - The trial's end re-decides every plan of that project in `deciding`.
   - A trial that fails, cannot run or outlasts the evidence timeout makes the plan ask, as today ("no tests in force yet").
3. **Planner-proposed evidence is checked before a `decide` run is queued.** A plan carrying proposed commands, for a project with none in force, asks outright. `InboxDecisions.act` checks again as a second guard and files the item instead of acting.
4. **orange's decisions use a closed list of answers, not the chat entry point.**
   - The only answers `InboxDecisions.act` can act on are: a plan's `approve`, a plan's revision note, a task's reopen note.
   - Anything else (archive, drop, cancel, a convention) is unreachable from a `decide` run: it is filed for the user.
   - `CriticalActions` gains `forOrange(...)` for that closed list. Its only critical case is an approve that would put proposed evidence in force.
5. **The trial is a run of its own kind, `evidence_trial`.**
   - `EvidenceRunner` executes it on a verify slot.
   - It runs only when `orange.runner.isolation` is `container`.
   - V29 adds an `evidence_trials` table: project, repo, base head, commands, result, output tail, run. It holds the last head tried and is what the item and the decision note cite.
   - **Triggers:**
     - a project becoming active;
     - a plan for a project without evidence;
     - the attention sweep, when the base head moved since the last trial (only while nothing is in force and the user has not dropped evidence).
6. **Stuck tasks.**
   - `auto_unstick` counts over the task's life; a user's reopen does not reset it.
   - The item's dedupe key stays `task_needs_human:<task>:<moment>`, so each stuck episode files its own item.
7. **V29 also adds `attention_items.rationale`.**
   - `resolved_by` and `resolution` are free text today, and `orange`, `stale`, `moved_to_brief` and `superseded` need no constraint change.
   - `ChatInbox` posts its closing line for any resolver. The new line is "orange decided: …" when the resolver is `orange` and it has a rationale.
   - The one-off start sweep (idempotent) resolves the open `session_idle` items, leaves open proposals open and activates nothing (§5.4 as amended on 2026-12-13) and §5.5's staleness to old session items.
