ADR-011: Binary Order Entry over FIXP 1.1 with SBE Application Schemas
Status: Accepted
Deciders: the user, with Claude (T-0138, decisions recorded on issue #138, 2026-11-29)
Date: 2026-11-29
Depends on: ADR-003 (market connectivity: FIX 4.4 over TCP through `MarketConnector`, Artio inside `simulator-connector`), ADR-009 (the deployment says where and how a population connects)

Context
ADR-003 gives every session of every agent FIX 4.4 tag=value over TCP. T-0136 added FIX 5.0 SP2 market data over FIXT.1.1, chosen per population by the deployment, which stays within "the connector speaks only FIX" (constitution L-1). Venues also offer order entry in binary: the FIX Trading Community's FIX Performance Session Layer (FIXP) with Simple Binary Encoding (SBE) messages is the published standard, and the market under test serves it from its release 0.1.34 (its feature 042, soliscode/soliscode-market#432, #433, #439 and #434). NYSE Pillar binary, planned for T-0143, is another binary order entry, on its own session protocol, the Pillar Stream Protocol, not FIXP. The NYSE connectivity plan of 2026-11-17 asks for the standard binary order entry first, selectable per population, as the base for Pillar.

Two of the constitution's rules were written for FIX alone. L-1 says the connector speaks only FIX. L-4 says agent code never sees Artio or Aeron types, and names no others. A binary order entry brings SBE codecs, generated from schemas, into `simulator-connector`.

Options Considered
1. Artio's own FIXP initiator. It is built for CME's iLink 3: its session conventions and application schema are CME's dialect, not FIXP 1.1 as published, and another venue's schema would not fit it.
2. The market project's test client (`FixpTestClient`). Test support, with blocking sockets, threads per connection and string-map decoding; and L-1 forbids a market artifact on a production classpath.
3. An initiator of the simulator's own, FIXP 1.1 as published, with the application schema a separate, named part. Chosen.

Decision
- **Binary order entry is FIXP 1.1 with SBE application schemas.** The session layer is FIXP 1.1, with the FIX Trading Community's published SBE session schema (id 2748, version 0), copied into the simulator unchanged. The application messages are a separate, named SBE schema: a plug-in of the session layer, chosen by the deployment per population (`application`). The first is `oe-sbe-v1` (id 300, version 1), the market project's published order-entry schema, copied with its checksum recorded. Another venue's FIXP schema is another `application`; NYSE Pillar binary's Pillar Stream Protocol is a protocol of its own (T-0143), reusing the simulator's binary transport where it can (the user's correction, 2026-11-29).
- **The initiator is the simulator's own**, in `simulator-connector`, over non-blocking sockets, with codecs generated at build time by the SBE tool (`sbe-tool`, brought by Artio) from the two schemas. It plugs into the existing connector below `SessionSender`: the state machine, the check of order entry, ClOrdIDs, reconnect and the agent API are unchanged.
- **Order entry only.** Market data stays on FIX. A deployment that would need RFQ or requests for trading status on a binary session is refused before anything connects.
- **The session schema's licence.** It is CC BY-ND 4.0: kept unmodified, with its attribution in the repository's `NOTICE` and beside the file. Distributing built jars that contain classes generated from it waits on the market project's answer to the same question, its [T-0444](https://gitlab.com/soliscode/soliscode-market/-/work_items/444); the simulator publishes no binaries today.
- **Two rules of the constitution change.** L-1: the simulator reaches the market only over the FIX Trading Community's published protocols (FIX, FIXT, FIXP with SBE), through `MarketConnector`. L-4: agent code never sees Artio, Aeron, or SBE codec types (generated or `sbe-tool`'s).

The design is [F-003](../../features/003-market-connector/requirements.md) R-33 and its design's "FIXP 1.1 order entry"; the deployment's side is [F-009](../../features/009-deployment-configuration/requirements.md) R-11, and the launched market's [F-010](../../features/010-scenario-bundles/requirements.md) R-06; the wire field by field is [api-contracts.md](../api-contracts.md) 2.14.

Consequences
- `simulator-connector` holds a second transport beside Artio: its own I/O threads and its own per-connection lock. The Artio lock rule (L-8) is unchanged, and the FIXP code calls no method its test scans for.
- The application schema is the venue's, so the deployment names it, and a new venue's binary order entry on FIXP is a schema, its generated codecs and one class, with no change to the session layer. A binary protocol that is not FIXP, such as Pillar's, is a protocol of its own in the registry, which can reuse the transport (the I/O loops, the framing buffers, the write lock).
- A schema copied from the market can drift from the release the build tests against; a test compares the copies with that release's, so moving to a new release brings any change in on purpose.
- What a binary session cannot carry is refused at `validate`, as an unimplemented key is: the deployment, not the run, learns of it.
- The simulator still has no route to the market except `MarketConnector`, and still no market artifact on a production classpath.
