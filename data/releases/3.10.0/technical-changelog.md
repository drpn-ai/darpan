# Technical Changelog For Darpan 3.10.0

This file is the engineer-facing companion to the user release notes. Keep it curated and diffable.

## Versioning decision

- Minor: API contract 8 -> 9. `check_contract_compat.py` on v3.9.5..9513dc49 reports one break,
  `admin.SystemAdminServices.get#ServerInfo: response field removed: serverInfo.sqlReadOnlyConfigured` (DAR-ADMIN-017);
  `ApiContractGenerator.CONTRACT_VERSION` 9, regenerated (358 methods); the gate passes with the bump.
- darpan-hotwax 1.8.0 -> 1.9.0 (minor): it implements darpan 3.10.0's `PacedTurn` and change readers.
- darpan-agent 0.8.2 -> 0.8.3 (patch): one writer fix, no new service.

## Source ranges

- Backend: darpan `v3.9.5..9513dc49` (19 commits) + `63a09f99` (tests only); darpan-hotwax `v1.8.0..e5970a5` (3);
  darpan-agent `v0.8.2..f3b6974` (1).
- UI: darpan-ui `v4.8.7..be274f0` (2).
- Ops: darpan-docker-config `v3.9.5..92827c8` (5, UAT and alarm infrastructure) + the prod pin commit.

## Backend

### Added
- darpan b790c173 (DAR-BE-478): `AuditSchedule.schedulesFrom` gives an automation the audit's schedule while a
  switched-on statement uses it, else paused; settings' `mixed` and the transfer importer compare against it; turning a
  statement on or off re-applies it. 0f8fa945: migration OFF_STATEMENT_PAUSE (seq 330, dry run, disabled) pauses the
  automations only switched-off statements use, in audits whose schedule is on.
- darpan df98f375 (DAR-BE-308 T3): `limits.sharedPacing` on a data definition; a data-defined GraphQL read takes its
  turn with the pacer registered under that key (`SharedPacing`, `PacedTurn`), in front of its cost bucket. 71e30348:
  an interrupt while waiting hands the turn back. hotwax e9bd7c1: `OmsGqlSharedPacer` registered as HOTWAX by
  `OmsPacingToolFactory` (new `MoquiConf.xml`); sharedPacing HOTWAX on order items, orders, products, returns and packed
  shipments.
- darpan 66456aac (DAR-BE-308 T4): a definition's top-level `changeRead {reader}` reads the window's changed keys
  (`ChangeReaders`); `extract#DataDefinedSource` declares changedSince, changeMarkSince, takeChangeMark,
  changeMarkFromDate and answers changeMark; a definition with no reader refuses with CHANGED_READ_REFUSED (whole-window
  read). hotwax 203bdf5: order items and orders definitions read by change.
- darpan 2dac6654 + hotwax e5970a5 (DAR-BE-481): OMS_RETURNS_GQL `keepFieldsBase` and the returns read keep
  `destinationFacilityId`.
- darpan 87666cbb (DAR-UI-141): mascot seed regenerated (tab-tenant words; 6 route anchors).

### Changed
- darpan 856a19f3 (DAR-ADMIN-017): `get#SqlQueryResult` runs on a fresh pool connection of the app datasource, caller
  transaction suspended, `START TRANSACTION READ ONLY` on MySQL, always rolled back; more refusals (block comments,
  server-wide SHOW, @ variables, sleeps, named locks, SET/USE, H2 file functions, other schemas). `darpan_sql_readonly`
  datasource and `darpan_sql_ro_*` settings removed; `get#ServerInfo` drops `sqlReadOnlyConfigured`.
- darpan 14a698da + b7d70357 (DAR-BE-464): oms-netsuite.drl collects every ProductNotInNetsuite of an order
  (`Product.bySku`, salience -1) into one cause ("SKU x, HotWax product y"); `BrainConclude` returns the items it read
  by finding key (`orderItemsByKey`) and `RunConclusionSupport` adds them to the row's record as `orderItems`.
- darpan 98d35116 (DAR-BE-475): `ConclusionConditionSupport.valuesAt` reads an undotted Collection as its items, an
  empty one as `[null]`.
- darpan d5638da2 (DAR-BE-470): `TenantAccessSupport.runRequireNew` carries the system and requested tenant
  ThreadLocals onto Moqui's new thread; all 35 direct sites go through it (`RequireNewCarriesTenantGuardTests`). A
  guard: a job with no signed-in user reads unscoped either way (local proof, Lane 2, 2026-12-11).
- darpan 2dd314e3 (DAR-BE-471): `StuckRunReaper.afterAuditExecution` (seam, resetForTests) calls
  `AuditRunUpdateSupport.afterExecution` for a reaped execution.
- darpan 8f190201 (DAR-OPS-027): `DARPAN_IMPORT_CHAT_WEBHOOKS=off` keeps a bundle import from writing a chat space's
  webhook.
- darpan 511e8106 (DAR-OPS-034): `LoopKeySupport` refuses `requirePasswordChange=Y`.
- darpan 9513dc49 (DAR-OPS-034): `RunTriageSupport` sends a run an audit check uses only the rows that are open audit
  findings with no cause (written before NOTIFY hands the run over); a run no check uses keeps every Unexplained row.
- darpan-agent f3b6974 (DAR-OPS-034): `RunTriageWriter` refuses a condition value that quotes a record's date (that row
  is asked again); the run-triage prompt asks for 'is set' / 'is blank'.

### Fixed
- darpan a341b655 (DAR-BE-480): `QueryDelivery.webhookTarget` runs `OutboundHttpPolicy.validate` on the built URL; the
  refusal never quotes the URL.

### Removed
- darpan a79291bc + dfeb2857 (DAR-BE-479): `TenantChatSpace.googleChatWebhookUrl` neither read nor written, then out
  of the entity model; CHAT_WEBHOOK_URLS reads the column by SQL where it exists (`LegacyChatWebhookCopy`); retired
  bundle fields dropped unopened on import. CHAT_WEBHOOK_OLD_COLUMN_BLANK (never released) deleted.

### Tests only
- darpan 63a09f99: ScheduleJobDefaultsSmokeTests (JOB_COUNT 15) and ScheduleAdminServicesSmokeTests (13) carry
  DAR-BE-467's `process_PendingFeedback_hourly`; SourceSystemConnectorSupportSmokeTests expects the contract's outputs
  plus `changeMark`.

## UI
- 185f805 (DAR-UI-141): every call names the tab's tenant as `X-Darpan-Tenant`.
- be274f0 (DRP-239): the insight input sentence reads as one sentence.

## Data and configuration

- 2,663 upgrade records (`upgrade-data-review.md`): 2,660 app content, 2 `DarpanMigration`, 1 `SourceSystemConnector`.
- Schema: `TenantChatSpace.googleChatWebhookUrl` leaves the model; ORPHAN_SCHEMA_DROPS drops the column on Aditi's yes.
- Config: `darpan_sql_ro_*` settings removed; `DARPAN_IMPORT_CHAT_WEBHOOKS` env added (DAR-OPS-027).

## Validation and rollout notes

- Release gate in `release-checklist.md` (40 classes, 327/327). darpan 9513dc49 and darpan-agent f3b6974 skip UAT on
  Aditi's call (17:02 IST); the GORJANA month-close triage test after the deploy is their live proof.
- Deploy after DAR-BE-308 T4's 19:07 IST live compare passes; prod steps in order in `release-notes.md`.

## References

- darpan `v3.9.5...v3.10.0`, darpan-hotwax `v1.8.0...v1.9.0`, darpan-agent `v0.8.2...v0.8.3`, darpan-ui
  `v4.8.7...v4.8.8`, darpan-docker-config `v3.9.5...v3.10.0` on github.com/drpn-ai.
- Backlog DAR-OPS-034, DAR-BE-464, DAR-BE-478, DAR-BE-479, DAR-BE-480, DAR-BE-481, DAR-BE-475, DAR-BE-308, DAR-BE-471,
  DAR-BE-470, DAR-ADMIN-017, DAR-OPS-027, DAR-UI-141; Linear DRP-239.
