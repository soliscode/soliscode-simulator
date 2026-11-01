---
name: gitlab-task
description: "The simulator's task workflow on GitLab issues — what a task is (issue #N = T-N), its workflow:: labels, filing, blocking, the acceptance checkboxes, the Outcome, child tasks, and dependency reconciliation. Use when filing, starting, updating, blocking or closing a task, or when asked what to work on next or what a T-number is."
---

# GitLab task workflow

All work is tracked as issues, and child tasks under them, in [`soliscode/soliscode-simulator`](https://gitlab.com/soliscode/soliscode-simulator/-/issues) (project ID `82914008`). The issues are the only record of what is planned, in flight, blocked or done. Reach GitLab with `glab` (`-R soliscode/soliscode-simulator`, or from the repository, where it is the default); the GitLab MCP server is not used here.

**Task identity:** issue #N is task `T-N`, padded to four digits (#73 is T-0073), and the title begins with the tag: `T-0073: <title>`. T-0001 to T-0084 were migrated on 2026-10-26 from the old board, which is in `docs/archive/` with their original front matter kept in a fenced block at the top of each issue.

## Status

| Status | Representation |
|--------|----------------|
| Planned | open + `workflow::planned` |
| In progress | open + `workflow::in-progress` |
| Blocked | open + `workflow::blocked` + a `**Blocked by:** #N` line at the top of the description + a *relates to* link to each blocker. All three, never a subset. |
| Done | closed, no `workflow::` label, every acceptance checkbox ticked, an Outcome paragraph at the end |

**Labels:** `feature::F-###` for each feature the task touches (`docs/design/features/NNN-*/`; an ADR number is not a feature number, so never guess one), and topical labels such as `claude` where they help. The label picker also shows the `soliscode` group's labels, which the market's issues use (`component:C-*`, topical labels such as `artio`, and `feature::F-011` and up): never put those on a simulator issue, and never delete them, since deleting one deletes it for the market too (decided with the user, 2026-10-26). `feature::F-003` and `feature::F-006` are group labels as well, shared by name with the market's own F-003 and F-006, so filter them by project (`glab issue list --label feature::F-003` in this repository), never across the group. Swap a label with `glab issue update N --unlabel workflow::planned --label workflow::in-progress`; don't rewrite the whole set.

**What's next:** `glab issue list --label workflow::planned` (and `workflow::in-progress` for anything started).

## Filing a task

Filing writes to GitLab, so file only when the user asks for a task to be filed (except child tasks for a task's own steps; see Child tasks).

1. `glab issue create -t "<title>" -l "workflow::planned,feature::F-###" -d "<body>"`. The body: what and why, then `Acceptance criteria:` and a `- [ ]` list. Read the IID from the URL it prints.
2. Prefix the title: `glab issue update N -t "T-NNNN: <title>"`, the IID padded to four digits.
3. If it is blocked, use `workflow::blocked`, put `**Blocked by:** #M` first in the body, and link it (`glab` has no link command): `glab api -X POST projects/82914008/issues/N/links -f target_project_id=82914008 -f target_issue_iid=M`.

## Child tasks

A step of a task worth tracking on its own (a review round, a decision, a run to redo) is a GitLab **Task** work item under the task's issue, not a list in a comment or a document. Work on a task may file child tasks under it for its own steps without asking (decided with the user on 2026-11-01); a new task, or anything in another project, still waits for the user's ask. Tasks share the project's IID sequence with issues, so child #N is `T-N` too: title it `T-NNNN: <title>` (#115 is T-0115), give it a `workflow::` label and the `feature::` labels of what it touches (usually the parent's), and write its body as a task's (`Acceptance criteria:` and a `- [ ]` list), with `Part of #<parent>.` first. `glab issue create` cannot make a Task, so use GraphQL. The ids are the Task type, `gid://gitlab/WorkItems::Type/5`, and the parent's `gid://gitlab/WorkItem/<id>`, which `workItems(iids:["<parent>"]){nodes{id}}` on the project returns:

```bash
glab api graphql -f query='mutation($t:String!,$d:String!){ workItemCreate(input:{namespacePath:"soliscode/soliscode-simulator", title:$t,
  workItemTypeId:"gid://gitlab/WorkItems::Type/5", descriptionWidget:{description:$d},
  hierarchyWidget:{parentId:"gid://gitlab/WorkItem/<id>"}}){ workItem{ iid } errors } }' -f t="<title>" -f d="<body>"
```

Then `glab issue update N -t ... -l ...`, `glab issue view N` and `scripts/issue_body.py` work on it as on an issue. `glab issue view` does not show a task's children; list them, with their state:

```bash
glab api graphql -f query='{ project(fullPath:"soliscode/soliscode-simulator"){ workItems(iids:["<parent>"]){ nodes{ widgets{
  ... on WorkItemWidgetHierarchy{ children{ nodes{ iid state title } } } } } } } }'
```

A child task is worked on its parent's branch, never one of its own, and finished with its parent (see Finishing).

## While working

- Decisions and findings worth keeping go as comments: `glab issue note N -m "..."`. Decisions that are the user's go to the user first (AskUserQuestion, recommended option first).
- Read a task with `glab issue view N --comments`.

## Finishing (done by the `commit-and-merge` skill)

- Tick every box with `scripts/issue_body.py tick N` (it changes only `[ ]` to `[x]`), and add the Outcome with `scripts/issue_body.py outcome N <file>`: what was built, what running it found, the gates and tests and their results, and where the logs are. Never tick a box whose work is not done.
- **Child tasks** are finished with their parent, in the same `commit-and-merge`: list them (above); each open child has every box ticked and its Outcome, or the parent is not ready; the squash commit carries a `Closes #M` for each, beside the parent's.
- The squash commit on `main` says `Closes #N`, which closes the issue when pushed. Then remove the `workflow::` label from it and each child, whichever it has: `glab issue update N --unlabel workflow::planned,workflow::in-progress`.
- **Dependency reconciliation.** List `glab issue list --label workflow::blocked`. For each whose blockers are now all closed, swap to `workflow::planned` and annotate its line: `**Blocked by:** #M — cleared YYYY-MM-DD`.

## Ship the whole acceptance list

When the user says to execute a filed task, the deliverable is every acceptance checkbox in its body.

- Don't split it into sub-scopes, file follow-up or carryover tasks for listed work, call listed work "out of scope", or close the task with a box unticked.
- If the list looks too large for one session, say so **before starting**, and ask whether to split it into filed tasks, descope it, or attempt it all.
- A regression the work exposes is part of the task. The task doesn't close until it is fixed; the fix is not a new task.
