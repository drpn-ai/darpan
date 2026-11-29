# Technical Changelog For Darpan 3.6.0

## Versioning decision

- Minor on the 3.x line: the DAR-OPS-029 sweep removes methods and fields and adds schema, so the facade contract moves
  **6 → 7** (S31 29b4753d, OC159). No 8: a contract version names a released contract, and 7 has never shipped, so every
  break between `v3.5.9` and the tag (the S31 typing change and the removals after it) is part of the one 6 → 7 change.
  `scripts/check_contract_compat.py <v3.5.9 openapi.json> <HEAD openapi.json>` exits 0 ("contract version bumped 6 -> 7
  (accepted)"): 66 breaking entries (41 type changes, 25 removals or new requirements), 5 additive methods.
- Public `facade.*` methods: 243 → 238 (5 removed, none added). `admin.*`: 5 added (`admin.SystemAdminServices`). 338 in all.

## Source ranges

- Backend: `v3.5.9..v3.6.0` (471 commits: the release commit on `485e7dc9`;
  https://github.com/drpn-ai/darpan/compare/v3.5.9...v3.6.0).
- UI: `v4.4.20..v4.5.0` (157 commits: the release commit on `675862ef`;
  https://github.com/drpn-ai/darpan-ui/compare/v4.4.20...v4.5.0).
- Per-slice detail: the wrapper's `docs/audits/code-health-2026-11-28/` ledgers (`S*.md`, `U*.md`, `S99.md`) and
  `_coordinator.md` (OC1-OC246, D1-D38). This file names the contract, schema, data and migration changes; the ledgers name
  every commit.

## Backend

### Added
- `admin.SystemAdminServices` (DAR-ADMIN-017, D33): `get#SqlQueryResult`, `get#SqlWindow`, `get#ServerInfo`, `get#Caches`,
  `clear#Cache`. AdminAuditLog rows for each SQL call and cache clear.
- Entity `darpan.idindex.RecordIdIndexDrop` (OC104) + tenant filter `DARPAN_SCOPE_RECORD_ID_INDEX_DROP`.
- Nullable columns added on boot (no registry row): AuditCheckRun `outsideRulesCount`, `outsideRulesJson` (LONGTEXT);
  AuditFinding `orderLinesOmittedJson` (D11/OC53, MySQL-proven); CliDeviceCode `approvedSignInDate` (OC209).
- Migrations (all ship `enabled="N"`): NSRESTLET_DROP 175, ORPHAN_SCHEMA_DROPS 180, LLM_WORKSPACE_REMOTES 190,
  AGENT_TURN_CONVERSATION_NULLABLE 200, DARPAN_SETTING_VALUE_WIDE 210, RULE_LOGIC_SHAPE_CHECK 230 (report only),
  RETIRED_SEED_ROWS 240 (c139be57, D38).
- Rule-set child stamping EECAs (`RuleChildTenant.eecas.xml`, OC62 step 1).

### Changed
- Contract generator resolves `<implements>` and types containers as declared (S31, OC159); shared reply interfaces
  (`service/common/ReplyInterfaces.xml`, S99-055).
- `sweep_RuleChildTenantStamps_hourly` retired (paused by apply#JobDefaults; RULE_TENANT_STAMPS is the one backfill).
- Chat delivery goes through `NotificationHttp` (pinned host, https, no redirects) for webhooks, the Slack Web API and OAuth
  (S99-067, OC234).
- Compile gate: only generator-made FIELD_COMPARISON rules compile (OC6); `darpan.rules.allowRawDrl` is gone (S99-205b).

### Removed
- Methods: `facade.ReconciliationFacadeServices.run#GenericDiff` (OC21b), `facade.SettingsFacadeServices.get#LlmSettings`,
  `save#LlmSettings` (S27), `list#NsRestletConfigs`, `save#NsRestletConfig` (DAR-BE-424, D31).
- Fields: `systemOptions[].nsRestletConfigId/Label` on saved-run answers, `nsRestletConfigs` on
  `list#AutomationSourceOptions`, `conclusionCounts` on `get#GeneratedOutputDifferences`, `googleChatWebhookUrl` /
  `googleChatConfigured` on chat spaces, `slackConfigured` on `get#SlackInstall`, `cursor`/`nextCursor` on
  `list#SlackChannels`, `username` on `begin#PasskeyFirstSignIn`.
- Entity NsRestletConfig (table dropped by NSRESTLET_DROP); NetSuite inventory-adjustment path (D28); seed files
  ReconciliationInventorySeedData, RunSystemInstance*SeedData, `data/hotfix/NsRestletConfigTableBootstrapData.xml` (S36b).
- `save#RuleSet` (S99-079).

### Fixed
- The sweep's correctness findings (run counts, audit ledger, windows and zones, notifications): see the ledgers and
  `release-notes.md` "User-visible changes".

### Security
- Sessions end on password change/reset and sign-out everywhere (OC39, OC84, OC86, D17); lockout counting under load (OC41,
  OC40', OC208); CLI approval vs. session end (OC209); two-factor setup and requirement (OC76, OC78, OC79); route fences and closed
  servlets (OC213, OC214, OC240); SSRF and reserved ranges (OC87, OC201, OC234); cross-tenant source gates (OC164, OC179,
  OC180, OC212, OC241); view-only limits (OC75, OC200, OC205, OC206); redaction (OC215-OC218, OC239); DoS bounds (OC210,
  OC211, OC219, OC231, OC242, OC243); database query fence (OC203, OC229); Shopify erasure (OC92, OC204, OC232, OC245).

## UI

### Added
- **Duplicated** result group (OC52); "Not covered by any rule" fold (D11); failure banners and status badges on unclean runs
  (OC4, OC11-OC13); "needs a path" rule marker (OC222).

### Changed
- Contract 7 types picked up at the next `npm run sync-contract` (runbook U8). Connection dashboard opens with
  StaticRecordTitle + StaticFactStrip (OC228). Shared `useOutsidePress` (S99-119); focus moves into each dialog on open
  (S99-120).

### Fixed
- Wizard Esc after a detour (OC246); sign-in info tone (OC90); peak calendar opens on the tenant's day; "—" on failed reads
  (OC45).

### Security
- The "Requests and Roadmap" route and its Linear embed are gone (D10): the CSP loses `frame-src https://linear.app`.

## Data and configuration

- Upgrade data: 2,285 records (`upgrade-data-review.md`, ORDERING NOTE in the file).
- darpan-hotwax `HotWaxDataSourceDefinitionsSeedData.xml` (darpan-seed, loads on boot): OMS_ORDERS_GQL_V1 orderItems,
  itemQuantity, fullness flags (S40d, OC224, OC225); the definition stays DRAFT.
- docker-config: every prod pin moves (runbook §3 P6); `webapp_client_ip_header` decision after R10 on UAT.
- GitHub variables to delete after the UI deploy: `VITE_DARPAN_LINEAR_ROADMAP_URL`, `VITE_DARPAN_LINEAR_REQUEST_URL`,
  `VITE_DARPAN_LINEAR_EMBED_ENABLED` (darpan-ui).

## Validation and rollout notes

- Release-cut tests and order: runbook §1 C13-C15. Deploy and migration order: runbook §4 (UAT → prod → SM).

## References

- Wrapper `docs/audits/code-health-2026-11-28/_release-runbook.md`, `_coordinator.md`.
