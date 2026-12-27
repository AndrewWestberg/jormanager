# Dijkstra-aware upgrade and operator workflow

## Readiness and scope

This guide describes the implemented code paths and operator upgrade procedures for Conway (mainnet/preview/preprod) and Dijkstra (Musashi Dōjō) deployments. Rehearsing database backup/restore and verifying node/host connectivity on a disposable copy remains recommended before production upgrades.

Musashi Dōjō is the Dijkstra integration baseline only. Conway and earlier supported networks retain their own paths without Musashi files or BLS credentials. Supplied CLI/node builds are qualification inputs, not proof of compatibility.

Use the upstream [Musashi setup guide](https://leios.cardano-scaling.org/docs/testnet/getting-started/) and [pool guide](https://leios.cardano-scaling.org/docs/testnet/register-stake-pool/) for the selected network deployment. Do not replace a working Conway node/configuration merely because JorManager understands Dijkstra. No hard-fork transition or cross-era rollback exercise is required here; ordinary rollback/recovery and independent Conway/Dijkstra operation remain relevant.

### Application JSON runtime

The application uses Spring Boot-managed Jackson 3 for injected mappers, message JSON trees, streaming trace/genesis parsing and Kotlin binding. Shared `com.fasterxml.jackson.annotation` annotations remain intentional; Jackson 2 core/databind/Kotlin-module libraries are not required on the runtime classpath.

The subsequent compiler-warning cleanup uses Jackson 3's `asString()`, `isString`, `stringNode()` and `stringValue()` instead of their deprecated aliases. JSON coercion, validation, exact decimal-string amounts and wire formats are unchanged.

If startup reports that `BatchEffectProjector` needs `com.fasterxml.jackson.databind.ObjectMapper`, deploy a JAR built from the Jackson 3 migration rather than adding a Jackson 2 bean or changing Musashi configuration. This migration adds no database changesets and does not require resetting the database or node. The wider Dijkstra upgrade precautions below still apply when upgrading an older installation.

Earlier Jackson migration checks covered selected tests and isolated mapper/message behavior; they did not establish selected-file provisioning or release qualification. Moshi and Retrofit have been removed; node/CLI models and outbound HTTP callers use Jackson 3 and Spring `RestClient` directly.


## Before upgrading the application

1. Stop every JorManager instance that writes the database. Leave managed node processes unchanged unless a separate node maintenance operation has been approved.
2. Take a PostgreSQL backup and retain the matching old application binary, configuration, encryption/password recovery material and protected node/host configuration. The GUI key export is not a substitute for a complete database backup. Keep backups and private credentials encrypted and access-controlled.
3. Record the existing default node, host paths, network/genesis identity and remote service configuration. Preserve cold, KES, VRF and BLS material independently of chain registration state.
4. Arrange sufficient database/storage capacity and a node source that can supply the required historical blocks. `LedgerPruningService` automatically prunes spent UTxOs after 30 minutes of inactivity while retaining at least the latest 64 adopted inclusions (`jormanager.ledger.prune.inactivity-minutes=30`, `jormanager.ledger.prune.min-retained-inclusions=64`), prunes aged archival inclusion/occurrence/journal history older than 24 hours while retaining the latest 64 inclusions per network (`jormanager.ledger.prune.archival-enabled=true`, `jormanager.ledger.prune.archival-retention-minutes=1440`), and supports opt-in pruning of pre-Dijkstra unassigned legacy UTxOs (`jormanager.ledger.prune.legacy-enabled=false` by default).
5. Rehearse migration and restoration on a disposable copy before using this build for real funds or production nodes.

Liquibase registers 57 total migration files (`001`–`056`, including both `051-compatibility-hardening.xml` and `051-host-preflight-telemetry.xml`), adding these changesets since `v11.4.0` before application monitors start:

- `043-operational-schema.xml`: historical era/capability and authorization tables, with nullable Dijkstra-specific node fields. Migration 047 removes transaction authorization and reservation tables.
- `044-dijkstra-ledger.xml`: network-scoped inclusion/member/output/account/governance history, reversal journal, protocol snapshots and Leios commitments; existing UTxO tables become maintained projections (`network_key IS NULL` rows remain isolated historical rows without blocking migration).
- `045-dijkstra-provisioning.xml`: historical provisioning tables, node snapshots/drafts, protected Leios key references and chain/installation observations. Historical data is retained.
- `046-node-selected-files.xml`: adds nullable topology and peer file references and renames historical `nodes.configuration_reset_id` to the hidden, read-only `network_key_discriminator`. New standalone selections use null (`-` in the key); a producer joining an existing network copies the observer's opaque discriminator. Since `45cf6a3`, `CardanoRepository.networkKey` keys strictly on the 7 immutable Byron+Shelley genesis anchors so adding a Dijkstra genesis file later does not change the network key (upgrading from `v11.1.x`/`v11.4.0` is seamless; intermediate pre-`45cf6a3` post-`044` Dijkstra test databases require resynchronization under the 7-field key).
- `047-remove-authorized-operations.xml`: preserves acknowledged transaction IDs and matching accepted pool-setup receipts, then drops `authorized_operation_inputs` and `authorized_operations`. Take the full backup above first; uncertain signed transactions are not replayed or relabeled as successful.
- `048-remove-unused-dijkstra-tables.xml`: drops unused `nodes.configuration_bundle_id` and `node_configuration_snapshots.bundle_id` columns along with the retired `network_reconfiguration_reviews`, `network_configuration_bundles`, `host_qualified_operations`, `qualified_operations`, and `era_observations` tables.
- `049-remove-draft-nodes.xml`: deletes incomplete draft nodes and their draft-only keys, files and dependent rows, then drops `nodes.is_draft` along with `pool_draft_config`, `pool_deployment_previews` and `node_configuration_snapshots`.
- `050-host-ssh-fingerprints.xml`: adds `hosts.ssh_fingerprint` and `hosts.ssh_mismatch_fingerprint` for SSH Trust-On-First-Use (TOFU) host key pinning. Upgraded remote hosts start in `Pending TOFU` and pin their server key fingerprint automatically on first successful SSH connection; any subsequent key change blocks SSH commands and raises a mismatch alert in the **Hosts** view until resolved with the spending password.
- `051-compatibility-hardening.xml`: widens `nodes.genesis_dijkstra_file_id` from `integer` to `bigint` to match `files.id`, and adds partial indexes on `ledger_utxos` and `input_occurrences` to keep spent-UTxO and archival history pruning fast on mainnet-scale databases.
- `051-host-preflight-telemetry.xml`: adds persisted host reachability, systemd, sudo, binary-version, and preflight-error telemetry columns to `hosts`.
- `052-archival-prune-indexes.xml`: adds archival pruning support indexes on `leios_content_references` and related history tables.
- `053-conway-compat-hardening.xml`: widens `nodes.genesis_shelley_file_id`, `genesis_alonzo_file_id`, and `genesis_conway_file_id` to `bigint`.
- `054-widen-ledger-address.xml`: widens `ledger.address` and `ledger.stake_address` to `text`.
- `055-widen-node-numeric-columns.xml`: widens `nodes.pool_cost` and `nodes.kes_expire_time_sec` to `bigint`.
- `056-dijkstra-bls-uncompressed-lengths.xml`: updates `leios_voting_keys` and `pool_key_observations` byte-length check constraints to allow both compressed (`96B` key / `48B` proof) and uncompressed (`192B` key / `96B` proof) BLS12-381 credentials.

Numeric preconditions can halt migration if legacy data is malformed. Do not delete historical rows, invent network identities, or disable checks to force it through. Diagnose the reported data against a backup first. The old `transactions` table is retained as history, but its transaction IDs do not establish durable authorization and are never automatically resubmitted.

There is no supported guessed down-conversion to the old schema. To return to the old application, stop JorManager and restore the matching pre-upgrade database, binary and configuration together. Restore remote files/services separately only if an explicitly authorized operation changed them. A local database migration does not upgrade or restart a remote node.

## Initial synchronization and current era

Legacy outputs without reliable network provenance remain historical/unassigned. They are not silently relabeled, deleted or treated as spendable. JorManager starts the network index from verified genesis/retained complete history and exposes replay coverage through `/jormanager/chainstatus`. A source unable to provide required content leaves the index unavailable or incomplete; it does not produce a successful empty balance.

Wallet balances and stake status come from the configured node, with success-only pending change held in memory. Index catch-up and authorization records no longer gate wallet reads or spending. A failed node query is an error, not a zero balance. Existing wallet entries and keys do not need re-importing.

Wallet retains its Filter and original operation controls. `/jormanager/chainstatus`, `/jormanager/node/chainstatus` and `/jormanager/account/history` still describe the retained chain index; their coverage and generation fields are not wallet submission prerequisites. Account history retains its point-matched node observations.

Wallet responses are ordinary lists of wallet entries, not `{items, networkKey, readState}` snapshots. Acknowledged submissions and chain progress refresh the wallet. Deploy backend and frontend together; migration 047 is required, but no wallet re-import or chain-index reset is needed.

Sync progress retains the pre-Dijkstra INFO messages: `ChainSync: Saved block: N of T, P% synced, poolId: ...` under `ChainSyncProtocol`, and `BlckFetch: Saved block: N of T, P% synced` under `LedgerDao`. These use block heights, not slots, with a two-decimal percentage truncated rather than rounded up. Every saved block is reported at tip; while catching up, each protocol connection reports at most once every ten seconds. ChainSync reports persisted default-network headers (preserving existing matching headers during backfill so leader-log slot history is not wiped); BlckFetch reports complete block adoption only after the ledger transaction succeeds. During catch-up, `BlockFetchProtocol` batches contiguous header ranges into `MsgRequestRange(from, to)` requests while still adopting each block atomically in order. Routine progress no longer includes the long network key or coordinator status text. Existing failure diagnostics and Wallet completeness checks remain; raw ChainSync protocol traffic stays TRACE. No logging configuration change is needed.

For the Musashi disconnect reporting `ExnLeiosUnknownTxsRequested` on mini-protocol 19 at endorser-block slot 185565, affected JorManager builds encoded transaction-selection bits in reverse order. The corrected client uses the node's MSB-first bitmap contract; a 354-transaction request now selects exactly positions 0–353. This correction requires only deploying the updated JorManager JAR and restarting JorManager, not resetting either database or changing node configuration. Verify that the repeated rejection stops and `BlckFetch` progress advances past the previous stopping point. Local wire-format checks cover partial groups and split requests; live Musashi verification remains operator-owned.

### Bounded catch-up and measured local replay

Adoption still holds one network row lock and commits one block atomically. Transaction-local address/asset caches and block coordinates replace repeated identity/inclusion reads; independent input, data, asset-link and Leios-reference inserts use multi-row SQL in chunks of at most 256. Fresh inclusions buffer input-occurrence and member-data rows across endorsed/direct members, flushing each table at 256 rows and flushing the remainder before marking the block complete. Existing inclusions retain history lookups and flush missing rows per member. Live spends, output creation and duplicate-output checks remain immediate. Hot batch, member, output-occurrence and UTxO inserts remain individual but return only their ID; all row contents are still persisted. Explicit sequence expressions on ID-bearing batches avoid Exposed 1.6.1's named-sequence/multi-row SQL defect without changing the schema or assuming generated-key order.

Indexed ChainSync persistence runs in its existing transmit coroutine, not the shared Mux reader. Repeated tips are skipped only after a successful write for that generation and point; intersection/rollback force tip persistence. BlockFetch batches contiguous queued points into bounded `MsgRequestRange` batches (up to the configured batch size) and streams them through a bounded prefetch/worker pipeline with sequential adoption. Only one Leios closure is resolved at a time. Its worker belongs to the observer scope, so failures cancel the connection and replacement waits for owned work. Header capacity, receive/Leios limits, configuration, durability, earlier-era decoding and INFO progress wording/cadence are unchanged.

Local qualification on 2026-11-06 used Java `21.0.12.1+1-1-26.04.4-Ubuntu`, PostgreSQL 18.6, production Hikari settings, and a private loopback cluster with `fsync` and `synchronous_commit` enabled. Each workload had one warm-up and five measured replays in fresh UUID sibling databases using all 46 real migrations. Timing covers decoding, Leios resolution and committed adoption, not migration/genesis setup. Baseline and optimized fixture and normalized semantic digests matched. Fixture SHA-256: `d8cfc890cb8eca96fceee24d7ab3ab16cc510ebd0f457366b3438c9e2df02a93`.

| Workload | Build | Milliseconds, samples 1–5 | Transactions/s, samples 1–5 | JDBC executions/run |
|---|---|---|---|---:|
| 1,035 endorsed transactions, two Dijkstra blocks | Baseline | 3056.75, 2901.03, 3115.56, 2975.22, 3090.74 | 338.60, 356.77, 332.20, 347.87, 334.87 | 22794 |
| Same endorsed workload | Optimized | 2140.65, 1956.29, 1980.10, 1982.58, 1986.97 | 483.50, 529.06, 522.70, 522.05, 520.89 | 14521 |
| 100 Conway blocks, ten transactions each | Baseline | 2669.11, 2619.77, 2676.07, 2527.00, 2514.64 | 374.66, 381.71, 373.68, 395.73, 397.67 | 20000 |
| Same Conway workload | Optimized | 1952.99, 1996.38, 1933.16, 1952.76, 1861.66 | 512.03, 500.91, 517.29, 512.10, 537.15 | 15100 |
| 100 empty Conway blocks | Baseline | 121.96, 109.92, 102.60, 102.25, 122.66 | 0, 0, 0, 0, 0 | 900 |
| Same empty workload | Optimized | 101.42, 114.80, 120.80, 112.26, 105.40 | 0, 0, 0, 0, 0 | 900 |

The endorsed workload reduced median elapsed time by 35.1% and JDBC executions by 36.3%, passing the predeclared 20%/25% reduction gates. Conway median time improved 25.5%; empty-block median time increased 2.1%, below the 10% slowdown limit. Every sample spread remained below 20% of its median. A separate real ChainSync measurement reduced JDBC executions for 100 repeated tips from 400 to zero after initial tip persistence. JDBC batch calls/rows were zero in both reports: multi-row `VALUES` uses ordinary execution calls, not `executeBatch`.

The focused regression/build command passed 43 tests with no skips. It covers PostgreSQL rollback/re-adoption, retained identities, late missing-input atomicity, stale generations, assets, collateral, child ordering, deposits, readiness and eras 1–5; protocol checks cover reader responsiveness, real Leios exchange, bounded prefetch, shutdown ownership and worker-failure propagation. A separate CLI smoke ran actual Mux/BlockFetch/LeiosFetch against a scripted loopback peer and a fresh PostgreSQL sibling: Dijkstra committed 1,035 outputs totaling 10,143,000,000 lovelace at its certified successor; a separate three-block Conway stream committed six outputs totaling 58,800,000. Requests, exact current outputs and post-commit progress logs matched, with owned workers/sockets/pools/databases released.

To repeat the current harness, use Java 21, the existing libsodium setup and a disposable localhost `jormanager_test_*` administrative database with create/drop permission. Set `JORMANAGER_TEST_DATABASE_URL` privately. Capture baseline before production edits, then run optimized mode after them. The per-transaction SQL qualification below uses new report paths and stricter JDBC gates:

```sh
JORMANAGER_CATCHUP_BENCHMARK=baseline ./gradlew test --rerun \
  --tests '*ChainCatchupIntegrationTest.replayBenchmark' -x testVue -x buildVue --console=plain

JORMANAGER_CATCHUP_BENCHMARK=optimized ./gradlew test --rerun \
  --tests '*ChainCatchupIntegrationTest' --tests '*GenesisRecoveryIntegrationTest' \
  --tests '*ChainSyncResponsivenessTest' --tests '*BlockFetchPipelineTest' \
  --tests '*SyncLoggingTest' --tests '*LeiosFetchProtocolTest' \
  --tests '*GenesisLedgerDecoderTest' --tests '*HandshakeProtocolTest' \
  bootJar -x testVue -x buildVue --console=plain
```

The earlier qualification reports remain at `/tmp/jormanager-catchup-baseline.json` and `/tmp/jormanager-catchup-optimized.json`; the current harness writes the separate transaction-SQL reports below. Reports include individual samples, base source revision, runtime versions, JDBC counters and semantic digests. Missing/mismatched baselines or failed/inconclusive thresholds fail the benchmark. These synthetic, local results are not a production throughput promise: real-node latency, transaction distribution and hardware/cache variation remain unmeasured. Musashi JorManager was not started, restarted or redeployed; live elapsed-time verification remains operator-owned.

### Per-transaction SQL qualification

Only an inclusion inserted by the current locked adoption transaction permits skipping the five historical batch/member/input/output/data existence reads. Existing or retained inclusions keep their lookup/reuse path. Effective inputs use one network-qualified, unspent-only `UPDATE ... RETURNING output_occurrence_id`, consumed once; a returned null linkage is a valid genesis spend, while no row aborts adoption. Live-output duplicate checks, same-block visibility, atomicity, retained IDs, sequence allocation, schema and durability are unchanged.

The controlled comparison froze the actual pre-change checkout, including uncommitted sources and Git metadata, in private directory `/tmp/jormanager-transaction-sql-baseline-544a23b8-f53e-4fa3-b907-d95db45c21de`. Reports are `/tmp/jormanager-transaction-sql-baseline.json` and `/tmp/jormanager-transaction-sql-optimized.json`; earlier reports were not overwritten. Java, PostgreSQL, pool settings and fixture/semantic digests matched. The owned loopback PostgreSQL cluster used `fsync=on` and `synchronous_commit=on`, with one warm-up and five measured replays per workload.

| Workload/build | Milliseconds, samples 1–5 | Median ms | Transactions/s, samples 1–5 | Median transactions/s | JDBC executions, samples 1–5 |
|---|---|---:|---|---:|---|
| Leios baseline (1,035 transactions) | 1963.22, 1959.64, 1895.89, 1870.54, 1866.22 | 1895.89 | 527.20, 528.16, 545.92, 553.32, 554.60 | 545.92 | 14521, 14521, 14521, 14521, 14521 |
| Leios optimized | 1558.33, 1448.46, 1518.08, 1406.73, 1415.17 | 1448.46 | 664.17, 714.55, 681.78, 735.75, 731.36 | 714.55 | 8311, 8311, 8311, 8311, 8311 |
| Conway baseline (1,000 transactions) | 1880.44, 1849.72, 1901.83, 1860.00, 1848.63 | 1860.00 | 531.79, 540.62, 525.81, 537.63, 540.94 | 537.63 | 15100, 15100, 15100, 15100, 15100 |
| Conway optimized | 1579.36, 1473.43, 1400.44, 1406.68, 1474.68 | 1473.43 | 633.17, 678.69, 714.06, 710.89, 678.11 | 678.69 | 9100, 9100, 9100, 9100, 9100 |
| Empty baseline (100 blocks) | 120.53, 106.28, 120.34, 109.71, 106.57 | 109.71 | 0, 0, 0, 0, 0 | 0 | 900, 900, 900, 900, 900 |
| Empty optimized | 102.47, 106.34, 114.44, 111.10, 106.16 | 106.34 | 0, 0, 0, 0, 0 | 0 | 900, 900, 900, 900, 900 |

JDBC medians equal each row's repeated execution count: six calls removed per fresh transaction. Leios median time fell 23.6% and calls 42.8%; Conway time fell 20.8% and calls 39.7%; empty time fell 3.1% with unchanged calls. All gates passed: at least 35% fewer calls for both nonempty workloads, at least 20% lower Leios median time, and no more than 10% Conway/empty slowdown. Baseline/optimized timing spreads were 5.1%/10.5% for Leios, 2.9%/12.1% for Conway and 13.0%/11.3% for empty, below the 20% limit; no paired retry was needed. Repeated-tip executions remained zero. JDBC batch calls/rows remained zero because multi-row SQL uses ordinary executions.

The targeted `ChainCatchupIntegrationTest` and `GenesisRecoveryIntegrationTest` run passed 21 tests with no skips, and `bootJar` succeeded. Regressions include whole-block rollback on a cross-batch double spend, network isolation, nullable genesis linkage, non-null same-block linkage, duplicate delivery, retained history, collateral, deposits, earlier eras and asset attribution. A standalone `JavaExec` smoke outside JUnit committed two dependent Dijkstra blocks, checked exact live output/linkage, rolled back, and re-adopted with unchanged historical batch/member/input/output/data IDs and the correct complete point. Only messaging was mocked. Temporary smoke sources were removed and the owned cluster stopped; no production service or database was modified.

### ID-only inserts and block-local history buffering

The subsequent controlled comparison replayed real Musashi heights 80,142–80,165: 24 blocks containing 26,311 transaction batches, including 23,237 endorsed batches. It used the frozen pre-change checkout and the same decoded blocks, verified closures and prerequisite rows for both builds. Each build had one warm-up and three measured runs in fresh disposable PostgreSQL siblings; timing covered committed adoption only, excluding decoding, closure acquisition, database setup and assertions. Java 21/ZGC/8 GiB heap, PostgreSQL 18.6, Hikari settings, `fsync=on` and `synchronous_commit=on` matched.

| Build | Adoption milliseconds, samples 1–3 | Median ms | Sample spread / median |
|---|---|---:|---:|
| Before ID-only inserts and block-local history buffers | 33586.86, 34578.85, 35198.83 | 34578.85 | 4.66% |
| After both changes | 19756.87, 19888.14, 20356.98 | 19888.14 | 3.02% |

Median adoption time fell 42.5%. Every run matched exact live outputs, resolved input links and the final point; normalized batch/member/input/output/data digests matched across builds. The final sample of each build also rolled back and re-adopted the last nonempty block outside timing, preserving historical IDs and restoring the same state. Reports: `/tmp/adoption-batch-baseline.json`, `/tmp/adoption-batch-optimized.json`, and `/tmp/adoption-batch-comparison.json`. These runs did not collect new JDBC counts.

The targeted PostgreSQL regression run passed 21 tests and `bootJar`; the separate opt-in synthetic benchmark was intentionally skipped. Added coverage checks 259 dependent transactions across full and partial input/data buffers, exact member attribution/linkage, retained identities after rollback, and successful subsequent adoption after a late failure had flushed full chunks. No schema, durability, fetch-pipeline or duplicate-output-guard change was made. This warm subset does not reproduce production-sized indexes/cold-cache behavior; the real-block workload has no stateful ledger effects or native assets, which remain covered by focused regressions rather than this timing sample. No production service/database was modified or application deployed.


### Musashi handshake and initial funding

JorManager offers node-to-node versions 13–17. Versions 13–16 use four version-data fields (while accepting 4- or 5-element v16 server responses); v17 uses five (including Peras support). On a `HandshakeDecodeError` refusal for v17 or v16 (for example against non-Leios Conway `cardano-node 11.1.x`), JorManager automatically steps down for the immediate retry and restores the full v13–17 offer on subsequent reconnects so in-place node upgrades negotiate Dijkstra/Leios seamlessly. JorManager remains initiator-only, with peer sharing, query mode and Peras disabled. Invalid, unoffered and wrong-network acceptance messages fail negotiation. This does not activate Dijkstra on a Conway network.

For Shelley-at-genesis test networks, initial funding follows the pinned [ledger injection rules](https://github.com/IntersectMBO/cardano-ledger/blob/9df9f98cce86c5f2195142b2c02dd9b39dd9dc7c/eras/shelley/impl/src/Cardano/Ledger/Shelley/Transition.hs): use legacy `initialFunds`, or embedded `extraConfig.initialFunds.data` when the legacy map is empty. Conflicting sources are rejected; external-file injection is explicitly unsupported. Do not move entries between genesis fields or change genesis bytes/hashes to work around an older application decoder.

An older build can mark a network seeded while missing the embedded allocations. On reconnect, the corrected build restores them only if the network's UTxO projection is entirely empty, there is no transaction-batch history (including rolled-back batches), and there are no incomplete block records. Registration is serialized with chain writers and commits all allocations together. Indexed empty blocks are preserved. Existing outputs, including spent genesis outputs, are not reseeded; partial projections are not automatically repaired. Unsafe recovery stops with a diagnostic rather than inventing balances. The observer establishes its fenced session before configuration/genesis validation so a registration failure is recorded as incomplete coverage.

For the reported slot-132 failure, stop JorManager, back up its database, deploy the corrected JAR and restart JorManager. Do not reset the managed node or manually insert/delete UTxOs. For the verified empty-index case, the log reports `Restored 2 genesis outputs ... before transaction ingestion`, then ingestion can continue from retained history.

The focused PostgreSQL regression suite is opt-in: set `JORMANAGER_TEST_DATABASE_URL` to a disposable local `jormanager_test_*` database and run `./gradlew test --tests '*GenesisRecoveryIntegrationTest' -x testVue -x buildVue`. Its role must be able to create/drop databases; the test creates a unique sibling database, applies the real migrations, and removes it afterward. Never point it at an application database.

On 2026-11-05, a read-only connection to the local Musashi node negotiated v16. A separate disposable PostgreSQL 18 instance applied all 46 migrations, ingested the actual empty blocks at slots 16 and 59, restored the two actual genesis allocations, and ingested the exact failing block at slot 132; that block spent one restored genesis output. Focused regressions passed (41 tests, one existing skipped test), including six real PostgreSQL recovery cases. This proves that boundary, not full tip synchronization or release qualification.


Current-era activation is separate from historical decoding:

- `getEra` queries the configured node each time a transaction needs its current era; supplied host, network and socket arguments must match the selected node.
- A block with a different era triggers a fresh node query rather than assigning the block's era as current.
- Latest successful observations remain in memory for Leios status consumers. There are no durable era approvals, process-owner probes or exact-tip protocol-parameter snapshots in the wallet transaction path.

Historical blocks are decoded by their own eras, including when Dijkstra-capable tools are connected to a still-Conway network.

## Select a Musashi configuration

Select individual network files from the ordinary [catalog](https://bluecheesestakehouse.com/jormanager/index.html) or imports; no manifest or publication handoff is needed.

Before side effects, selected JSON, references, genesis hashes, network magic/system start and peer magic are validated. Missing or inconsistent files block provisioning. Operators own reset and resynchronization.

Generated configs retain the explicit era-specific genesis references and remove the legacy `GenesisFile` alias, including when it appears in an imported template. The node rejects `GenesisFile` together with `ByronGenesisFile`. For a config generated by an affected older build, manually remove only `GenesisFile`; retain the era-specific references and genesis files. Updating JorManager does not automatically rewrite deployed node configs.

For a new Musashi relay:

1. Select Byron, Shelley, Alonzo and Conway genesis, config and topology individually; select Dijkstra genesis and peer snapshot when referenced. Optional selections can be cleared for Conway.
2. Select the intended host, paths and ports. The first relay requires no existing observer or current-era query.
3. Review target and applicable host prerequisites. A binary or selected genesis does not establish current era.
4. Authorize provisioning only for the intended target. Selected files are installed with normalized local references.
5. Observe installation, process start and synchronization separately. A staged configuration or running process does not establish a complete index or voting readiness.

Producer registration and installation require password authorization, matching connected observer/current-era evidence, selected genesis identity and validated keys/files. Unsupported CLI commands fail normally; no manual qualification endpoint or replacement attestation is used. Pool children inherit parent configuration.

## Pool setup and ordinary transaction actions

Complete the existing node wizard once and authorize it with one spending password. Producer setup validates prerequisites, prepares protected keys/configuration in memory, publishes metadata, submits registration, deploys host credentials/configuration and commits database records only after host deployment succeeds. Dijkstra setup prepares a validated BLS key; Conway skips it. Installation follows an acknowledged registration without waiting for on-chain confirmation.

Systemd setup starts/restarts and enables the affected core or parent service. Manual setup writes scripts (`--shelley-kes-key` / `--shelley-vrf-key` / `--shelley-operational-certificate` for singleton cores, or `--bulk-credentials-file ${BULK_CREDENTIALS}` for bulk mode) without launching the node. Child-pool deployment and KES rotation use `cardano-node`'s standard Dijkstra per-pool bulk credentials format ([`cardano-node` PR #6749](https://github.com/IntersectMBO/cardano-node/pull/6749)): each entry is `[opcert, vrf, kes]` or `[opcert, vrf, kes, bls]`, where `bls` may be omitted, `null`, `[]`, a single embedded BLS signing-key text envelope (accepting both `BlsSigningKey_bls12-381-BLS-Signature-Minimal-Signature-Size` and the `cardano-cli 11.8.0.0` / `cardano-node 11.2.4` upstream spelling `BlsSigningKey_bls12-381-BLS-Signature-Mininimal-Signature-Size`), or an array of embedded BLS signing-key text envelopes. Node creation is all-or-nothing: if host deployment, service startup or final database persistence fails, JorManager automatically rolls back newly created or modified host files and services and saves no draft node. There is no draft state, saved pool-setup receipt or **Resume setup** action.

Wallet send/claim/staking, governance, pool edits and retirement use the ordinary form and one spending-password prompt. Wallet routes are `/jormanager/submittransaction` and `/jormanager/updatestakingaddress`. Governance uses `/jormanager/governancesubmit`, while pool edits and retirement use `/jormanager/leios/registration/submit` and `/jormanager/pool/retirement/submit`.

The wallet has one **Balance** column. Multi-claim, multiple recipients, percentages, metadata and selectable stake-registration fee accounts remain. Exact integer calculations preserve fees, native assets, minimum outputs and deposits/refunds; transaction validity remains six hours. The server builds, signs and submits directly under a process-local submission lock.

Wallet sends use SDK coin selection. On a spendable wallet with multiple UTxOs, **Defragment UTxOs** opens a self-send that consolidates inputs within the current transaction-size limit and shows the planned input and output counts. The era-specific CLI still validates and balances the transaction before signing.

Only an acknowledged CLI submission updates the in-memory pending-input/change cache and transaction-ID history. Confirmation removes its provisional effects; baseline rollback replay applies only to acknowledged transactions retained in that process. Restart clears the cache. There are no persisted input/reward reservations, mempool polling, authorization fingerprints or expiry reconciliation.

A rejected submission leaves local funds unchanged. An interrupted submission can still have reached the node: inspect chain state before retrying. Removing old reservations does not revoke already-signed transactions. Migration never resubmits them.

Governance rationale and pool metadata publication remain part of their ordinary actions. Publication is public and cannot be undone if subsequent submission fails. Likewise, if pool creation fails after an acknowledged registration submission, the submitted transaction cannot be revoked locally; inspect chain state before retrying.

The Leios panel retains direct Prepare, Import, Install, Register, Rotate and Cancel retirement actions, each with one password prompt. Standalone key installation **does not restart the node**; ordinary Restart is separate. Scheduled future keys are preserved by ordinary updates. Registration, effective epoch, snapshot eligibility, installation and loaded state remain distinct observations. For bulk producers in the Dijkstra era, per-pool embedded BLS signing-key envelopes in `credentials.json` ([`cardano-node` PR #6749](https://github.com/IntersectMBO/cardano-node/pull/6749)) are standard supported behavior across pool deployment, KES rotation and Leios key installation; BLS filenames are not used in bulk credentials.

## Read transaction and account effects

The retained index attributes parent and child transaction effects separately, including children without payment outputs. The wallet does not expose the removed transaction finder.

`directDeposits` is body key **25**, an account-address-to-coin map. Parent and child deposits remain independently attributed. They are account credits, not payment outputs, and failed/rolled-back occurrences are not current credits. Account history is separate from reward balance: balance is returned only with a point-matched node snapshot, otherwise null with a reason. Transaction-body category totals are never presented as an invented reward balance.

Structured member CBOR is exposed as a flat typed node graph alongside its original raw bytes. This preserves exact integer strings, byte identities, structured map keys and deep nesting without recursive JSON truncation.

## Observation limits that remain visible

`PoolStateParser` normalizes both `cardano-cli` `query pool-state` formats transparently:
- **Conway (`cardano-cli` 10.x):** top-level `stakePoolParams`, `futureStakePoolParams`, `retiring`, and `deposits` (plural) keyed by pool hash.
- **Dijkstra (`cardano-cli` 11.x+):** keyed **flat** `QueryResultStakePoolState` record with `blsKey`, `futureStakePoolParams`, `deposit` (singular), and `retiring`. `blsKey.bksRegisteredIn` describes when the parameters take effect; the UI calls it `effectiveEpoch`, not registration epoch.

Pool status requires coherent before/after node tips and matching current-era/target evidence (falling back to the same-network default observer when a non-default core node has no standalone era evidence). Fresh partial observations are `incomplete`; retained observations after a failed refresh are `stale`. When `cardano-cli` does not expose `dijkstra query leios-committee` (as in `cardano-cli 11.8.0.0`), committee selection is treated as optional (`selected = null`) rather than aborting pool-state observation. On Conway networks (mainnet/preview/preprod), the Leios panel displays an inactive Conway notice and hides Dijkstra-only key management and voting-key rotation while keeping pool registration and retirement cancellation available. The inspected queries do not expose the actual registration epoch or mark/set snapshot capture epochs. Committee seats do not identify their pool, so nonempty committee output does not establish pool-specific selection. These values remain unknown rather than guessed epochs/eligibility.

The inspected node source has no public loaded-BLS-key fingerprint readback. File contents/permissions and a successful restart establish neither loaded key identity nor voting readiness. A public-only node readback or possession proof is the missing upstream prerequisite for that verification. Installation therefore reports load as unverified; generic forging counters are not substituted for a key fingerprint.

## Local verification versus manual acceptance

Backend/frontend unit tests and opt-in real-PostgreSQL migration/pruning/catch-up integration tests cover Conway (`v11.4.0` -> `056`) upgrades, Conway/Dijkstra `pool-state` normalization, historical Alonzo/Babbage/Conway CBOR decoding, V2/V23 peer-snapshot validation, and SSH TOFU host-key verification. These local suites do not replace operator rehearsal on a backup copy before production deployment.
