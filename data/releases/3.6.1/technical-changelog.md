# Technical Changelog For Darpan 3.6.1

## Versioning decision

- Patch on the 3.6 line (Aditi 2026-11-30 10:27, hotfix; name 3.6.1 hers). Facade contract **7, unchanged**:
  `scripts/check_contract_compat.py <v3.6.0 openapi.json> <3.6.1 openapi.json>` exits 0 ("contract compatible: 338 base
  methods preserved, version 7"), 6 additive methods, no breaking entry. `generateApiContract` on the release state
  reproduces the committed openapi.json and methods.txt except `info.version` (344 methods).
- Public `facade.*` methods: 238 → 244 (6 added, none removed). 344 in all.
- Every changed component takes a patch bump; moqui-jexl is unchanged (no commits since v0.2.2).

## Source ranges

- Backend: `v3.6.0..v3.6.1` (77 commits plus the release commit on `e7066dcf`;
  https://github.com/drpn-ai/darpan/compare/v3.6.0...v3.6.1).
- UI: `v4.5.0..v4.5.1` (26 commits plus the release commit on `54df695`;
  https://github.com/drpn-ai/darpan-ui/compare/v4.5.0...v4.5.1).
- Components: darpan-hotwax `v1.5.0..v1.5.1` (6), shopify-darpan `v0.13.0..v0.13.1` (5), netsuite-darpan `v0.9.0..v0.9.1` (4),
  database-darpan `v0.4.2..v0.4.3` (6), darpan-agent `v0.5.2..v0.5.3` (2, CI only), moqui-gql `v1.1.2..v1.1.3` (4),
  moqui-rules `v0.2.1..v0.2.2` (5); each plus its one-line release commit.
- Per-item detail: the backlog items in the wrapper's `roadmap/BACKLOG.md` (DAR-BE-399, 400, 402, 404, 409, 413, 414,
  417, 418, 419, 420; DAR-UI-165, 166, 167; DAR-OPS-030) name every commit.

## Backend

### Added
- Facade methods (DAR-BE-420, connection bin): `facade.SettingsFacadeServices.list#BinnedConnections` (masked: type, id,
  name, archivedDate, restoreMethod, windowDays), `restore#NsAuthConfig`, `restore#SftpServer`, `delete#SftpServer`;
  `facade.HotWaxOmsFacadeServices.restore#HotWaxOmsRestSourceConfig`; `facade.ShopifyFacadeServices.restore#ShopifyAuthConfig`.
  Optional `includeArchived` on `list#HotWaxOmsRestSourceConfigs`, `list#ShopifyAuthConfigs`, `list#SftpServers` and
  `list#NsAuthConfigs`.
- `isArchived` + `archivedDate` on the five connection entities (darpan's NetSuite auth and SFTP server, darpan-hotwax's OMS
  REST source config, shopify-darpan's auth config, database-darpan's source config); nullable, add-missing, MySQL-proven
  (ConnectionBinColumnsMoquiMysqlTests).
- Retention `CONNECTION_BIN` (`darpan.retention.connectionBin.days`, default 14) through `ConnectionBinPurge`, with a dry run.
- Six nullable `ReconciliationRunResult` count columns (DAR-BE-404); `RunCounts`, the one counts record a run carries;
  `get#GeneratedOutputDifferences` returns it as `counts` (additive, declared).
- `common.ReplyInterfaces.define#FacadeEnvelope` (DAR-BE-419), implemented by 190 facade services; wire shape unchanged.
- Migrations (all `enabled="N"`): REKEY_MASCOT_ACTIONS 241 (DAR-UI-167), EXACT_RECORD_KEYS 250 (DAR-BE-402),
  ORPHAN_KEPT_DATA 260 (DAR-BE-420 D19).

### Changed
- DAR-BE-417: one tenant access scope per request, reused by every read; every write re-checks live (darpan, database-darpan,
  darpan-hotwax, moqui-gql, shopify-darpan S2b). An execution context made only for a read is destroyed after it.
- DAR-BE-418: Keep summaries record the extract identity (records, bytes, SHA-256, memoized per file version);
  `KeepArtifacts.forExtract(File)` replaces `readSummary` (darpan-hotwax and netsuite-darpan read through it).
  `ACCEPT_UNIDENTIFIED` stays true this release.
- DAR-BE-402: `AuditFinding.recordKey` and `SyncPulsePresentKey.recordKey` are `text-medium-exact` (the fork maps it to a binary
  collation on MySQL; SM needs fork >= 30c6d701 first).
- DAR-BE-399: failed logins are counted before the compare (darpan `9d1d7865`, `9cd1aa7f`; fork `3befa4e2`, `4f46a9d2`); a count
  that can't be written refuses the attempt.
- DAR-BE-400: 400a moves extract dispatch (`AutomationExtractStep`) and verification (`AutomationVerifyStep`) out of
  AutomationExecutionSupport (move only); 400b sends all-upload rule-set runs through the staged pipeline and removes
  `reconcile#GenericFiles`' rule-set mode; step merge C1/C2 builds the compare stage's parameters once for both paths; OC-B gives
  scheduled run results one writer that names the saved run.
- DAR-BE-404: every run stores its whole counts record; descriptors, notifications and the result page read it as-is; the
  conclude step and each verification pass check it against the rows they kept.
- DAR-BE-409: a landed extract path is stored relative only, through one resolver.
- DAR-BE-413: the result page and CSV stream the result document in one pass.
- DAR-BE-414a: a rule set's KieBase is held in `ec.cache` and cleared by EECAs; the halt timer belongs to RuleSets and stops in
  `RulesToolFactory.destroy` (moqui-rules).
- DAR-OPS-030: `build.gradle` fixes `bcutil-jdk18on:[1.80,1.81)` to `1.80.2`.

### Removed
- `reconcile#GenericFiles` rule-set mode (internal; the mapping bridge stays for DAR-BE-421). No facade method removed.

## UI

- `v4.5.1`: Show archived and Restore on every connection list; delete moves to the bin (DAR-BE-420 phase 3). Result page
  tiles read the counts record (DAR-BE-404 OC-3). Every popup on AppDialog/AppPopover: role, label, Esc, focus in and out,
  outside press, page blur (DAR-UI-166). Mascot control entries keyed by `data-testid` first (DAR-UI-167); the mascot anchor
  reader follows nested imports, and AuditFindingDetail.vue splits out of AuditColumns (DAR-UI-165). API contract synced
  (contract-only, bc1869f).

## Data and configuration

- `data/upgrade-data.xml`: 2,438 records (AppContentEntry 621, AppContentSeed 1, AppRoute 60, AppRouteAnchor 1,753,
  DarpanMigration 3), from `AppContentSeedData.xml` and `MigrationRegistrySeedData.xml`; ORDERING NOTE at the top.
- New setting: `darpan.retention.connectionBin.days` (default 14).
- docker-config `docker/prod/Dockerfile`: every pin moves except `MOQUI_JEXL_REF`; `docker/Dockerfile` tracks `main` (unchanged).

## Validation and rollout notes

- Gate on the release state in an isolated clone (`--rerun`, executed, result files dated after the run started): 20 classes,
  87 tests green, listed in `release-checklist.md`.
- Rollout: the wrapper runbook's 3.6.1 section (892a34b): UAT first, then prod; each migration enable, then
  `migrations run <id> --dry-run`, then run (241 after the boot's seed load; 260 on Aditi's go; 250 with `live` empty, MySQL 8,
  never during Cyber Monday pulses). RETIRED_SEED_ROWS 240 changed in code only (2392894f).
- DAR-BE-417 ships as one set (darpan, database-darpan, darpan-hotwax, moqui-gql): the prod pins move together.

## References

- Backlog: DAR-REL-007 (the next-release list), and the items above.
- Release pack: `release-notes.md`, `release-checklist.md`, `docs-impact.md`, `upgrade-data-review.md`, `upgrade-data.xml`.
