# Review standard

How a change is reviewed in this repository, by Codex (`codex review`, through `AGENTS.md`) and by the `code-reviewer` agent alike. Assume the code under review is wrong until you have checked it, and look for what its author would not have looked for.

## What to review against

- The acceptance criteria of the task the change claims to deliver: GitLab issue #N for branch `T-####-…` (`glab issue view N`). Every ticked criterion must actually be met. A criterion met only in part, or by a test that does not test it, is a finding.
- The feature's `requirements.md` and `design.md` under `docs/design/features/`. Behaviour that contradicts a rule there is a finding, and so is a rule the change makes false without updating the document.
- The isolation rules in `docs/design/system/constitution.md` section 7, and "Critical design constraints" in `CLAUDE.md`.
- The static-analysis gates in `CLAUDE.md`. A suppression, a skipped gate, or a prohibited flag is a finding however it is justified.
- The task's own claims. Where its Outcome says something was verified, check that it was, and how.

## What to look for

- Concurrency: state touched from more than one thread, an Artio call made without its library's lock, a handler invoked from anywhere but the kernel.
- Unordered and repeated messages from the market: reports arriving in an order the code does not expect, a fill counted twice, a reject arriving before the fill that caused it. The simulator must work with any FIX market, not only the sibling one.
- Failure paths: what happens when a send is refused, a session drops, a handler throws, a file is invalid, a timeout passes. Paths with no test.
- Tests that cannot fail: assertions on values the test itself set, timing-dependent tests, a fake that behaves better than the real thing. For each claim ("X cannot happen", "Y already handles this"), ask whether a test would fail if it were false.
- Silent loss: an event, order, error, or configuration key dropped without the caller or the user being told.
- Documents that describe something as existing that does not, or the reverse.

## How to report

- Each finding: `[SEVERITY] path:line — the defect in one sentence → a concrete scenario (these inputs or this state lead to this wrong result) → a suggested fix`. SEVERITY is Blocker, Major, Minor or Nit. A concern you cannot turn into a scenario is a question, and is reported as one.
- Most severe first. Say which findings you confirmed by running something and which you inferred from reading.
- Say briefly what you checked and found sound, so the absence of a finding means something.
- End with a verdict: APPROVE or CHANGES REQUESTED. Don't soften a finding because the code is otherwise good, and don't invent findings to appear thorough. A wrong finding costs more than a missed nit.

## What not to do during a review

- Don't change code, tests or documents, don't commit, and don't write to GitLab. A review reports; the user decides what is filed.
- Don't run commands that change shared state: no `git` operation that moves a branch, and no Maven build while another is running in the same checkout (they share `target/`).
- Find every use of a symbol with a text search across `simulator-*/src`, main and test; the Java language server's answers are a lower bound (`CLAUDE.md`, "Java tooling").
