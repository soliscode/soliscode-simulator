---
name: codex-review
description: Review the current task branch against main with Codex (codex review), or with the code-reviewer agent when Codex is unavailable, to one standard (.claude/review-standard.md); verify each finding and report. Use when the user asks for a review of the branch, or before "commit and merge" when the user wants one.
argument-hint: "[base branch, default main]"
---

# Review the current branch

Codex and the `code-reviewer` agent hold the same standard: `.claude/review-standard.md`, which Codex reaches through `AGENTS.md`.

1. **Commit first** if the user has said to; Codex reviews committed changes against the base. Otherwise review uncommitted work with `--uncommitted` in place of `--base`.
2. **Run Codex in the background** (a review takes 4 to 15 minutes; wait for the notification, don't poll):

   ```bash
   codex review --base main "Review to the standard in .claude/review-standard.md." \
     > "<scratchpad>/codex-review-<branch>.md" 2> "<scratchpad>/codex-review-<branch>.log"
   ```

   Standard output holds the review; standard error is the transcript, needed only if the run failed. Never add `--dangerously-bypass-approvals-and-sandbox` or a sandbox override: a review needs read access only, and for that reason the project settings pre-approve no `codex` command.
3. **If Codex fails** (not installed, not logged in, quota, crash), run the `code-reviewer` agent on the branch instead and say that Codex was unavailable and why.
4. **Verify every finding** against the code before acting; a reviewer can be wrong. Fix it (with the user's go-ahead where the fix goes beyond the task), or answer it with the evidence: the line or the measurement that disproves it. Re-run the affected gates.
5. **Report** to the user: the reviewer (Codex version and model from the transcript's header, or the agent), each finding with its resolution, and the verdict. Post it to the task's issue (`glab issue note N`) only if the user asks.
