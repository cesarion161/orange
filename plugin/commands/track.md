---
description: Have orange track this repo (or the one you name) as an active project
argument-hint: "[owner/name | GitHub URL]"
allowed-tools: Bash(git remote get-url:*), Bash(git rev-parse:*), Bash(realpath:*), mcp__plugin_orange_orange-steering__orange_track
---

The user wants orange to track a repo: orange works only on repos the user tracks and never tracks one by itself.

Repo named by the user: "$ARGUMENTS"

1. If the user named a repo above (`owner/name` or a GitHub URL), use it as it is and go to step 4.
2. Otherwise use this session's checkout. Run `git remote get-url origin`. If it prints a URL, use it, but drop any
   `user:password@` or token part before the host (orange needs only the repo, never a credential).
3. If there is no `origin`, find the main checkout the way orange's reporter does: run
   `git rev-parse --path-format=absolute --git-common-dir`; if the last part of what it prints is `.git`, the main
   checkout is its parent directory, otherwise it is the printed path itself. Resolve that to its real path with
   `realpath <path>` and use it.
   If neither command works (this is not a git checkout), tell the user so and ask them for the repo's
   `owner/name`. Do not call `orange_track` then.
4. Call `orange_track` with `repo` set to that value, once.
5. Tell the user in one or two lines what orange answered: the project's name, whether it was created, activated
   or already tracked, and its `next` line. If orange answered with an error, say what it asks to correct; do not
   retry with a guessed value.

Do nothing else: no edits, no other tools.
