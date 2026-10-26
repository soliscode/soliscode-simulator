---
name: gitlab-task
description: "The simulator's task workflow on GitLab issues — what a task is (issue #N = T-N), its workflow:: labels, filing, blocking, the acceptance checkboxes, the Outcome, and dependency reconciliation. Use when filing, starting, updating, blocking or closing a task, or when asked what to work on next or what a T-number is."
---

# GitLab task workflow

All work is tracked as issues in [`soliscode/soliscode-simulator`](https://gitlab.com/soliscode/soliscode-simulator/-/issues) (project ID `82914008`). The issues are the only record of what is planned, in flight, blocked or done. Reach GitLab with `glab` (`-R soliscode/soliscode-simulator`, or from the repository, where it is the default); the GitLab MCP server is not used here.

**Task identity:** issue #N is task `T-N`, padded to four digits (#73 is T-0073), and the title begins with the tag: `T-0073: <title>`. T-0001 to T-0084 were migrated on 2026-10-26 from the old board, which is in `docs/archive/` with their original front matter kept in a fenced block at the top of each issue.

## Status

| Status | Representation |
|--------|----------------|
| Planned | open + `workflow::planned` |
| In progress | open + `workflow::in-progress` |
| Blocked | open + `workflow::blocked` + a `**Blocked by:** #N` line at the top of the description + a *relates to* link to each blocker. All three, never a subset. |
| Done | closed, no `workflow::` label, every acceptance checkbox ticked, an Outcome paragraph at the end |

**Labels:** `feature::F-###` for each feature the task touches (`docs/design/features/NNN-*/`; an ADR number is not a feature number, so never guess one), and topical labels such as `claude` where they help. Swap a label with `glab issue update N --unlabel workflow::planned --label workflow::in-progress`; don't rewrite the whole set.

**What's next:** `glab issue list --label workflow::planned` (and `workflow::in-progress` for anything started).

## Filing a task

Filing writes to GitLab, so file only when the user asks for a task to be filed.

1. `glab issue create -t "<title>" -l "workflow::planned,feature::F-###" -d "<body>"`. The body: what and why, then `Acceptance criteria:` and a `- [ ]` list. Read the IID from the URL it prints.
2. Prefix the title: `glab issue update N -t "T-00NN: <title>"`.
3. If it is blocked, use `workflow::blocked`, put `**Blocked by:** #M` first in the body, and link it (`glab` has no link command): `glab api -X POST projects/82914008/issues/N/links -f target_project_id=82914008 -f target_issue_iid=M`.

## While working

- Decisions and findings worth keeping go as comments: `glab issue note N -m "..."`. Decisions that are the user's go to the user first (AskUserQuestion, recommended option first).
- Read a task with `glab issue view N --comments`.

## Finishing (done by the `commit-and-merge` skill)

- Tick every box with `scripts/issue_body.py tick N` (it changes only `[ ]` to `[x]`), and add the Outcome with `scripts/issue_body.py outcome N <file>`: what was built, what running it found, the gates and tests and their results, and where the logs are. Never tick a box whose work is not done.
- The squash commit on `main` says `Closes #N`, which closes the issue when pushed. Then remove the `workflow::` label: `glab issue update N --unlabel workflow::in-progress`.
- **Dependency reconciliation.** List `glab issue list --label workflow::blocked`. For each whose blockers are now all closed, swap to `workflow::planned` and annotate its line: `**Blocked by:** #M — cleared YYYY-MM-DD`.

## Ship the whole acceptance list

When the user says to execute a filed task, the deliverable is every acceptance checkbox in its body.

- Don't split it into sub-scopes, file follow-up or carryover tasks for listed work, call listed work "out of scope", or close the task with a box unticked.
- If the list looks too large for one session, say so **before starting**, and ask whether to split it into filed tasks, descope it, or attempt it all.
- A regression the work exposes is part of the task. The task doesn't close until it is fixed; the fix is not a new task.
