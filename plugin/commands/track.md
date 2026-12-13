---
description: Have orange track this repo (or the one you name) as an active project
argument-hint: "[owner/name | GitHub URL]"
allowed-tools: Bash(git remote get-url:*), Bash(git rev-parse:*), mcp__plugin_orange_orange-steering__orange_track
---

The user wants orange to track a repo: orange works only on repos the user tracks and never tracks one by itself.

Repo named by the user: "$ARGUMENTS"

1. If the user named a repo above (`owner/name` or a GitHub URL), use it as it is.
2. Otherwise use this session's checkout: run `git remote get-url origin` and use the URL it prints. If there is no
   `origin` (or no git repo here), run `git rev-parse --path-format=absolute --git-common-dir` and use its parent
   directory, the main checkout's path, which orange knows from this session.
3. Call `orange_track` with `repo` set to that value, once.
4. Tell the user in one or two lines what orange answered: the project's name, whether it was created, activated
   or already tracked, and its `next` line. If orange answered with an error, say what it asks to correct; do not
   retry with a guessed value.

Do nothing else: no edits, no other tools.
