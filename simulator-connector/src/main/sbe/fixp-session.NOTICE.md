# fixp-session.xml

`fixp-session.xml` is the FIX Trading Community's FIXP 1.1 SBE session schema (schema id 2748,
version 0), copied unchanged (byte for byte) from the FIXP specification's repository:

- Source: <https://github.com/FIXTradingCommunity/fixp-specification>, file
  `v1-1/resources/SBEschemaForFIXP.xml`, at commit `d0b241b438ab61189da92db3056ca56146f1c25e`
  (2021-04-18). The simulator's copy was taken from the market project's, `sbe/fixp-session.xml` in
  `market-session-0.1.35.jar`, which is the same file.
- SHA-256: `e14417224cbd625ca21fab118ef8ac1776a0ad7c70799950e1d3e807f4dcdac1`, checked by
  `FixpSchemasTest`.
- Copyright FIX Protocol Ltd. (FIX Trading Community), licensed under the Creative Commons
  Attribution-NoDerivatives 4.0 International Public License
  (<https://creativecommons.org/licenses/by-nd/4.0/>). The file carries no header of its own; this
  notice is its attribution. It is kept unmodified: the simulator's codecs are generated from it at
  build time (`simulator-connector/pom.xml`, execution `generate-fixp-session-codecs`), into the
  package `com.soliscode.simulator.connector.fixp.sbe.session.generated`, named by the build, not by
  the file.

Whether the classes generated from it may be distributed under BY-ND (they could be read as adapted
material) is open in the market project, soliscode/soliscode-market T-0444; the simulator
distributes no built jars until it is answered. The file lives in `src/main/sbe/`, not among the
resources, so that no jar carries a copy.

`oe-sbe-v1.xml`, beside it, is the market project's order-entry schema (schema id 300, version 1),
`sbe/oe-sbe-v1.xml` from `market-session-0.1.35.jar`, byte for byte, SHA-256
`f8ce7f9bce185c0f33d96e869304f6c26a12e07a87504fa17187ecb9684a339e`, Apache-2.0 as the market project
is.

F-003 R-33, ADR-011, T-0138.
