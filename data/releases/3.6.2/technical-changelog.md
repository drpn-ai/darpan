# Technical Changelog For Darpan 3.6.2

This file is the engineer-facing companion to the user release notes. Keep it curated and diffable.

## Versioning decision

- Patch (3.6.1 → 3.6.2): fixes and small behaviour changes on the 3.6 line, one disabled migration registry row; facade
  contract 7 unchanged (no facade method, entity or GraphQL schema file changed). Two components re-cut as patches:
  shopify-darpan 0.13.2 and darpan-hotwax 1.5.2 (DRP-172, DAR-BE-434); the rest are 0 commits past their 3.6.1 tags.

## Source ranges

- Backend: `v3.6.1..339677f0` (compare `drpn-ai/darpan` `v3.6.1...v3.6.2`)
- UI: `v4.5.3..9d2ef44` (compare `drpn-ai/darpan-ui` `v4.5.3...v4.5.4`)

## Backend

### Added
- 1fc8f170 DRP-161: migration `CHAT_WEBHOOK_URLS` (seq 178, disabled, dry run) for `migrate#ChatSpaceWebhookUrls`, which
  now honours `dryRun` (counts only) and answers `ok, messages, errors` with a count per tenant, never a URL. Test:
  `ChatSpaceWebhookMigrationSmokeTests`.
- 2827c9c9 DAR-BE-428: `SyncPulseSupport` names each order that goes past its allowance while an episode is open ("N more
  past the allowance", oldest first, at most five named). Tests: `SyncPulseChatTests`.

- 23b2e589 DAR-BE-429: migration `PULSE_STALE_EPISODES` (seq 270, disabled, dry run) for
  `pulse.SyncPulseServices.migrate#StaleEpisodes`: ends a pulse episode an earlier peak date left open (posts nothing; the
  dry run lists per tenant and pair, order names only). Tests: `SyncPulseChatTests`.

### Changed
- 3fcd6a88 DAR-BE-426: a sync pulse day reports on itself only: the first pulse of a new peak date closes an earlier date's
  open episode without a post; contiguous peak dates stay one stretch. Tests: `SyncPulseChatTests`, `SyncPulseSupportTests`.

### Fixed
- 41052d1e, 339677f0 DAR-BE-433: a fire held past the run's day by a peak period's sync lag allowance is the next run and no
  longer keeps the audit's run update back (`AuditRunUpdateSupport.stillOwed`, `runDayOf`; `AutomationPeakGate.peakZoneOf`
  non-private). Tests: AuditRunUpdateSmokeTests (4 new).
- 9ba6e4d8 DAR-BE-432: a run card's per-rule mismatch line counts only the rows it reports (hidden rows off). Test:
  RunConclusionSupportTests.
- c98cb68c, 0818aecf DAR-BE-430: a shared read keys a source by its query parameters, not how its metadata text is written;
  an unreadable source metadata is logged, not silently caught (AutomationSilentCatchRatchetTests).
- 34783545 DAR-BE-430: checks refused the read by change share their whole-window read (`AuditSharedReadSupport`,
  `AutomationExecutionSupport`); a refused shared read never stays READING (errorMessage capped at 255). Tests:
  `AuditMorningsSmokeTests`, `AuditSharedReadSupportTests`.
- bb1c54c8 DRP-170: `record#CheckFindings` runs on a 600 s transaction timeout (was the 60 s Bitronix default; Gorjana
  R1's findings write was refused three mornings). Test: `AuditLedgerTransactionTimeoutTest`.
- c6ebd8a2 DAR-BE-392: a finding headline whose template names a value the record lacks falls back to the default headline
  ("<order>: <what is missing>") instead of keeping `{placeholder}` braces (`AuditFindingDocument`, `AuditAutomationSupport`).
  Tests: `AuditDefaultHeadlineTests`, `AuditReportAssemblerSmokeTests`.
- 2eabb912 DAR-BE-392 part 2: "Do this" (`fix.action`) never carries a raw placeholder: an unfillable fix gives way to the
  check's fix, else the stock instruction. Test: `AuditFixActionTests`.
- a3b2cfb5 DAR-UI-169: `fix.verify.passesWhen` = `fillTemplateFully(passesWhenTemplate)`: null when the check has none or
  names a value the finding lacks (was `fillTemplate` with a stock-sentence fallback). The field was already nullable.

### Security
- None.

## Components

- shopify-darpan `v0.13.1..899c8f8` (0.13.2): ea664fa DRP-172 the orders read carries `Order.returnStatus`; 899c8f8
  DAR-BE-434 orders carry a derived `isCancelled` (`cancelledAt` set). Tests: ShopifySourceCatalogAndQueryBuilderTests,
  ShopifyExtractScriptCharacterizationTests, ShopifyOrderFlagsTests (characterization fixtures updated).
- darpan-hotwax `v1.5.1..95c2592` (1.5.2): DAR-BE-434 HotWax orders carry `isCancelled` (`statusId` ORDER_CANCELLED):
  OmsGqlOrderGrainAssembler, OmsGqlQueries, and the `OMS_ORDERS_GQL_V1` row of `HotWaxDataSourceDefinitionsSeedData.xml`.
  Tests: OmsGqlOrderGrainAssemblerTests, OmsGqlQueriesTests.

## UI

### Added
- 9d2ef44 DAR-UI-169: the finding detail's "Do this" block shows "Fixed when · <passesWhen>" under Owner, only when the
  backend sends it (needs darpan >= a3b2cfb5).

### Changed
- 5058303 DRP-162: `npm run dev:stack` refuses a busy 8080/5173 instead of killing the process (developer tooling only).

## Data and configuration

- `data/upgrade-data.xml`: 2 records (DarpanMigration `CHAT_WEBHOOK_URLS` seq 178 and `PULSE_STALE_EPISODES` seq 270,
  both `enabled="N"`), from
  `MigrationRegistrySeedData.xml`. `data/releases/3.6.1/upgrade-data.xml` archives the 3.6.1 root (cmp equal).
- No new setting.
- darpan-hotwax `HotWaxDataSourceDefinitionsSeedData.xml` (darpan-seed): `DataSourceDefinition` `OMS_ORDERS_GQL_V1` changes;
  the boot load upserts it (not copied into darpan's pack; see release-notes "Upgrade data").
- docker-config `docker/prod/Dockerfile`: `DARPAN_REF` v3.6.2, `SHOPIFY_DARPAN_REF` v0.13.2, `DARPAN_HOTWAX_REF` v1.5.2;
  `docker/Dockerfile` tracks `main` (unchanged).

## Validation and rollout notes

- Gate on the release state in an isolated clone (sibling jars rebuilt, `generateApiContract`, `--rerun`, executed, result
  files dated after the run started): the 20 classes of 3.6.1's gate plus the 6 this release's commits touch, listed in
  `release-checklist.md`.
- Rollout: UAT first, then prod (roll 12:03 UTC). Backend before app 4.5.4 ("Fixed when" needs darpan >= a3b2cfb5). On prod:
  `CHAT_WEBHOOK_URLS` enable, `migrations run CHAT_WEBHOOK_URLS --dry-run` (expect 2 spaces, counts per tenant), run; then
  `ORPHAN_SCHEMA_DROPS` dry run and run `--force`. On SM and any env where `ORPHAN_SCHEMA_DROPS` has not run, 178 runs before
  180 with no `--force`. `PULSE_STALE_EPISODES` right after the prod roll, so the 13:02 UTC pulse posts: enable, dry run
  (expect MALBON 100159 only), run.

## References

- Backlog: DAR-REL-007 (the next-release list), DAR-BE-392, DAR-BE-426, DAR-BE-428, DAR-BE-429, DAR-UI-169, DAR-BE-430; Linear DRP-161, DRP-162, DRP-170.
- Release pack: `release-notes.md`, `release-checklist.md`, `docs-impact.md`, `upgrade-data-review.md`, `upgrade-data.xml`.
