# Release Checklist For Darpan 3.6.2

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md` and Linear): DAR-BE-392, DAR-BE-426, DAR-BE-428, DAR-BE-429, DAR-UI-169, DRP-161, DRP-170, DAR-BE-430,
  DAR-BE-432, DAR-BE-433, DAR-BE-434, DRP-162, DRP-172, DAR-REL-007.
- Open release issues: 0
- Scope: darpan `main` at `339677f0`, shopify-darpan `899c8f8` (0.13.2), darpan-hotwax `95c2592` (1.5.2), darpan-ui `9d2ef44`
  (4.5.4, not main) (Coordinator 12:33 UTC; Aditi: "yes start the cut, aim for 15:03"). Other components not re-cut.
- Deferred items named on the backlog: the DAR-BE-418 stale switch (not built; DAR-REL-007 box stays open); darpan-cli
  0.7.3 (Coordinator, after the roll); DRP-168, DRP-169 (filed, not built).

## Release notes

- User-facing release notes drafted: `release-notes.md` "User-visible changes", from the unticked DAR-REL-007 release-note
  boxes (DAR-BE-392 ×2, DAR-BE-426, DAR-BE-428) and DAR-UI-169; the public entry folds into the 3.6 section of darpan-docs
  `releases/updates.mdx` (Session 025).
- Operator-visible changes reviewed: `release-notes.md` "Operator-visible changes" (Darpan team only, D21).
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes, `technical-changelog.md`.
- Compare URLs captured: darpan `v3.6.1...v3.6.2`, darpan-ui `v4.5.3...v4.5.4`.
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes; generated from `data/*.xml`, nothing hand-authored.
- Candidate diff reviewed: 1 darpan-seed file (MigrationRegistrySeedData), 2 records (CHAT_WEBHOOK_URLS 178,
  PULSE_STALE_EPISODES 270, both `enabled="N"`).
- Final load path decided: the image's boot load of every darpan-seed file (entrypoint `DARPAN_LOAD_UPGRADE_DATA` default Y).
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: `data/releases/3.6.1/upgrade-data.xml`, byte-identical to the
  `v3.6.1` root (cmp before generate).

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes, one row per shipped item (Session 025).
- `verify_release_docs.py --version 3.6.2` exit status (before tagging): run by Session 025 against a stack serving the
  release state; the "published" checks pass once its docs commits are pushed after the tags.
- Docs repos pushed (Mintlify publishes from `main`): Session 025, after the code tags, on Aditi's OK.
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/rest/s1/graphql/sdl`) owed: yes, after the prod roll.

## Verification

- Backend checks complete: in an isolated `cp -c` clone at the release state (darpan `339677f0` + this release commit,
  shopify-darpan `899c8f8` + 0.13.2, darpan-hotwax `95c2592` + 1.5.2), the eight sibling jars rebuilt, then
  `generateApiContract`, then `--rerun`, every result file dated after the run started (12:37-12:39 UTC):
  darpan 32 classes, 302 tests, 0 failures, 0 errors, 0 skipped: ApiContractGeneratorTests 11, FacadeContractSnapshotTests 1,
  CliMethodAllowlistTests 8, TenantOwnedEntityFilterContractTests 6, DisableAuthzRatchetTest 3,
  SourceSystemConstantDuplicationRatchetTest 1, TenantPinBesidePrimaryKeyGuardTest 3, AppContentRulesTests 11,
  MigrationRegistry/Prereq/Supervisor/Status 4/4/4/2, AutomationEntityContractTests 10, AutomationSilentCatchRatchetTests 1,
  LegacyCanReadOrdersRatchetTest 2, ScheduleJobDefaultsSmokeTests 7, XmlStaticReferenceGuardTest 2, StaticSeamResetGuardTests 5,
  MoquiJexl/MoquiRules seed mirrors 1/1, ChatSpaceWebhookMigrationSmokeTests 4, AuditDefaultHeadlineTests 5,
  AuditFixActionTests 4, AuditReportAssemblerSmokeTests 54, SyncPulseChatTests 34, SyncPulseSupportTests 15,
  AuditLedgerServicesSmokeTests 14, AuditLedgerTransactionTimeoutTest 1, AuditMorningsSmokeTests 7,
  AuditSharedReadSupportTests 3, AuditRunUpdateSmokeTests 19, RunConclusionSupportTests 55.
  shopify-darpan 57 tests (ShopifySourceCatalogAndQueryBuilderTests 26, ShopifyExtractScriptCharacterizationTests 28,
  ShopifyOrderFlagsTests 3); darpan-hotwax 46 tests (OmsGqlOrderGrainAssemblerTests 21, OmsGqlQueriesTests 25); 0 failures.
  `generateApiContract` output differs from `339677f0` only in `info.version`.
- UI checks complete: darpan-ui CI at `9d2ef44` (v4.5.4 is tagged there, not on main); the 4.5.4 commit changes only the version keys. Full `npm run check` not
  run (focused-tests rule).
- Component suites: shopify-darpan and darpan-hotwax touched suites in the gate (below); the other components are unchanged.
- Unverified items called out: `verify_release_pins.py` offline before the tags; its remote checks run in `push-and-tag.sh`
  after the tags are pushed.

## Approval

- Release owner sign-off: Aditi 2026-11-30 via the Coordinator ("Proper 3.6.2").
- Cut/tag blocked until this checklist is fully complete: yes; `verify_release_pins.py --version 3.6.2` must exit 0 before the
  docker-config tag.
