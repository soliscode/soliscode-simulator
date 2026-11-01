# Feature 010 — What the simulator's admin interface needs from the webui framework

**For the webui project** (`../webui`). Written 2026-10-15 by T-0065, which built the simulator's admin interface on the framework: a data-source plugin and an action plugin in `simulator-admin-ui`, and an application definition, `simulator-admin-ui/webui/simulator-admin.json` (see the [F-010 design](design.md), "The admin interface"). The framework is domain-agnostic, so nothing here asks for simulator-specific behaviour; each item is something any host application meets. The simulator project does not change the framework's code: each item is a proposed change or a report, and says what the simulator did meanwhile.

What was used: the framework's installed `0.1.0-SNAPSHOT` (host SPI 0.5.0, action SPI 0.1.0, metadata 1.18), its `docs/consuming/README.md`, its plugin template, its conformance kit, and the market's admin interface (`../market/admin-ui`) as a worked example.

**From 2026-10-31 the simulator files what it needs from the framework as issues in the framework's GitLab project, [soliscode/soliscode-webui](https://gitlab.com/soliscode/soliscode-webui/-/issues)**, as the user asked, and adds no more items here. W-1 to W-6 stay as the record. W-1 to W-4, still open, were filed that day: W-1 [#316](https://gitlab.com/soliscode/soliscode-webui/-/work_items/316), W-2 [#317](https://gitlab.com/soliscode/soliscode-webui/-/work_items/317), W-3 [#318](https://gitlab.com/soliscode/soliscode-webui/-/work_items/318), W-4 [#319](https://gitlab.com/soliscode/soliscode-webui/-/work_items/319). W-6's remainder (a shell served without `node_modules`, or given its gateway URL when served) is not pursued: the framework keeps the gateway allowlist fixed at build time on purpose ([#219](https://gitlab.com/soliscode/soliscode-webui/-/work_items/219)).

## Summary

| Item | Kind | Worked around by |
|------|------|------------------|
| W-1 An action plugin cannot make a data source's tables re-read after a command | Proposed change. Filed as the framework's [#316](https://gitlab.com/soliscode/soliscode-webui/-/work_items/316) (2026-10-31) | A short `refreshMs` (1 s) |
| W-2 Only a record view takes params, so a table view cannot be scoped by a selection | Proposed change. Filed as the framework's [#317](https://gitlab.com/soliscode/soliscode-webui/-/work_items/317) (2026-10-31) | Per-run tables serve every run's rows; a `filter` link narrows them |
| W-3 The stock REST plugin serves no pull table and cannot template a path | Proposed change. Filed as the framework's [#318](https://gitlab.com/soliscode/soliscode-webui/-/work_items/318) (2026-10-31) | Two plugins of the simulator's own |
| W-4 A shell and a monolith from different builds fail silently | Report. Filed as the framework's [#319](https://gitlab.com/soliscode/soliscode-webui/-/work_items/319) (2026-10-31) | The shell rebuilt from the same checkout as the monolith, as the browser test requires |
| W-5 The framework is not published, and the monolith and the shell must come from matching builds | Answered 2026-10-19 (releases, ADR-0043) | One release for the jars, the monolith, and the shell's source (T-0068) |
| W-6 Numbered releases of the SPI jars, the monolith, and the built shell, installable beside each other | Answered 2026-10-19 (0.1.1), the shell excepted; the shell's part not pursued, the framework's [#219](https://gitlab.com/soliscode/soliscode-webui/-/work_items/219) | The simulator pins 0.1.1 and builds the shell from its tag (T-0068) |

## W-1 — An action plugin cannot refresh a data source's tables

**Seen.** `PluginContext.invalidate(tableId, params)` tells the host a table's scope is stale, but the host routes it by the calling plugin's source id (`SimplePluginContext.Invalidator` takes `(sourceId, tableId, params)`), and its own javadoc lists "a table this source does not serve" among the no-ops. The framework's own split, a data-source plugin for tables and an action plugin for commands (as the market's admin interface also has), means a command that changes what a table shows (start a run, stop a run) cannot make that table re-read. The operator sees the change only at the table's next `refreshMs`.

**Proposed.** One of: a command's metadata names the tables a successful result makes stale (`"refreshes": ["runs"]`), and the host invalidates their held scopes; or an action plugin's context may invalidate tables of a data source named in its config. The first keeps plugins ignorant of each other.

**Meanwhile.** The runs and agents tables poll every second.

## W-2 — A table view cannot be scoped by a param

**Seen.** `07-metadata-schema.md`, "View parameters": `params` are valid on a `record` view and nowhere else, and a record view shows one row. A master-detail list (a run's agents, chosen by selecting the run) therefore cannot be a scoped subscription: the detail table must be unscoped, served whole, and narrowed in the client by a `filter` link.

**Proposed.** `params` on a table view, scoping its subscription as a record view's do, with the composition with the view's user filter and search left as they are today for an unscoped table (the scope narrows what is served; the filter and search narrow what is shown).

**Meanwhile.** The simulator's agents and market-log tables serve every run's rows when unscoped, and still accept a `runId` scope for a client that can send one; the panel filters on the selected run. With one run active at a time and runs kept only while the service lives, the extra rows are few.

## W-3 — The stock REST plugin

**Seen.** `soliscode.rest` declares `QUERY` and `COMMAND`, not `SNAPSHOT`, so it answers one-off queries and cannot back a live table; a command's parameters go as a JSON body to a fixed `command.<id>.url`, so a path such as `/api/runs/{runId}/stop` cannot be reached; and a refusal is reduced to `HTTP_<status>` with no field errors. The market's admin interface met the last two and wrote its own command plugin; the simulator met all three and wrote both.

**Proposed.** A `SNAPSHOT` capability on the REST plugin (`table.<id>.url`, an array of objects as rows, key columns from the table), `{param}` templating in both table and command URLs from the scope or the command's params, and passing a refusal's `code`, `message`, and per-field errors through when the body has them. With those, a host whose service speaks JSON over HTTP, as the simulator's and the market's do, would need no plugin of its own.

## W-4 — A shell and a monolith from different builds fail silently

**Seen.** To check the interface end to end, T-0065 drove the demo shell (`client/apps/demo`, as the market's browser tests use it) with headless Chrome against the monolith with the simulator's plugins. With the shell's `dist/` as last built in the checkout (2026-10-09), against the monolith from the local Maven repository (2026-10-01) and from the checkout's `target/` (2026-10-14), the shell reported `connection: disconnected` or `connecting` and, after about 25 s, "Failed to load application definition: Error: metadata request timed out". Two of the failures were the simulator's own doing: `vite preview` sets the page's CSP `connect-src` from `VITE_SWP_URL` in its environment, which the first attempts did not pass, and a stale preview kept the port. Once the shell was rebuilt (`VITE_SWP_URL=ws://localhost:8090/swp pnpm -w run build`) and served by `vite preview` with the same variable, against the 2026-10-14 monolith, it connected and served the interface at once.

**Reported.** A shell and a monolith from different builds of the framework did not refuse each other; the shell waited 25 s and blamed the metadata. **Asked:** a protocol or build version the two exchange on connecting, refused with a clear message when they differ (see W-5). Also worth a line in `docs/consuming`: the shell's gateway port is fixed when it is built, and `vite preview` must be given the same `VITE_SWP_URL` or the CSP blocks the socket.

## W-5 — Building against the framework

**Seen.** The framework is not published (#208), so `simulator-admin-ui` builds against a local `mvn -P consumer-artifacts install` of `../webui`, which the simulator's build now needs as it needs the market's. The monolith jar, the SPI jar, and the client bundle must come from matching builds (W-4), and nothing checks that they do. The simulator's browser test takes the monolith and the shell from the same checkout (`../webui`) for that reason.

**Asked.** A version stamp the shell and the monolith exchange on connecting, refused clearly when they differ, would have turned W-4's timeout into a message.

**Answered** (2026-10-19). The framework publishes releases (ADR-0043): one version for every Maven artifact and npm package, never changed once made, to a Maven repository on this machine (`~/.soliscode/maven-repo`) found through a settings profile. Since T-0068 the simulator takes the SPI jars, the test kit, and the monolith from one release, and builds the shell from that release's tag, so the three match without a checkout. The version stamp asked for above is not part of the answer.

## W-6 — Numbered releases a consumer can pin

**Seen.** On 2026-10-16 the simulator's `verify` failed in `AdminUiBrowserTest`: the shell stayed at `init` and never connected to the monolith. It failed the same way on the simulator's main branch, so nothing in the simulator had changed. The webui checkout had uncommitted changes to the Vite configuration and `package.json` of several client packages, and its shell (`client/apps/demo/dist`) and monolith jar (`server/webui-monolith-app/target`) had been rebuilt minutes before, at 11:53 and 11:57. The simulator reaches the framework in two ways, and both follow whatever the checkout holds at the time: `simulator-admin-ui` compiles against `0.1.0-SNAPSHOT` in `~/.m2`, which any `mvn install` in `../webui` replaces, and the browser test runs the monolith jar from `target/`, the shell from `dist/`, and `vite` from the checkout's `node_modules`. Work in progress in the framework therefore breaks the simulator's build. The simulator met the same problem with the market and solved it by pinning numbered market releases (T-0056).

**Proposed.** Numbered releases (`0.N.M`), each installable into the local Maven repository with one command and never replaced once made, carrying everything a consumer needs at one version:
- the SPI and common jars a plugin compiles against (`webui-datasource-spi`, `webui-common`), and the test kit (`webui-datasource-tck`, `webui-plugin-host`, `webui-metadata`);
- the monolith as an executable boot jar, a classifier of its own as the market's `market-app` has (`webui-monolith-app-<version>-boot.jar`);
- the built shell as an artifact (for example `webui-shell-<version>.zip` holding `dist/`), built for a gateway URL given when it is served, not when it is built, or with the gateway port in its name, and servable without the checkout's `node_modules`: by the monolith itself, or by any static file server with the CSP it needs stated;
- a list of releases with what each changed, as the market's `RELEASES.md` has.

With W-4's version stamp, a shell and a monolith from one release would also be known to match.

**Meanwhile.** Nothing; the simulator's browser test needs a consistent checkout. T-0068 in the simulator moves it to a pinned release once one exists.

**Answered** (2026-10-19, release 0.1.1, `RELEASES.md` and `docs/consuming/README.md` in the framework). Releases are `0.1.N`, tagged `v0.1.N`, each with sources and javadoc jars, published to `~/.soliscode/maven-repo` (to move to GitLab later) and read through a `webui-release` profile in `~/.m2/settings.xml`. The monolith is the main jar of `webui-monolith-app:<version>`, not a classifier. The shell is not a release artifact: its gateway URL and OIDC settings are fixed when it is built, so a consumer builds it from the release's tag (`git worktree add --detach <dir> v0.1.N`, `pnpm install --frozen-lockfile`, `VITE_SWP_URL=... pnpm build`), and serves it with that worktree's `vite preview`. T-0068 moved the simulator to 0.1.1 this way; nothing in its build or tests reads a webui checkout now. Still open from the proposal: a shell that can be served without `node_modules`, or one built for a gateway URL given when it is served. Not pursued (2026-10-31; see the head of this document, and the framework's [#219](https://gitlab.com/soliscode/soliscode-webui/-/work_items/219)).

