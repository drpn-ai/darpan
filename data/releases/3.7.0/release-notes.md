# Darpan 3.7.0 Release Notes

Release date: `2026-12-05`

## Scope note

Release `3.7.0` is a minor release on the 3.6 line, backend and app (`darpan-ui` `4.6.0`). Aditi 2026-12-05 13:51 IST:
"test on uat then take it to prod all of it". It is cut from exactly the component commits UAT ran
(`uat-main-202612050821-6f553c0`, docker-config `6f553c0`): moqui-framework fork `e3f4ea3f`, moqui-runtime `726c3ef7`,
darpan `a7916f73`, darpan-agent `c523222`, darpan-hotwax `9e92088`, database-darpan `15b3e1b`, moqui-gql `095950d`,
moqui-jexl `7a08ef9`, moqui-rules `b4949a8`, moqui-sftp `91209cf`, netsuite-darpan `274135b`, shopify-darpan `055944b`;
release commits (versions, contract version line, upgrade data, this pack) sit on top. The darpan release commit also
carries two release-time syncs UAT did not boot: the facade contract snapshot gains `get#AgentRunRecord` (DAR-UI-176 added
the service without it, so `FacadeContractSnapshotTests` was red on main), and the mascot seed is regenerated from app
4.6.0 (`80c7c02`, unchanged at `5f131c0`): five new route anchors (`proposal-owner` on three routes, `run-result-unreadable` on two) and a new seed
mark, so the app's mascot hints bind on those controls. Minor because it adds two facade
methods (admin-only Shopify API versions), new tables and fields, and a migration; the facade contract stays `7`
(additive).

Headline: audit mornings read HotWax by what changed from open-order snapshots (DAR-BE-455, replacing the order status
timeline), Shopify API 2026-07 and 2026-10 with a version board and a daily retirement alert (DAR-BE-456, DAR-ADMIN-020),
the agent on every run results page (DAR-UI-176), audit check runs that tell no client on their own (DRP-196), and the
Linear fixes DRP-148/149/151/152/160/169/171/176/181/183/184/185/195/197/198/199/200.

## Repo targets

- Backend repo: `drpn-ai/darpan` `main`, tag `v3.7.0` (release commit on `a7916f73`).
- `darpan-hotwax` `v1.6.0` (on `9e92088`: DAR-BE-455 open-order snapshots, DAR-BE-454 order items, DRP-181, DRP-199).
- `shopify-darpan` `v0.14.0` (on `055944b`: DAR-BE-456, DAR-ADMIN-020).
- `netsuite-darpan` `v0.10.0` (on `274135b`: DAR-BE-455 read by change from the snapshots).
- `darpan-agent` `v0.6.0` (on `c523222`: DAR-UI-176 run-scoped turns, DRP-176 fixOwner).
- Not re-cut: `database-darpan` `v0.4.3` and `moqui-rules` `v0.2.2` (only a licence file since their tags; the prod
  image keeps the tags), `moqui-gql` `v1.1.4` and `moqui-jexl` `v0.2.2` (no commits), `moqui-sftp` `v1.0.3`.
- Framework: fork master `e3f4ea3f` (DRP-194: the actions transition answers an unknown form or tree name with 404, not
  500); moqui-runtime `726c3ef7` unchanged.
- `drpn-ai/darpan-ui` `v4.6.0` (release commit on `5f131c0`: DAR-UI-177's two PostHog commits on top of `80c7c02`; UAT
  hosting runs 5f131c0 since 14:57 IST).
- `drpn-ai/darpan-docker-config` `v3.7.0`: `docker/prod/Dockerfile` moves `DARPAN_REF`, `DARPAN_HOTWAX_REF`,
  `SHOPIFY_DARPAN_REF`, `NETSUITE_DARPAN_REF` and `DARPAN_AGENT_REF` together.

## User-visible changes

- Audit mornings read HotWax faster and by what changed: each morning keeps a snapshot of the window's open HotWax orders
  and their line statuses, and the next morning reads only the orders that changed since the last complete read (gone
  from the snapshot, a line that moved, or an order imported late). With no usable snapshot (the first morning after the
  deploy, a pruned or narrower one, another connection's) the morning reads the whole window, as before (DAR-BE-455).
- A conclusion condition may filter a list, so one condition reads every open line, for example
  `lineItems[unfulfilledQuantity>0].requiresShipping` (operators `=` `!=` `>` `<`, `a|b`, one number) (DAR-BE-454).
- The agent is on every run results page, with the open record pinned; the agent's new-check draft keeps the owner the
  person named and shows it (DAR-UI-176, DRP-176).
- An audit finding's HotWax return lists its own items as lines, as the run card does (DAR-UI-174).
- An audit check's run tells no client on its own (no chat, subscriber or quiet-day post); Darpan still gets its warnings
  and error cards (DRP-196).
- A play of some checks speaks only of the checks it played: unplayed checks leave the not-run list, the alert, the client
  card and the rule rows (DRP-183).
- The audit read report counts a copied shared read once, and the alerts post's read line says "1 connection" and
  "once" (DRP-184).
- A morning reporting the same day as an earlier play refreshes and closes what the play left open (DRP-185); a re-check or
  a play is never retried, and a later fire that reports the run's day holds the run update (DRP-169).
- A retry that succeeds no longer shows the error of the attempt before it (DRP-198).
- A HotWax one-off "No definition found for entity-name" error is asked again like a timeout (DRP-199); a parallel HotWax
  read keeps the run's progress and cancel working (DRP-181).
- The verify-missing pass skips a side keyed on more than one field instead of a wrong lookup (DRP-149), and its note says
  what the lookup found (DRP-200).
- A chat space can be switched off with no webhook (DRP-160).
- Shopify fulfillment status "Fulfillment not required" has its label (API 2026-10).
- App: a database-sourced saved run asks for a time period on the Diff page and runs (DRP-154); an automation with a
  database side can be edited and saved (DRP-155); a run that is gone or in another tenant says "Run not found in this
  tenant." (DRP-156); product analytics on prod (PostHog, production builds with `VITE_POSTHOG_KEY`): opted out until
  sign-in, text and inputs masked, and reset before a different person is identified (DAR-UI-177); an ended session says "Your session has ended. Sign in again to continue." (DRP-157); the rules
  board marks the fields a run pairs its rows on (DRP-159); a new Shopify connection starts on API 2026-10 (DAR-BE-456).

## Operator-visible changes

- Shopify Admin API 2026-07 and 2026-10 are supported (DAR-BE-456). New migration `SHOPIFY_API_2026_10` (shopify-darpan,
  seq 290, `enabled="Y"`, dry run supported): moves every Shopify connection on an older dated version to 2026-10.
  Shopify retires 2026-01 on 2027-01-16 15:00 UTC. Migrations run only when started (darpan-admin), never on boot.
- Admin app Shopify API version board (DAR-ADMIN-020): `admin.ShopifyApiVersionAdminServices.list#ShopifyApiVersions` and
  `save#ShopifyApiVersion` (admin-only, excluded from the CLI); daily job `send_ShopifyApiVersionAlerts_daily` (03:30 UTC)
  warns Darpan's alerts room when a version a live connection uses is 90, 30 or 7 days from retiring, and daily once it
  has retired.
- A dry run of one migration by id works while it is switched off (DRP-195): a destructive migration can be previewed
  on prod without enabling it. A real run of a disabled migration still answers DISABLED.
- New tables and columns, created by the first boot (add-missing): `HotWaxOmsOpenOrderSnapshot` (darpan-hotwax, kept per
  tenant, connection and window start, reused for six hours, pruned at 45 days, filtered to the active tenant by
  `DARPAN_SCOPE_HW_OPEN_ORDER_SNAPSHOT`); `ShopifyApiVersion` (shopify-darpan, global retirement dates); `ReconciliationAutomationExecution.changeMarksJson` and `auditPlayChecks`
  (text-very-long); `AuditSourceRead.sharedReadFrom`; `AgentConversation.savedRunId`, `runResultId`, `recordKey`.
- The HotWax status-timeline reads are gone: nothing reads `orderStatusTimeline` any more.
- The error email leaves out a signed-out call whose 255-character fingerprint was cut before "to call service" (DRP-197).
- `record#CheckFindings` is much faster on big checks (DRP-171: 10k findings on H2, new 108 s to 6 s); a known finding's
  records and evidence are replaced whenever any part of the latest read differs.
- A re-read with no exclusions removes the last read's Keep side file (DRP-152).

## Upgrade data

- `data/upgrade-data.xml` (generated against `v3.6.10`, darpan-seed): 2,652 records. The EntityFilter
  `DARPAN_SCOPE_HW_OPEN_ORDER_SNAPSHOT` (SecuritySeedData); EmailCopyBlocks `DARPAN_AUDIT_RUN` `reads.oneConnection` and
  `reads.once` (EmailCopySeedData); the Shopify connector's `evidenceFieldsJson` with the FULFILLMENT_NOT_REQUIRED label and
  its fulfillment-status field description; and the regenerated mascot seed (639 AppContentEntry, 1 AppContentSeed, 60
  AppRoute, 1,947 AppRouteAnchor; DAR-UI-176's agent entries and route anchors).
- The deploy boot's `loadDarpanUpgradeData` (types=darpan-seed, every component) loads it, shopify-darpan's
  `SHOPIFY_API_2026_10` registry row and `send_ShopifyApiVersionAlerts_daily` job. No retirement dates are seeded (a date
  saved in the admin app is never overwritten).
- After the deploy, on Aditi's go: `darpan-admin --dry-run migrations run SHOPIFY_API_2026_10` (lists each connection by
  tenant, old and new version), then the real run.

## Verification

- `--rerun` gates on the release tree (counts in `release-checklist.md`): contract tripwires (ApiContractGenerator,
  FacadeContractSnapshot), tenant filter contract and runtime, DisableAuthz and constant ratchets, silent-catch ratchet,
  XML static references (siblings compiled first), entity ownership, static seam reset, ServiceJob scans, CLI allowlist
  and RPC fences, the data-file and upgrade-data readers, the migration suites, and every darpan test class the range
  touched; darpan-hotwax, shopify-darpan, netsuite-darpan and darpan-agent suites for the classes their ranges touched;
  `release_preflight.py validate`; `verify_release_pins.py --version 3.7.0`.
- UAT ran these exact component commits (`uat-main-202612050821-6f553c0`), tested before the cut.

## Rollback or fallback notes

- Previous image `prod-v3.6.10-202612041257-eb1293c`. The new tables and columns are additive and ignored by 3.6.10. If
  `SHOPIFY_API_2026_10` has run, connections are on 2026-10, which 3.6.10 (shopify-darpan 0.13.6) does not support, so
  every Shopify read would be refused: run the migration only once 3.7.0 is settled on prod, and before any rollback move
  the connections back to their old version (the dry run's list names it).
  App 4.6.0 sets new Shopify connections to 2026-10, so roll the app back with the backend.

## Deferred items

- DAR-BE-418 stale switch (KeepArtifacts.ACCEPT_UNIDENTIFIED=false needs its own fixture change; 22 tests).
- ORPHAN_SCHEMA_DROPS dry run and run --force on prod (DRP-161, parked).
- DAR-BE-454 follow-up: HotWax orderItems read but missing from a row's sideRecords.
