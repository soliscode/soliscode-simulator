---
name: gates
description: Run the build and quality gates for what the current branch changed — the install gate (soliscode-parent's enforcer, Checkstyle, licences, ErrorProne/NullAway, Javadoc) with its ErrorProne count, the touched modules' tests (which run the architecture rules and coverage too), and the full verify with integration and browser tests — one Maven build at a time, and report green or the failures. Use before saying a task is done or before "commit and merge".
argument-hint: "[install | verify | <module>…]"
---

# Run the gates

Every gate soliscode-parent brings (the enforcer, Checkstyle, licences, ErrorProne and NullAway, the architecture rules, Javadoc, coverage) is a gate, not an advisory: a finding is a failure, like a compile error. Never pass `-Dcheckstyle.skip`, `-Derrorprone.severity=WARN`, `-Dmaven.test.skip` (`-DskipTests` is fine) or `-P '!<a parent profile>'`, and add no per-file suppression or production `@SuppressWarnings`, unless the user approves it in this session. If a gate fires on code the branch did not touch, stop and tell the user which gate, file and count, and offer: (a) fix in line, (b) file a clean-up task (recommended), (c) a narrow suppression paired with a filed task to remove it.

**Never run two Maven builds at once.** They share `target/` directories and `~/.m2`. Run each in the background with output to a log (`runs/<task>/` or the scratchpad) and wait for the notification.

1. **What changed**: `git diff --name-only main...HEAD` plus `git status --short`.
2. **Select**:

   | Changed | Run |
   |---|---|
   | Markdown, `.claude/**` only | Nothing from Maven; check links and that CLAUDE.md's commands still exist |
   | Java in one or a few modules | The install gate, then `mvn -pl <module> install` for each touched module (its tests, the architecture rules and the coverage check; never `-Djacoco.check.skip` here) |
   | `simulator-connector`, `simulator-app`, `simulator-cli`, `simulator-integration-test`, a `pom.xml`, `scenarios/**`, market or webui versions | The install gate, then the full verify |
   | `simulator-admin-ui` | The install gate, then the full verify (it runs `AdminUiBrowserTest`) |

3. **Commands**:

   ```bash
   # The install gate: enforcer, Checkstyle, licences, ErrorProne/NullAway, Javadoc; tests compiled but not run
   mvn -Djacoco.check.skip=true -DskipTests install > <log> 2>&1; echo "exit $?"
   grep -c 'errorprone.info' <log>    # ErrorProne findings print with this link and no [WARNING]: must be 0

   # The full verify: every module's tests, the integration tests against the embedded market, the browser test
   mvn -pl simulator-integration-test,simulator-admin-ui -am verify > <log> 2>&1; echo "exit $?"
   grep -E 'Tests run:.*Fail|BUILD|ERROR' <log> | tail -20
   ```

   The full verify takes 10 to 16 minutes. It needs ports 8090 and 4174 free (`lsof -ti:8090,4174`), the market release `market.version` names installed in `~/.m2`, and the webui release (`build-and-test.md`, "The webui framework"). It is slower under machine load; note the load average (`uptime`) with the result.
4. **Report** each gate green or red with its first failing lines and the ErrorProne count. Re-run a failed test once on its own (`-Dtest=Class#method`); if it then passes, report it as flaky with the failure, never as green.
