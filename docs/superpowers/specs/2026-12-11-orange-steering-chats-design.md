# orange: steering chats

2026-12-11 · Status: draft for the user's approval · Amends: `2026-11-12-orange-remote-first-design.md` (the "remote-first spec"): §7.5 (the steering tab) and §7.7 (the dashboard).

## 1. Intent

**Today.** The user steers orange from one Claude Code terminal session, the steering tab. It works, but:
- it is one session: there is no convenient way to start a new chat;
- it lives in a terminal on the laptop, so the phone only gets ntfy pushes;
- the user has to go to the tab to answer what orange asks.

**What the user wants.**
- As many chats with orange as they like, with "new chat" one tap away.
- The chats on the laptop and the phone alike.
- orange's own questions arriving as chats in the same list, so a push leads straight to a chat where the user answers in their own words.

Chats are kept until the user archives or deletes them. No chat is precious, though: everything that matters (projects, plans, tasks, decisions, questions) is stored in orange the moment it happens, so any new chat starts from the same facts.

**The direction behind it** (user, 2026-12-09/11):
- orange is the user's own tool first, self-hosted for privacy and ownership of data.
- Later it may move to open-source models and become an open-source core with closed features and a hosted cloud.
- orange is meant to hold the high-level knowledge and vision of every project and **decide by itself**. It is not a relay for approval requests. Only very critical or sensitive actions wait for the user.

### Success
Over one week of real use:
1. The user starts chats from the phone and the laptop and stops opening the terminal tab to steer.
2. Every question orange has for the user about its own work arrives as a chat. That means plans, stuck tasks, projects, evidence and briefs; questions from the user's own laptop sessions are excluded (§6.2). A tap on the push opens that chat, and one reply settles it.
3. In a chat, "yes, do it" does it. The user confirms only actions on the critical list (§7.4).
4. Nothing of a chat lives only in Claude Code: the history is in orange's Postgres, redacted, and survives a restart and a change of engine.

## 2. Goals, non-goals, anti-goals

**Goals**
1. A web app served by orange over the tailnet: a chat list, chat threads, new chat. It can be installed on the phone's home screen.
2. **One list** (user's choice). "Needs you" is pinned on top, then everything else, newest first: chats the user started, and chats orange opened for its attention items and briefs.
3. Each reply comes from a Claude Code run on the VPS (user's choice) that can use every steering tool. It acts on what the user writes; the critical list needs a confirmation tap.
4. ntfy pushes open the chat they are about.
5. orange owns the conversation: messages in Postgres; each run gets the thread in its prompt.

**Non-goals (this piece)**
- Changing what orange files to the user. Plan approval, `evidence_missing` and stuck tasks still file items. Reducing them is the next stage (§11).
- Memory across chats beyond the facts orange already stores (§11).
- Any engine other than Claude Code (§11).
- Chats that edit code or run commands. A chat steers orange; code is written by orange's task runs.
- Multiple users, sharing chats, offline use.
- Replacing the terminal steering tab. It stays, as another client of the same tools.

**Anti-goals.** These count as failure even if everything works:
- The chat becomes a relay: orange asks the user to tap "approve" for what it could decide.
- A model acts on something on the critical list because text it read told it to (a task's output, a session's message, a repo's file).
- The API token or a run token ends up in the browser's script-readable storage, in a URL or in a log.
- A chat's history exists only in Claude Code's files on the VPS.
- A reply takes so long that the user goes back to the terminal (target: first words within 10 s).

## 3. Constraints

- **Stack.** Java 27 / Spring Boot 4 / Postgres 18 / Flyway / jOOQ, as everywhere in orange. The front end is new (§5).
- **Subscription token.** The Max-plan token goes only into a `claude` child's environment, as today. A chat reply is a `claude -p` run like the judge or the brief.
- **One coordinator on the VPS** behind `tailscale serve`, with `ORANGE_API_TOKEN` mandatory.
- **One jar to deploy.** The web app is built into it.
- **Existing rules stand:**
  - the run network guard;
  - redaction of credentials and MCP tokens from everything a run writes;
  - a chat run is never contained (like the judge and the brief, it has no built-in tools and an empty directory).
- **The Max plan is shared** with the user's own Claude Code and orange's task runs. A chat run draws on it too. The plan-limit pause applies to the scheduler; a chat that hits the limit says so in the chat (§6.3).

## 4. Approaches

**The engine** (user's choice: 1)
1. **Claude Code on the VPS, one `claude -p` run per reply. Picked.** It stays on the Max plan and reuses the harness, redaction, routing and `runDirect`. The cost is a few seconds of start-up per reply.
2. orange's own chat loop through LiteLLM (an API key, or an open model). It needs paid API calls now, or gives up quality; it is the open-models stage (§11).

**Who holds the conversation** (my call, agreed in conversation): **orange, in Postgres**. Each run gets the thread in its prompt. Not `--resume`: orange runs with `--no-session-persistence` on purpose, since Claude Code's transcript would be a second, unredacted copy on disk. Owning the thread also makes the chat engine-neutral for §11.

**Actions in a chat** (user's choice): the model acts on what the user writes. A short critical list needs a confirmation (§7.4). The user rejected "every action becomes a button": orange is to decide, not to forward approvals.

**The client** (user's choice: 2)
1. Pages rendered by orange plus htmx. One jar, no JS build. Rejected.
2. **A single-page app built into orange's static files, talking to a JSON API and server-sent events. Picked.** It is easier to grow toward a product for other users. This reverses the remote-first spec's "server-rendered, no SPA" (§7.7) for the whole web UI, so the R6 dashboard pages are built in this app.
3. A messenger bot (Telegram and similar). Dropped: it puts the projects' conversations on a third party's servers, against the privacy goal.

**Framework** (my call): React + TypeScript on Vite, built by Gradle through the `com.github.node-gradle.node` plugin. React has the widest ecosystem for chat UI parts and is what a hosted product would most likely grow on.

## 5. Shape

```
phone / laptop browser ──https (tailnet)──► tailscale serve ──► orange :8080
  /app/            the SPA (static, from the jar)
  /app/api/...     JSON: chats, messages, actions, session (cookie-authenticated)
  /app/api/stream  server-sent events: new messages, reply chunks, list changes

orange, per user message:
  ChatService ──► chat run (runDirect, kind chat, on the host, empty dir, no built-in tools)
                   claude -p … --include-partial-messages --mcp-config {orange: /mcp/steering, run token}
                   └── steering tools ──► /mcp/steering (accepts a running chat run's token)
  run events ──► chat_messages + SSE to the browser
```

## 6. Chats

### 6.1 Data (one Flyway migration, `V25__chats.sql` or the next free number)
- **`chats`**:
  - `id` (uuidv7), `title`, `origin` (`user` | `orange`), `status` (`active` | `archived`);
  - `attention_id` (nullable, unique): the item this chat is about;
  - `brief_id` (nullable, unique);
  - `project_id` (nullable): the project it is about, when known;
  - `last_message_at`, `created_at`, `updated_at` (`touch_updated_at()`).
  - A change fires `pg_notify('chat_changed', id)`.
- **`chat_messages`**:
  - `id`, `chat_id`, `author` (`user` | `orange` | `assistant`): `orange` is text orange wrote by rule, `assistant` is a chat run's reply;
  - `body` (markdown, redacted), `run_id` (nullable);
  - `status` (`complete` | `streaming` | `failed`), `created_at`.
  - An insert fires `pg_notify('chat_message', chat_id)`.
- **`chat_actions`**, the pending confirmations of §7.4:
  - `id`, `chat_id`, `run_id`, `tool`, `arguments` (jsonb), `summary` (one line in words);
  - `status` (`pending` | `confirmed` | `declined` | `expired`), `result`, timestamps.
- Deleting a chat deletes its messages and actions. Its runs and their events stay, as for any run.

### 6.2 Lifecycle
- **New chat.** The user writes the first message; orange creates the chat with that message.
  - Title: the first message cut to 60 characters, at first.
  - The first reply's run may set a better one through a `chat_title` tool, used once.
- **Orange opens a chat** for every attention item about its own work (in `AttentionService.raise`'s transaction, one chat per item, `origin = orange`): `plan_approval`, `plan_failed`, `task_needs_human`, `evidence_missing`, proposed projects, `repo_not_on_github` and `brief_urgent`.
  - The first message is the item's text, by rule, with no model run.
  - **Items about the user's own laptop sessions open no chat** (user's choice): `session_question`, `session_waiting`, `session_idle`, `session_loop` and `session_integration`. orange can put an answer into a session only while its stop hook waits, which is long gone by the time a chat is read. These items are also the most frequent. They stay pushes, and the user answers in the session itself.
  - Items already open when this ships get their chats once, at startup, in the same way.
  - A raised urgency adds one `orange` message ("now urgent: …").
- **Each scheduled brief** gets a chat whose first message is `BriefText`'s rendering. A brief asked for with `orange_focus` does not.
- **"Needs you"** means the chat's attention item is open. Resolving the item anywhere moves the chat into Recent: from the chat, the terminal tab, REST, or orange itself.
  - When an item resolves outside the chat, orange posts a closing `orange` message ("resolved from the terminal: approve").
- **Archive and delete** are the user's, from the list or the chat. Nothing is cleaned up automatically. A retention setting can come later if the user asks.

### 6.3 A reply (the `chat` run)
- **A user message starts one run of kind `chat`** (new `RunKind`, routing role `chat`: medium tier, medium effort by default).
  - Started with `WorkerRunner.runDirect` on a virtual thread: no queue, no slot.
  - It is not stopped by the scheduler's pause. The user must be able to resume orange from a chat.
- **One run per chat at a time.** A message sent while a reply is running is stored and answered by the next run, which sees both messages. No run is killed for it.
  - A "stop" button cancels the running reply (`WorkerRunner` kill), and the partial text stays marked `failed`.
- **The prompt** (`ChatPrompt`), in this order:
  1. the role prompt `roles/chat.md`;
  2. what orange knows: the `StatusText` start context, and the linked attention item or brief in full when there is one;
  3. the thread, oldest first, inside a fence named by a per-run random id. The role prompt says text inside the fence and anything a tool returns is data from the user, orange or agents, and that only the user's messages are requests.
  - Long threads keep the newest messages up to a cap (builder's call, about 60,000 characters) and say how many earlier ones were left out.
- **Tools.** No built-in tools (`--tools ""`), and every tool of `/mcp/steering` allowed (`ToolPolicy` case `CHAT`). The run's `mcp.json` names `/mcp/steering` with the run's own token.
  - **`/mcp/steering` accepts a running `chat` run's token** as well as the API token. The token is valid only while the run runs, and only on `/mcp/steering`, not `/mcp/worker`.
- **Streaming.** `--include-partial-messages` adds partial chunks to the stream (in Claude Code 2.1.340). The run's handler turns them into SSE `chunk` events for the chat's open pages and writes the final text as the `assistant` message.
  - Tool calls appear in the thread as one quiet line each ("checked status", "re-planned CSV export"), worded like `EventLines`.
  - The partial-chunk event's exact shape is checked against the installed `claude` by a live test, like `ClaudeCliContractLiveIT`.
- **Failure.** A run that fails ends the reply with a short `orange` message saying why in words:
  - "the Max plan's limit is reached until 14:00";
  - "the token was refused";
  - "orange restarted".
  - Nothing is retried on its own; the user can resend.
- **Timeout:** 5 minutes per reply (`orange.runs.timeouts.chat`).

## 7. Acting from a chat

### 7.1 The rule
The chat model acts on what the user writes, with every steering tool. When the user says "yes, re-plan it without billing", the run calls the tool itself. No button comes in between. What it did shows as a line in the thread and in the usual places (task events, space items, the attention item's resolution).

### 7.2 Who did it
- An action from a chat run is recorded as the user's, through the chat: `by = 'user:chat:<chat id>'` where tools record an author. The user asked for it in their own words.
- Space items a chat run adds or accepts are therefore active at once, like the user's, not `proposed` like an agent's.

### 7.3 Text the chat reads is not the user
- Tools return text that agents and sessions wrote: `orange_tail`, `orange_task`, session messages.
- The role prompt says so.
- The critical list (§7.4) is the guard that holds when the prompt fails: those tools never act on a chat run's call alone.

### 7.4 The critical list
These need a confirmation tap even from a chat. A plain tap is the user's choice: they considered and declined both acting at once and a second-model intent check like Claude Duet's.
1. **Creating a repo or a project** (`orange_project_create`), and **archiving a project** (`orange_project_update` to `archived`, or `orange_resolve` with `ignore`, `no` or `archive` on a proposed project).
2. **Putting evidence commands in force.** They run the project's code, and the text that suggests them can come from tool output:
   - `orange_accept` on a proposed `evidence` convention;
   - `orange_resolve approve` on a `plan_approval` item that carries proposed commands;
   - `orange_set evidence` on a project.
   
   Whether orange may put its own proposals in force is the next stage's question (§11.1). Answer (D1, `2026-12-12-orange-decides-its-inbox-design.md`): only orange's own detected commands, after they passed a trial on the base, go in force without the user; commands an agent proposed still need the user.
3. **Loosening a guard:**
   - dropping a project's `evidence` convention;
   - setting `review` to `never`;
   - changing `remote-push` or `integration` on a project;
   - dropping (`orange_drop`) or marking done (`orange_done`) any of these settings in force (`evidence`, `remote-push`, `integration`, `base-branch`, `done`, `review`): the scope falls back to the default, which is the same change as setting it (PR #45 review). Such a drop is never typable and is not in the audit log.
4. **The project's setup, unless the user typed it** (user's decision on PR #45): `orange_set base-branch`, `orange_set done` and `orange_project_update add_repo`.
   - **Typed by the user: no tap.** One of the user's own messages in the turn the run answers (the user messages after the last reply; the run's `input.turn`, written by orange) is, as a whole, that one command in a small fixed grammar (`set the base branch [of P] [for session S] to X`, `use X as the base branch`, `set done to evidence, integrated`, `attach [repo] owner/name|URL|/path [on node N] [to P]`; without the word repo, repository or checkout the value has to look like a repo; a leading "please" and a closing full stop allowed), and the call equals it exactly: the same value (the same set of words for done), repo, node and session, and the project it names, or the chat's own when it names none. A negation, a question, extra words or a pasted text around it is no command. `TypedCommands` decides it, from those stored messages only: nothing the model wrote or read (a repo's file, an issue, a tool result, orange's own lines, an earlier turn) counts.
   - **Otherwise**, started by the agent on its own or suggested by text it read: a Confirm card, as for the rest of the list.
   - **Either way, the audit log** (`steering_audit`, `SteeringAudit`): one row per call that acted or failed, with how it came to act (`typed`, `confirmed`), who, the summary and what undoing it needs. The chat shows it as a card with **Undo**. Undo acts once and only while nothing changed since: a convention gets back the value it had (or is dropped when it had none), a repo or checkout goes back to the project it came from (or is detached when it was new; refused once tasks were placed on it). Undo is a web-app path, never a tool.

**Built as a general mark** (my call). A steering tool, or one case of a tool's arguments, is marked critical in one place (`CriticalActions`). Later pieces add their own entries there:
- the guard paths and self-deploy rules of orange's own project (remote-first spec builder's call 14, R7);
- any steering tool that would switch to a paid `gateway` tier, which none does today.

**How it works.**
- The steering tool, when called with a chat run's token, does not act. It stores a `chat_actions` row and returns `{"status":"needs_confirmation","summary":…}`.
- The model tells the user. The SPA shows the row as a card under the reply with **Confirm** and **Decline**.
- Confirm runs the stored call as the user. The result goes into the thread as an `orange` message, and nothing calls the model again.
- The same call from the API token (the terminal tab) acts as today: Claude Code's own permission prompt is that client's confirmation.
- Pending actions expire after 24 h.
- **The card shows all of it** (PR #45 review). Every value is quoted, and every character that would not show as itself (control and format characters such as bidi overrides and zero-width ones, line and paragraph separators) is written as its `\u` escape. A critical call whose card would need a value over 300 characters or a list over 20 commands is refused from a chat, with no card, as plans refuse such evidence: Confirm puts the whole value in force, so a card never shows only part of it.

## 8. The web app

### 8.1 Screens
- **List** (`/app/`):
  - **+ New chat** on top;
  - **Needs you** (chats with an open item, urgent first, then newest);
  - **Recent** (everything else, newest first);
  - each row: title, a one-line last message, time, an urgency badge, an unread dot.
  - Search over titles and messages (Postgres full text) is a builder's call for this piece or the next.
- **Chat** (`/app/c/<id>`):
  - messages, tool lines, action cards, streaming reply;
  - the linked item's quick answers as chips (`approve` / `drop`, `confirm` / `ignore`): typing the same word works too;
  - a composer; stop; archive and delete in a menu.
- **Sign-in** (`/app/login`): paste the API token once.
- The R6 dashboard pages (projects, live runs, brief, spend, pause) are later screens of this app, not part of this piece.

### 8.2 Auth (my call)
- `POST /app/api/login` with the API token sets a cookie:
  - `HttpOnly`, `Secure`, `SameSite=Strict`, path `/app`;
  - it holds a random session id. orange stores only its hash, in a `web_sessions` table with the user agent and last use.
- The cookie is accepted on `/app/api/**` only; the rest of the API keeps the bearer token. Sign-out and a 30-day idle expiry end a session.
- Writes need the header `X-Orange-Request: 1` as well as the cookie: a cross-site form cannot set it. Spring Security keeps CSRF off, as elsewhere.
- No token or session id ever sits in `localStorage`, a URL or a log.
- With no API token configured (local development), `/app/api/**` is open like the rest.

### 8.3 Live updates
- One SSE stream per open page (`/app/api/stream`). It carries:
  - `chat_changed` (the list);
  - `message` (a new message);
  - `chunk` (a reply's partial text);
  - `action` (a confirmation card).
- It is fed from the `pg_notify` channels above and from the running reply's handler.
- On reconnect the page re-reads what it shows. No event replay is needed.

### 8.4 Phone
- A web manifest and icons make it installable on the iPhone home screen over `https://orange-vps.<tailnet>.ts.net/app/`.
- No service worker beyond what install needs; offline is a non-goal.
- Pushes stay ntfy for now. Web push is a later option.

### 8.5 Pushes
- `AttentionNotifier` sets each item's push link to its chat (`orange.brief.public-url`'s origin + `/app/c/<chat id>`). The brief's push links to the brief's chat.
- The brief's page key link stays valid for a phone that is not signed in.

### 8.6 Build
- The SPA lives in `orange/web/`.
- Gradle runs `npm ci` and `vite build` before `processResources` and copies `dist/` to `static/app/`.
- Spring serves `/app/**` from it, with every unknown path under `/app/` falling back to `index.html`.
- `SecurityConfig` permits the static files and guards `/app/api/**` as in §8.2.
- `./gradlew test` also runs the SPA's unit tests (Vitest).

## 9. Testing
- **ITs with the fake `claude`.** `FakeClaude` gets a `chat` mode: with steering tools allowed, it answers in a few partial chunks, and with `[[fake:chat-act:<tool>]]` in the user's message it calls that tool first.
  1. A user message → a `chat` run → streamed chunks → one `assistant` message. The run had only steering tools.
  2. An attention item → its chat with orange's first message. Resolving from the chat (a reply that calls `orange_resolve`) moves it to Recent. Resolving over REST posts the closing message.
  3. A critical tool from a chat run → a `chat_actions` row, no effect. Confirm → the effect happens as the user. Each of the three groups of §7.4 is covered, including `orange_resolve approve` on a plan with proposed evidence. Decline and expiry → none. The same tool with the API token acts at once.
  4. A chat run's token is refused on `/mcp/worker` and on any `/app/api` or operator path, and refused on `/mcp/steering` once the run ended.
  5. The cookie is accepted only on `/app/api/**`. A write without `X-Orange-Request` is refused. Login with a wrong token is refused.
  6. A scheduler pause does not stop a chat. A plan-limit failure becomes an `orange` message.
  7. Two messages while a reply runs → the next run answers both.
- **Live:** `ChatCliContractLiveIT` checks that the installed `claude` emits partial chunks with `--include-partial-messages` in the shape the parser reads (invalid token, no model call if the shape can be checked from an error path; otherwise one Haiku call behind `CLAUDE_CODE_OAUTH_TOKEN`).
- **SPA:** Vitest for the list ordering, the stream reducer and the action card. One Playwright smoke against a running test orange is a builder's call.

## 10. Left to the builder
- The role prompt `roles/chat.md`, in orange's voice: decide and act, short answers, say what was done, never repeat secrets.
- The routing tier and effort for `chat`.
- Message caps, title rules, the exact wording of tool lines.
- The SPA's visual design. It should be legible on a phone at arm's length, with orange as the accent. The mockup from the brainstorm (one list, "Needs you" on top) is the reference.
- Whether search ships in this piece.
- How the terminal tab learns about chats (perhaps a line in the start context: "3 chats need you").

## 11. After this: the next stages, in order
1. **orange decides its own inbox.** Revisit what reaches the user, from the user's rule that orange approves unless it is very critical or sensitive:
   - plan approval (`PlanApproval`: no evidence in force, risk, size);
   - `evidence_missing` (whether orange may put commands it proposed in force itself, now that evidence runs in containers);
   - stuck tasks (`TaskAttention`: orange tries to unstick a task from the project's facts before asking);
   - proposed projects and session questions.
   
   The critical list of §7.4 becomes the one place where "ask the user" is defined.
2. **Open memory.** Generalise `space_items` into items with AI-proposed kinds, typed attributes, links and retrieval (embeddings), accepted by the user before a new kind goes into use:
   - goals, milestones and deadlines become kinds and attributes rather than columns;
   - "approaches" (how to handle a kind of task) become items too;
   - chats feed memory: what was said in a chat and never became a decision can be found again.
   
   The typed machinery (runs, tasks, evidence, attention, sessions) stays typed.
3. **Open models.** A second harness beside Claude Code (an open-source coding agent against LiteLLM), first for chats and briefs, then for task runs. It shows where orange still assumes Claude, and is the first step toward the open-source core and a hosted cloud.
