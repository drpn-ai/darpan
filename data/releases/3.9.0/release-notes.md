# Darpan 3.9.0 Release Notes

Release date: `2026-12-10`

## Scope note

Release `3.9.0` is a minor release, cut from `main` on 2026-12-10. Aditi first asked for a hotfix, then: "i thought we
were doing a minor release because of the amount of changes". It removes one API method, adds three connector columns and a
Shopify read, and renames two features. It also carries the Insight/Routine rename (DAR-UI-184), audit findings named by
their Shopify order name (DAR-UI-186), the sign-in email tables (DAR-BE-461), the CLI approve step without Deny
(DAR-UI-185), and the backlog-cleanup crew's data-as-config moves (DAR-BE-311, DAR-BE-312, DAR-BE-177 slice A).

Agent work: no agent PR is open on any release repo, and the DAR-OPS-034 session confirmed it has nothing unpushed (its
image parts shipped in 3.8.0; its AWS loop stacks are not part of an image). The agent-authored commit on main since
3.8.0, `392e177` on darpan-agent (DAR-UI-184 wording), ships here as `darpan-agent` `v0.8.0`.

No UAT step: UAT's database has been stopped since 2026-12-09 (spend limit), and Aditi said to go to prod directly. The
cut rests on focused tests on the release tree and green CI on `main`.

The contract removes one method (`deny#CliLogin`), so the facade contract version moves 7 -> 8. App 4.8.0 never calls
the method; the backend and app deploy together.

## Repo targets

- `drpn-ai/darpan` `v3.9.0` (main `f44968ee` + the release commit); `drpn-ai/darpan-ui` `v4.8.0` (main `e62f041` + the
  version commit).
- Re-cut: `darpan-hotwax` `v1.8.0` (`fe7e01b` + a test-fake fix), `shopify-darpan` `v0.16.0` (`f4af89a`),
  `netsuite-darpan` `v0.12.0` (`ed611a8`), `darpan-agent` `v0.8.0` (`392e177`).
- Not re-cut: `database-darpan` (`v0.4.4`, no commits), `moqui-gql` (`v1.2.0`, no commits), `moqui-rules` (`v0.2.2`; only
  the licence file since), `moqui-jexl` (`v0.2.2`), `moqui-sftp` (`v1.0.3`). Framework stays on fork `master`; runtime pin
  unchanged.
- `drpn-ai/darpan-docker-config` `v3.9.0`: `docker/prod/Dockerfile` pins move to the tags above. The tag also carries
  `e455682` (DAR-OPS-034 loop templates under `aws/`; nothing the image builds from).
- `darpan-cli`: no CLI release in this cut (the "cancelled in the browser" message, `e065a4f0`, waits for the next one).

## User-visible changes

- Queries are now Insights (`/insights`) and Automations are Routines (`/routines`). Every old address redirects; the
  app, emails, chat cards, mascot and agent use the new words (DAR-UI-184).
- An audit finding names its order by its Shopify order name: each findings-list row is the order name alone, and the
  finding header names it once (DAR-UI-186). A finding about no order keeps its short subject.
- The tenant welcome email shows its sign-in facts in a small table; the new-device and CLI sign-in notices use the same
  table; the password reset email centres its code (DAR-BE-461).
- The CLI approve step says how long the CLI stays signed in and no longer offers Deny; an unapproved code expires
  (DAR-UI-185).
- In an audit, a brain cause's own outcome (Expected, Hide, owner) decides its findings the way a tree rule does
  (DAR-BE-462).
- Shopify gains a product variants read (the whole catalogue), for the coming catalog chain check (DAR-BE-035).

## Operator-visible changes

- API: `facade.CliAuthFacadeServices.deny#CliLogin` is removed; facade contract version 8.
- `SourceSystemConnector` gains `queryTemplateFieldsJson` and `lifecycleVocabularyJson` (set by netsuite-darpan's seed;
  DAR-BE-311) and `connectionFieldsServiceName` (DAR-BE-035). Columns are added on boot.
- The run chat message's lines are copy data under the `DARPAN_RUN_VOICE` template, editable in the admin email editor
  (DAR-BE-312).
- Darpan core boots without the system components: the Shopify and HotWax tenant filter rows and config-version ECAs now
  live in shopify-darpan and darpan-hotwax, with the same ids (DAR-BE-177 slice A).
- The admin SQL window refuses `KNOWN_DEVICE` and `RUN_TRIAGE` (DRP-222).
- Deploy order: app `v4.8.0` and the backend together (the app no longer calls `deny#CliLogin`; the backend no longer
  serves it). A roll waits for no live runs.

## Upgrade data

- Generated from the generic seed files against `v3.8.0`: 2,702 records (2,653 mascot content and route rows for the
  rename and the CLI approve hints, 43 email copy blocks, 3 email templates, 1 email server, 1 content seed mark, 1
  migration row). Review: `upgrade-data-review.md`.
- Migration row `RETIRED_WELCOME_BLOCKS` (seq 310, enabled `N`, dry run supported) deletes the tenant welcome's three
  retired copy blocks.
- Seeds write only `default*` columns, so admin edits to copy survive.
- Loaded on boot (darpan-seed upgrade file). Previous current file archived at `data/releases/3.8.0/upgrade-data.xml`,
  byte-identical to the `v3.8.0` root.

## After the roll (prod; each on Aditi's go)

- `RETIRED_WELCOME_BLOCKS`: dry run, then run.
- `RETIRED_SEED_ROWS` with `--force`: dry run, then run (the three retired CLI approve hints).
- Browser look: an order finding shows its order name; Cmd+K, the dashboard, an insight page, a routine page and an old
  `/queries` link.
- Check prod for admin-edited copy that still says automation or query.

## Verification

- Release tree, `--rerun`, fresh result XML: ApiContractGeneratorTests 11/11, FacadeContractSnapshotTests 1/1 (snapshot
  regenerated: only `deny#CliLogin` removed, 241 -> 240 services), TenantOwnedEntityFilterContractTests 6/6,
  DisableAuthzRatchetTest 3/3, SourceSystemConstantDuplicationRatchetTest 1/1, TenantPinBesidePrimaryKeyGuardTest 3/3,
  ScheduleJobDefaultsSmokeTests 7/7, ServiceJobLockExpirySeedTests 1/1, DataFileTypeGuardTests 1/1,
  ConnectorSeedLoadOrderContractTests 1/1, AuditCatalogContractTests 3/3, XmlStaticReferenceGuardTest 2/2,
  StaticSeamResetGuardTests 5/5.
- `check_contract_compat.py` v3.8.0 -> release: one break, accepted with the bump to 8.
- darpan-hotwax: HotWaxOmsRestSourceConfigFacadeSmokeTests 17/17 after the test-fake fix (main had been red on one test
  since DAR-BE-181, including the v1.7.0 tag).
- Before their pushes: DAR-BE-312 127 tests, DAR-BE-311 37 + 144 tests, DAR-BE-177 106 tests; darpan-ui audit specs 152,
  guard specs 118, type-check and lint clean.
- CI on `main`: darpan-ui, netsuite-darpan, darpan-agent green; darpan backend CI and shopify-darpan were running at the
  cut (see the checklist).
- Not run: full suites (focused tests only, by standing preference); no UAT or browser smoke before prod.

## Deferred items

- DAR-BE-311 slices 2, 4, 5; DAR-BE-312 slices 2-4; DAR-BE-308 T2-T4; DAR-BE-177 later slices.
- CLI release for `e065a4f0`.

## Rollback or fallback notes

- Redeploy the `v3.8.0` image (`prod-v3.8.0-202612091303-5f5dbca`) and app `v4.7.0` together. Added columns stay unused.
  Do not run `RETIRED_WELCOME_BLOCKS` or `RETIRED_SEED_ROWS` before deciding to keep 3.9.0.
