# Feature 010 — What the simulator's admin interface needs from the webui framework

**For the webui project** (`../webui`). Written 2026-10-15 by T-0065, which built the simulator's admin interface on the framework: a data-source plugin and an action plugin in `simulator-admin-ui`, and an application definition, `simulator-admin-ui/webui/simulator-admin.json` (see the [F-010 design](design.md), "The admin interface"). The framework is domain-agnostic, so nothing here asks for simulator-specific behaviour; each item is something any host application meets. The simulator project does not change the framework's code: each item is a proposed change or a report, and says what the simulator did meanwhile.

What was used: the framework's installed `0.1.0-SNAPSHOT` (host SPI 0.5.0, action SPI 0.1.0, metadata 1.18), its `docs/consuming/README.md`, its plugin template, its conformance kit, and the market's admin interface (`../market/admin-ui`) as a worked example.

## Summary

| Item | Kind | Worked around by |
|------|------|------------------|
| W-1 An action plugin cannot make a data source's tables re-read after a command | Proposed change | A short `refreshMs` (1 s) |
| W-2 Only a record view takes params, so a table view cannot be scoped by a selection | Proposed change | Per-run tables serve every run's rows; a `filter` link narrows them |
| W-3 The stock REST plugin serves no pull table and cannot template a path | Proposed change | Two plugins of the simulator's own |
| W-4 A shell and a monolith from different builds fail silently | Report | The shell rebuilt from the same checkout as the monolith, as the browser test requires |
| W-5 The framework is not published, and the monolith and the shell must come from matching builds | Known (#208) | A local install, as the market does |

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
