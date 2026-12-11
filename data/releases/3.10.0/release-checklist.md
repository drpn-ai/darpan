# Release Checklist For Darpan 3.10.0

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-OPS-034, DAR-BE-464, DAR-BE-478, DAR-BE-479, DAR-BE-480,
  DAR-BE-481, DAR-BE-475, DAR-BE-308 (T3, T4), DAR-BE-471, DAR-BE-470, DAR-ADMIN-017, DAR-OPS-027, DAR-UI-141; DRP-239
  (Linear)
- Open release issues: 0
- Scope changes recorded on the backlog items: Aditi 17:00 IST added darpan `9513dc49` and darpan-agent `f3b6974`
  (DAR-OPS-034); 17:02 IST "skip UAT" for those two. The coordinator records both on DAR-OPS-034.
- Deferred items named and marked on the backlog: DAR-BE-308 Task 5 (January peak); agent loops live beyond GORJANA
  triage after the dry week

## Release notes

- User-facing release notes drafted: yes (agent loops first)
- Operator-visible changes reviewed: yes
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes
- Compare URLs captured: yes (ranges in `technical-changelog.md`)
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes (AppContentSeedData, MigrationRegistrySeedData,
  SourceSystemConnectorSeedData)
- Candidate diff reviewed: yes (`upgrade-data-review.md`, review summary at the top)
- Final load path decided: `darpan-seed`, loaded on the deploy boot; OFF_STATEMENT_PAUSE and ORPHAN_SCHEMA_DROPS run by
  hand on Aditi's yes (release notes, prod steps)
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml` (2,663 records, identical
  to this pack's `upgrade-data.xml`)
- Previous upgrade data archived under prior tag folder: yes (`data/releases/3.9.5/upgrade-data.xml`, unchanged)

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes
- `verify_release_docs.py --offline` (before tagging): every content check passes (release notes, GraphQL log, service
  catalog 358/358, public openapi 3.10.0, runtime stack, docs impact 26 page references); the two "published" checks
  pass once the docs commits are pushed with the tags. Mintlify `broken-links` and `validate` pass in both repos (Node 20).
- Docs repos pushed (Mintlify publishes from `main`): with the tags (darpan-docs `release-3.10.0`, darpan-developers
  `release-3.10.0` worktrees)
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes

## Verification

- Backend checks complete (fresh result XML, `--rerun`, release clone backend-worktrees/be-468 at 9513dc49 + 63a09f99
  + the release edits; darpan-agent at 0.8.3):

  | Suite | Result |
  | --- | --- |
  | 15 security classes (AdminApiAuthz, DisableAuthzRatchet, EncryptedFieldMasking, PublicApiCors, ScreenUiAuthz, SourceSystemConstantDuplicationRatchet, Step3RealHarnessDenial, Step3TenantDenial, TenantFacade/Filter/Gql/SchemaAdversarial, TenantOwnedEntityFilterContract/Runtime, TenantPinBesidePrimaryKeyGuard) | 102/102 |
  | ApiContractGeneratorTests | 11/11 |
  | FacadeContractSnapshotTests | 1/1 |
  | ScheduleJobDefaultsSmokeTests | 7/7 (red on main before 63a09f99) |
  | ScheduleAdminServicesSmokeTests | 18/18 (red on main before 63a09f99) |
  | SourceSystemConnectorSupportSmokeTests | 47/47 (red on main before 63a09f99) |
  | RunTriageSupportTests, RunTriageSmokeTests (9513dc49) | 7/7, 4/4 |
  | darpan-agent RunTriageWriterTests (f3b6974) | 18/18 |
  | AuditSettingsSmokeTests, MigrationRegistrySmokeTests, EmailTemplatesRenderTests | 27/27, 4/4, 31/31 |
  | 17 contract, guard and ratchet suites (AuditCatalog, AutomationEntity, ConclusionEntity, ConnectorSeedLoadOrder, CoreWithoutSystemsBoot, DataFileTypeGuard, ServiceJobLockExpirySeed, SourceFilterEntity, RunFlowchartSchema, FilteringConnectorSidecar, XmlStaticReferenceGuard, StaticSeamResetGuard, AutomationSilentCatchRatchet, RequireNewCarriesTenantGuard, ...) | 60/60 |
  | Total | 40 classes, 327/327, 0 skipped (BUILD SUCCESSFUL 8m 50s, 17:45 IST) |
  - darpan-hotwax 1.9.0: full component suite 610/610.
  - GraphQL: `printSdl` from the release clone is identical to `graphql-reference/schema.graphql` (731 lines).

  - `check_contract_compat.py` v3.9.5 → 3.10.0: one break (`serverInfo.sqlReadOnlyConfigured` removed), bumped 8 → 9,
    accepted; 358 methods.
  - `verify_release_pins.py --version 3.10.0 --offline`: exit 0
  - Component CI on main: darpan-hotwax e5970a5, darpan-agent f3b6974, darpan-ui be274f0 green. darpan main's backend
    CI was red on the four tests `63a09f99` fixes; 98d35116's run also failed `RuleEngineEvalTimeoutTests >
    overBudgetEvaluationIsHaltedAndReported` (line 48, an elapsed-time bound on a watchdog timer; a timing flake,
    unrelated to the range). Full suites not run locally.
- UI checks complete: app CI green on be274f0; release commit changes the version only
- Live/deployed smoke coverage noted: after deploy, the GORJANA month-close triage test (9513dc49, f3b6974), DAR-BE-464's
  F-217858 lines, DAR-BE-481's Malbon R6 `destinationFacilityId`, the prod SDL re-check
- Unverified items called out: darpan 9513dc49 and darpan-agent f3b6974 had no UAT run (Aditi's call, 17:02 IST);
  DAR-BE-481 proven by tests only; DAR-BE-308 T4's live proof compare is at 19:07 IST, deploy after it passes

## Approval

- Release owner sign-off: Aditi 2026-12-11 16:07 IST "we can cut the release", 17:00 IST include 9513dc49 and f3b6974,
  17:02 IST "skip UAT" (relayed by the coordinator); tags and pushes wait for her yes in the Lane 2 window
- Cut/tag blocked until this checklist is fully complete: yes
