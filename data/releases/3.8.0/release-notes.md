# Darpan 3.8.0 Release Notes

Release date: `2026-12-09`

## Scope note

Release `3.8.0` is a minor release. Aditi 2026-12-09 asked for "a hotfix if possible"; the range adds four API methods and
four tables, so she chose 3.8.0 (the 3.2.0 precedent). DAR-OPS-034 (agent loops) ships (Aditi). DAR-BE-418's overdue
DAR-REL-007 box is resolved in this release ("resolve the issue properly").

Cut from UAT build `uat-main-202612091125-d6f4fa8` (docker-config `d6f4fa8`): darpan `08f4cbc2`, darpan-agent `0fed59f`,
darpan-hotwax `df252ef`, shopify-darpan `3a7f8de`, netsuite-darpan `9ff944c`, database-darpan `d74d839`, moqui-gql
`e70a88c`, framework `57b551d` (fork master), runtime `726c3ef`; app-uat ran darpan-ui `ef9fbc0`.

UAT was deployed healthy at 17:13 IST, but AWS's spend limit stopped UAT's database at 17:10 IST
(`AWSServiceRoleForBudgetsSpendLimitMember`, StopDBInstance), so no UAT smoke ran. Aditi 2026-12-09 18:0x IST: "Cut without
UAT look" — the cut rests on focused tests and the clean UAT boot (data loaded, no skipped files).

## Repo targets

- `drpn-ai/darpan` `v3.8.0`; `drpn-ai/darpan-ui` `v4.7.0`.
- Re-cut on their UAT commits: `darpan-hotwax` `v1.7.0`, `shopify-darpan` `v0.15.0`, `netsuite-darpan` `v0.11.0`,
  `database-darpan` `v0.4.4`, `darpan-agent` `v0.7.0`, `moqui-gql` `v1.2.0`.
- Not re-cut: `moqui-rules` (`v0.2.2`; only a licence file since), `moqui-jexl` (`v0.2.2`), `moqui-sftp` (`v1.0.3`).
  Framework stays on fork `master`; runtime pin unchanged.
- `drpn-ai/darpan-docker-config` `v3.8.0`: `docker/prod/Dockerfile` pins move to the tags above. The tag also carries
  `c3dd2b8` (DAR-OPS-038, AWS templates and deploy.sh only; nothing the image builds from).
- `darpan-cli`: a CLI release (`v0.8.0`) carries `71af1be9` (DAR-BE-415 `run wait`).

## User-visible changes

- A run that left records unchecked now ends **Partial** (`AUT_STAT_PARTIAL`), never Done, and Darpan's alerts room gets
  an error line saying why (DAR-BE-415). `darpan run wait` treats Partial like success and says some records were not
  checked; an older CLI exits 5 on it, so update the CLI first.
- New automations are built on rule-set runs only: the wizard no longer offers a mapping run, and creating one on a mapping
  run is refused. `list#AutomationSourceOptions` takes an optional `automationId` (DAR-BE-421).
- Expected rows no longer count in a run's totals (DAR-BE-427); a cause that carries holds its rows' keys and the next run
  reads them again by key, live.
- Shopify orders older than Shopify's 60-day read limit are read whole, through their event, and judged like any order
  (DAR-BE-447). The rebuilt-return pairing is retired.
- A finding closes only when its own statement judged the record clean (DAR-BE-401).
- A finding shows its audit hints, each yes, no or unknown (DAR-BE-349); an audit's new-statement categories and the
  system names come from data (DAR-BE-314).
- Repeated-key sums add decimals exactly (148.4 + 74.2 = 222.6) and mismatches show plain decimals (DAR-BE-416).
- A finding's Fixed when, where, owner and headline follow its cause (DAR-BE-448).
- A HotWax exchange line counts as completed only once its exchange order has shipped (DAR-BE-181); HotWax packed
  shipments are a data-defined read (DAR-BE-154).
- NetSuite queries with linked-record columns are read by change through the linked documents' stamps (DAR-BE-431).
- Query schedule and Unexplained CSV emails never reach a disabled account (DRP-227).
- Festive mascot moments (DAR-UI-182); the winter village shows 15 December to 20 February (DAR-UI-179).

## Operator-visible changes

- New API methods (contract stays `7`, additive): `admin.LoopAdminServices.issue#LoopKey`,
  `facade.RunConclusionFacadeServices.set#ConclusionKind`, `facade.UserPreferenceFacadeServices.get#MyPreference` and
  `store#MyPreference`. Changed: admin `save#ShopifyApiVersion` takes `supported` (`Y`, `N`, `DEFAULT`; DAR-BE-309),
  `get#GeneratedOutputDifferences` takes `expected` and returns `expectedCount`.
- Deleted internal ledger services (none allow-remote): `record#CheckRun`, `record#CheckFindings`,
  `close#ResolvedFindings` (DAR-BE-401, replaced by `record#CheckOutcome`).
- New tables (created on boot): `AdmissionTicket` (DAR-BE-410: run admission survives a restart), `ShopifyApiVersionOverride`,
  `RunTriage`, `TenantConclusionKind`; new fields include `AuditStatement.hintsJson` and the run result's removed-file date.
- DAR-OPS-034: loop apply is off by default (`darpan.loop.apply.enabled=false`); the in-run Unexplained triage runs after an
  automation run for tenants with the agent on, inside each tenant's daily AI budget.
- DAR-BE-418: a Keep summary written before 3.6.1 (no extract identity) now reads as stale: every record kept.
- SFTP hosts are vetted bare and at every connection (DAR-BE-083); upload and schema size limits are server settings
  (DRP-177).
- Deploy order on prod: CLI `v0.8.0` published, then app `v4.7.0`, then the backend. Between app and backend the Audit
  settings new-statement form has no category choices (DAR-BE-314 reads them from the backend).

## Upgrade data

- Generated from the generic seed files against `v3.7.2`: 2,665 records (2,659 mascot content rows from DAR-BE-349's and
  DAR-UI-182's seed, 3 entity filters, 1 enumeration, 2 migration registry rows). Review: `upgrade-data-review.md`.
- Migration rows, both enabled `N`: `MAPPING_TO_RULESET` (seq 290, DAR-BE-421) and `RUN_RESULT_REMOVED_FILES` (seq 300,
  DAR-BE-385).
- Previous current file archived at `data/releases/3.7.2/upgrade-data.xml` (byte-identical to the `v3.7.2` root).

## After the roll (UAT, prod, SM; each on Aditi's go)

- `RUN_RESULT_REMOVED_FILES`: dry run, then run.
- `MAPPING_TO_RULESET`: dry run per tenant, then one tenant a day.

## Verification

- DAR-BE-418 focused: 12 Keep classes, 285 tests (2 fixture failures found and fixed), then `RunConclusionSupportTests`
  68/68 and `KeepArtifactsTests` 15/15.
- Release tree (every component at its UAT commit): `ApiContractGeneratorTests` 11/11; `FacadeContractSnapshotTests`
  regenerated for the three intended changes above (main had been red on it since DAR-BE-427/421).
- Helper runs before their pushes: DAR-BE-401/421 45 classes / 858 tests; netsuite DAR-BE-431 NsLinkedChangedReadTest and
  NsSuiteQl* classes; darpan-ui NetSuiteAuthWorkflowPage 11/11.
- UAT: image built and booted clean; no browser or CLI smoke (database stopped by the spend limit).
- Not run: the full darpan suite (focused tests only, by standing preference).

## Rollback or fallback notes

- Redeploy the `v3.7.2` image (`darpan-docker-config` `v3.7.2`). New tables stay, unused. Do not run the two migrations
  before rolling back; they ship disabled.

## Deferred items

- none from DAR-REL-007 besides its SM-only and tenant-config boxes.
