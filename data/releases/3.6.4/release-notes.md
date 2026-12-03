# Darpan 3.6.4 Release Notes

Release date: `2026-12-02`

## Scope note

Release `3.6.4` is a backend patch on 3.6. Aditi 2026-12-02 chose "go to prod with the release now" for the Gorjana
backordered-SKU query (DAR-BE-449), then "Full release from main". So it carries every commit on `main` since `v3.6.3`:
query after-audit schedules and finding record fields (DAR-BE-449), faster NetSuite reads by id range (DAR-BE-443),
findings that cannot close or are handed off made visible (DAR-BE-444, DRP-182), nothing left unchecked by a cap
(DAR-BE-447), the HotWax return total for credit-memo checks (DAR-BE-445), return findings' sales channel (DAR-BE-446),
Dolls Kill exchanges checked one by one (DAR-BE-441), a past period's audit page (DAR-BE-442) and the config transfer
length check (DAR-ADMIN-019). Aditi 2026-12-03 added the fix for queries run by hand (DRP-187).

Deferred: the darpan-ui Queries page work for after-audit schedules (DRP-186); the tenant config changes each item
owes after the deploy (listed under "After the deploy").

## Repo targets

- Backend repo: `drpn-ai/darpan` `main`, tag `v3.6.4`.
- Components re-cut: `drpn-ai/darpan-hotwax` `v1.5.3`, `drpn-ai/shopify-darpan` `v0.13.4`, `drpn-ai/netsuite-darpan`
  `v0.9.2`, `drpn-ai/darpan-agent` `v0.5.5`.
- Not re-cut: `database-darpan` (`v0.4.3`, licence file only), `moqui-gql` (`v1.1.4`), `moqui-jexl` (`v0.2.2`),
  `moqui-rules` (`v0.2.2`): unchanged. Framework `master` and moqui-runtime `726c3ef7` unchanged since 3.6.3.
- `drpn-ai/darpan-docker-config` `v3.6.4`: `docker/prod/Dockerfile` pins the five re-cut tags.
- UI: not included (the prod app stays on its current tag).

## User-visible changes

- A saved query's **Run**, and running a query from the CLI, answer again instead of stopping with an error
  (DRP-187).
- A query can run after an audit instead of at a time: each time the audit's run is done, the query runs once and
  sends its answer. A query that reads audit findings can also read each finding's order, SKU, location and
  backordered items.
- Re-checking older findings says how many it has not reached yet, and "Re-check all" checks every batch, not only the
  first 1,000 orders of each automation.
- An audit says so when a check can never close some of its findings, or when one statement hands rows to another
  that never reports them.
- Nothing is left unjudged by a cap: return presence looks up every candidate order, the exchange sweep and the
  completed-returns read go to the last page, and a failed lookup is asked once more before a side reads partial.
- Gorjana's credit-memo check compares the memo with the HotWax return total (cancelled items and Shopify's refund
  bookkeeping left out, the gift-card part netted).
- Return findings show the sales channel and channel of the order the return came from.
- Dolls Kill's Shopify completed-returns read can write one row per exchange, so exchanges are checked one by one.
- A past period's audit page opens on its latest report, and its findings list can be read as of a day.
- NetSuite reads by id range: about one second a page instead of twelve on a month of sales lines.

## Operator-visible changes

- New table `AuditHandOff` (tenant-scoped, EntityFilter `DARPAN_SCOPE_AUD_HAND_OFF`) and new nullable columns:
  `UserScriptDeployment.afterAuditId` and `lastAuditRunStamp`, `AuditCheckRun.unclosableCount`, and
  `RuleSetConclusionRule.ownerCheckCode`. All are created by the first boot. No migration.
- `save#TenantQuerySchedule` takes `afterAuditId`. Such a schedule stores a cron that never comes due, and the audit
  run's update makes it due once per run.
- `get#AuditRecheckProgress` answers `notChecked`. `save#RunConclusions` nodes take `owner`.
- Automation sync status compares a run side's extract options.
- A config transfer plan refuses a value too long for its column (`VALUE_TOO_LONG`) instead of failing at apply.
- A rule that cannot run fails the compile instead of being skipped.
- `OMS_RETURNS_GQL` offers `returnGrandTotal`, `returnGiftCardRefund`, `returnMemoTotal`, `returnRefundDiscrepancy`
  and `orderSalesChannelEnumId`. `SHOPIFY_RETURN_REFS` `completedReturns` offers `exchangedEach`.
- API contract stays at `7`: 349 methods, no new ones, fields added as above.

## Rollback or fallback notes

- Redeploy the `v3.6.3` image (`darpan-docker-config` `v3.6.3`). No migration runs, so nothing to undo: the new table
  and columns stay and are ignored. An after-audit query schedule never fires on 3.6.3 (its stored cron is 2099).

## Upgrade data

- Generated from the generic seed files against `v3.6.3`. Nothing hand-authored.
- Current upgrade file: `runtime/component/darpan/data/upgrade-data.xml`. It holds the `AuditHandOff` EntityFilter, the
  `SHOPIFY_RETURN_REFS` connector row, five `OMS_RETURNS_GQL` connector fields, one mascot text edit
  (`graphqlApiKeyExpireDays`), and the regenerated seed marks of the other `AppContentEntry`/`AppRoute`/`AppRouteAnchor`
  rows.
- Main's `data/upgrade-data.xml` had DAR-BE-445/446 rows appended by hand after `v3.6.3`. The generated file carries
  the same rows from their seed file.
- Release-pack mirror: `upgrade-data.xml`. Candidate review: `upgrade-data-review.md`.
- Previous current file: `data/releases/3.6.3/upgrade-data.xml`, byte-identical to the `v3.6.3` root, kept as is.
- Load path: the image's boot load of every darpan-seed file (`DARPAN_LOAD_UPGRADE_DATA=Y`, the prod default).

## Verification

- Release gate in an isolated clone at the release state: see `release-checklist.md` "Verification".
- `verify_release_pins.py --version 3.6.4` before the docker-config tag.
- After the deploy: the Gorjana backordered-SKU query answers a preview (DRP-187) before its schedule is saved; the
  first Gorjana morning's NetSuite step times against 115/115/186 minutes (DAR-BE-443); the
  Gorjana backordered-SKU query's after-audit schedule fires after the month-close audit (DAR-BE-449).

## After the deploy (tenant config, each on Aditi's yes)

- DAR-BE-441: DOLLS_KILL RS_100007 re-keyed by config transfer and automation 100118 synced.
- DAR-BE-444: Gorjana R1 tree save (RS_100010), then R1's November re-check.
- DAR-BE-445: `darpan-config-gorjana` `packs/changes/2026-12-02-r9-return-total` by transfer, automation 100206 synced,
  one R9 play.
- DAR-BE-449: the Gorjana query's after-audit schedule on the month-close audit, sending to Aditi only.

## Deferred items

- DAR-BE-443: the UAT R9 play-then-re-check on an image at 3b0b2a3f was not run before the cut (UAT runs one).
- DRP-186 (Queries page: after-audit schedule and finding fields in the app).
- DAR-BE-447 (8): refunds on orders past Shopify's 60-day read limit, by refund id.
