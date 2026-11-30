# Darpan 3.6.2 Release Notes

Release date: PENDING (cut prepared 2026-11-30 by Backend 001 for the Coordinator; Aditi 12:33 UTC "start the cut, aim for 15:03"; tags at the Coordinator's GO)

## Scope note

- **Patch on the 3.6 line** (Aditi 2026-11-30: "Proper 3.6.2"; "include all changes up to the point when the cut is needed to
  be on time"). 3.6.2 = `v3.6.1` + everything on darpan `main` at the freeze: `339677f0` (15 commits), with shopify-darpan `0.13.2` and darpan-hotwax `1.5.2` (DRP-172,
  DAR-BE-434). Every other component is 0 commits past its 3.6.1 tag and is not re-cut.
- Items: DRP-161, DAR-BE-392 (headline and "Do this"), DAR-UI-169, DAR-BE-426, DAR-BE-428, DAR-BE-429, DRP-170, DAR-BE-430, DAR-BE-432,
  DAR-BE-433, DAR-BE-434, DRP-172.
- **Facade contract 7, unchanged** (no facade method, entity or GraphQL file changed; DAR-BE-429's
  `pulse.SyncPulseServices.migrate#StaleEpisodes` is an internal migration service, not a facade method).
- **Upgrade data**: darpan's pack holds 2 records, the migration registry rows `CHAT_WEBHOOK_URLS` (seq 178) and
  `PULSE_STALE_EPISODES` (seq 270), both shipping disabled. darpan-hotwax 1.5.2 changes one row of its own darpan-seed file
  (`HotWaxDataSourceDefinitionsSeedData.xml`: `DataSourceDefinition` `OMS_ORDERS_GQL_V1` gains `isCancelled`). The boot load
  upserts every darpan-seed file of every component, so all three reach prod on the roll (see "Upgrade data").
- **App** `v4.5.4` (from `v4.5.3`, on `9d2ef44`, not darpan-ui main): DAR-UI-169 "Fixed when" on the finding detail (needs
  this backend), DRP-162 (dev only). DAR-UI-170 (`21905b4`) waits for the next app release (its browser look is owed).
- **CLI**: unchanged in this cut (0.7.3 is the Coordinator's, after the prod roll).
- Public notes fold into the one 3.6 section of darpan-docs `releases/updates.mdx` (hotfix consolidation). No GitHub
  release pages.

## Repo targets

| Repo | From | To |
| --- | --- | --- |
| `drpn-ai/darpan` | `v3.6.1` | `v3.6.2` (release commit on `339677f0`) |
| `drpn-ai/darpan-hotwax` | `v1.5.1` | `v1.5.2` (release commit on `95c2592`: DAR-BE-434 isCancelled + the OMS_ORDERS_GQL_V1 seed row) |
| `drpn-ai/shopify-darpan` | `v0.13.1` | `v0.13.2` (release commit on `899c8f8`: DRP-172 returnStatus, DAR-BE-434 isCancelled) |
| `drpn-ai/netsuite-darpan` | `v0.9.1` | unchanged (0 commits) |
| `drpn-ai/database-darpan` | `v0.4.3` | unchanged (0 commits) |
| `drpn-ai/darpan-agent` | `v0.5.3` | unchanged (0 commits) |
| `drpn-ai/moqui-gql` | `v1.1.3` | unchanged (0 commits) |
| `drpn-ai/moqui-rules` | `v0.2.2` | unchanged (0 commits) |
| `drpn-ai/moqui-jexl` | `v0.2.2` | unchanged (0 commits) |
| `drpn-ai/darpan-ui` | `v4.5.3` | `v4.5.4` (release commit on `9d2ef44`) |
| `drpn-ai/darpan-docker-config` | `v3.6.1` | `v3.6.2` (`DARPAN_REF`, `SHOPIFY_DARPAN_REF`, `DARPAN_HOTWAX_REF` move) |

## User-visible changes

Client-facing: the public `releases/updates.mdx` 3.6 section and the release email are written from this section. Plain
words. No API call counts, read tallies, cost or alerts-room changes (Darpan team only, D21).

### Audit findings
- A finding whose check's headline names a value the record doesn't have (a total on an order missing from one system) now
  reads "<order>: <what is missing>" instead of showing a placeholder such as {file1Value}. (DAR-BE-392)
- A finding's "Do this" never shows a placeholder it cannot fill: a fix that names a value the finding doesn't have gives way
  to the check's own fix, else the stock instruction. (DAR-BE-392)
- The finding detail says when the check closes it: one line under Owner, "Fixed when · <the check's own line>", shown only
  when the check has that line and the finding has every value it names. (DAR-UI-169)

### Audit runs
- Big audit checks no longer fail to record their findings when the write takes over a minute. (DRP-170)
- Audit checks that read the same NetSuite query over the same window share one read even when it can't be read by what
  changed, and however their source was saved, and a refused read no longer leaves the checks waiting on it stuck.
  (DAR-BE-430)
- During a peak period whose sync lag allowance holds the audit's checks a day, the audit's run update goes out again once
  the morning's checks finish (it was held back waiting for the next day's run). (DAR-BE-433)

### Run messages
- A run-completed message's per-rule mismatch lines now count only the rows the run reports: rows a cause hides come off
  their rule's line as they already came off the total. (DAR-BE-432)

### Sync pulses
- A sync pulse reports on its own day only. The first pulse of a new peak date closes what an earlier date left open, without
  a post: those late orders are left to the daily check, so a caught-up card counts only that day's findings. (Back-to-back
  peak dates such as Dec 24-25 pulse through midnight and stay one stretch.) (DAR-BE-426)
- A sync pulse now names each order that goes past its allowance while the pair is already late: "HotWax → NetSuite orders:
  2 more past the 6h allowance: #955458, #955460 (7 in all)", oldest first, at most five named. Before, only the first late
  order of an episode was named and later ones raised a silent count. (DAR-BE-428)

## Operator-visible changes

Darpan team only (internal pack). Never in client notes.

- DRP-161: `migrate#ChatSpaceWebhookUrls` is registered as migration `CHAT_WEBHOOK_URLS` (seq 178, `enabled="N"`,
  `supportsDryRun="Y"`). Its dry run now writes nothing (before, the service ignored `dryRun` and copied) and its message
  names a count per tenant, never a URL. On prod: enable, dry run (expect 2 spaces), run; then `ORPHAN_SCHEMA_DROPS` dry run
  and run with `--force` to drop `TENANT_CHAT_SPACE.GOOGLE_CHAT_WEBHOOK_URL` (it already ran there). On SM and any env where
  `ORPHAN_SCHEMA_DROPS` has not run, 178 runs before 180 and no `--force` is needed.
- DAR-BE-433: `AuditRunUpdateSupport.stillOwed` takes the run's day (send's reportDate, else today in the tenant's peak
  zone; any java.util.Date, via `runDayOf`): a fire held to start after that day is the next run and no longer keeps the
  update back (GORJANA: no month-close update since 24 Nov, its peak periods' 1440-minute allowance). A hold within the day
  still waits. `AutomationPeakGate.peakZoneOf` is no longer private. Tests: `AuditRunUpdateSmokeTests` (4 new).
- DAR-BE-432: a run card's per-rule mismatch line counts only reported rows (hidden rows off). Test: `RunConclusionSupportTests`.
- DRP-172 (shopify-darpan 0.13.2): the Shopify orders read carries `Order.returnStatus`. After the roll, on Aditi's yes per
  write: GORJANA's "Exchange waits for its return" cause on RS_100016 (EXPECTED) and RS_100013 (HIDE) (DAR-REL-007 box).
- DAR-BE-434 (shopify-darpan 0.13.2, darpan-hotwax 1.5.2): both orders reads carry a derived `isCancelled` (Shopify
  `cancelledAt` set; HotWax `statusId` ORDER_CANCELLED, through the `OMS_ORDERS_GQL_V1` definition row) for RAILS R13. R13's
  config is a separate prod write after the roll, on Aditi's yes.
- DAR-BE-430 (second commit c98cb68c, 0818aecf): a shared read keys a source by its query parameters, not how its metadata
  text is written; an unreadable source metadata is logged, never silently caught.
- DAR-BE-430: checks whose read is refused by change (`AuditSharedReadSupport`) share one whole-window read of the same
  query and window instead of each reading it; a refused shared read never stays `READING` (the row ends refused, its
  `errorMessage` capped at 255), so the checks waiting on it move on. Needed live for Gorjana's speed config (A); the
  netsuite-darpan part (C) is not in this release. No schema or data change. Tests: `AuditMorningsSmokeTests`,
  `AuditSharedReadSupportTests`.
- DRP-170: `audit.AuditLedgerServices.record#CheckFindings` runs with `transaction-timeout="600"` (was the 60 s Bitronix
  default, which refused Gorjana R1's write three mornings running). No schema or data change. Test:
  `AuditLedgerTransactionTimeoutTest`.
- DAR-BE-429: Sync pulse: migration `PULSE_STALE_EPISODES` (seq 270, `enabled="N"`, dry run;
  `pulse.SyncPulseServices.migrate#StaleEpisodes`) ends a chat episode an earlier peak date left open, so a pair silent since
  a past peak day posts its current late orders again. It posts nothing itself; the dry run lists per tenant and pair what
  it would end and close (order names only). On prod, right after the roll so the 13:02 UTC pulse posts: enable, dry run
  (expect MALBON 100159 only), run. Idempotent.
- DAR-BE-392 / DAR-UI-169: `AuditFindingDocument` fills a headline, a fix and `fix.verify.passesWhen` with
  `fillTemplateFully` (null when a placeholder has no value); `passesWhen` is null when the check has no line. The app's
  "Fixed when" line needs darpan >= a3b2cfb5 (an older backend sends a stock sentence): roll the backend before app 4.5.4.
- DAR-BE-426 / DAR-BE-428: `SyncPulseSupport` closes an earlier peak date's open episode quietly at the first pulse of a new
  date (contiguous peak dates stay one stretch) and names newly late orders while an episode is open.

## Upgrade data

- 2 records from 1 darpan-seed file (`release_preflight.py generate --backend-previous-ref v3.6.1` in an isolated clone of
  `origin/main` at `339677f0`; no darpan seed file changed after `23b2e589`, so the pack equals the one generated there):
  `darpan.migration.DarpanMigration` `CHAT_WEBHOOK_URLS` (seq 178) and `PULSE_STALE_EPISODES` (seq 270), both `enabled="N"`.
- Component seed (darpan-hotwax 1.5.2, DAR-BE-434): `data/HotWaxDataSourceDefinitionsSeedData.xml` (type `darpan-seed`), one
  row changed: `darpan.datasource.DataSourceDefinition` `OMS_ORDERS_GQL_V1` (its JSON gains the derived `isCancelled` step,
  its field list and required read fields). It is NOT copied into darpan's pack: it is HotWax-specific and its source of truth
  is darpan-hotwax (DAR-BE-176), and the pack is generated from darpan's own data. It reaches prod the same way: the image's
  boot load (`loadDarpanUpgradeData`, `DARPAN_LOAD_UPGRADE_DATA` default Y, `-Ptypes=darpan-seed`, no location) loads every
  darpan-seed file of every component as an upsert (createOrUpdate), so the row is rewritten on the first boot of the
  darpan-hotwax v1.5.2 image. DataSourceDefinition carries no edit mark, so nothing on prod keeps the old row. Check after
  the roll: the next RAILS HotWax orders read carries isCancelled (`darpan audit extracts`).
- No FK ordering concern (registry rows only, no prerequisite rows). No `seed`-type brain file changed.
- Previous archived: `data/releases/3.6.1/upgrade-data.xml` equals the `v3.6.1` root (cmp). Loaded at boot (entrypoint
  `DARPAN_LOAD_UPGRADE_DATA` default Y); a seed load keeps the rows disabled.

## Verification

- `release-checklist.md`.

## Deferred items

- DAR-BE-418 stale switch (`KeepArtifacts.ACCEPT_UNIDENTIFIED = false`, the test's stale assertion, the OC10 guard): due in
  "the release after" the one carrying darpan >= 369281a6 (3.6.1), but not built; not on main, so not in 3.6.2. Stays an
  open DAR-REL-007 box for the next release.
- darpan-cli 0.7.3 (DRP-163/164): the Coordinator's, after the prod roll.
- DRP-168 / DRP-169 (re-check by key on the completed-returns read; a re-check's retry sending the day's run update): filed
  2026-11-30, not built (DRP-169's retry-keeps-auditVerifyKeys needs the keys on the execution row).
- DAR-UI-170 (darpan-ui 21905b4): the next app release, after its browser look.
- netsuite-darpan part C of the Gorjana speed work: next release.
- RAILS R13 config (DAR-BE-434) and GORJANA's DRP-172 cause: prod writes after the roll, on Aditi's yes.

## Rollback or fallback notes

- Roll back by redeploying `v3.6.1` (docker-config `v3.6.1`). The two registry rows stay; they are disabled unless enabled, and
  PULSE_STALE_EPISODES names a service 3.6.1 does not have, so leave it disabled on a rollback. If it has run, the copied `webhookUrl` values stay valid on
  3.6.1, which reads `webhookUrl`. App 4.5.4 on a 3.6.1 backend shows "Fixed when" with 3.6.1's stock sentence: roll the
  app back to 4.5.3 with it. shopify-darpan and darpan-hotwax roll back with it (docker-config v3.6.1 pins v0.13.1 and
  v1.5.1); the OMS_ORDERS_GQL_V1 row keeps isCancelled (one more derived field on the orders read, which no 3.6.1 check reads).
