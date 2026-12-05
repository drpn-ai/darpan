# Technical Changelog For Darpan 3.7.0

## Versioning decision

- Minor on the 3.x line. Two facade methods added (`admin.ShopifyApiVersionAdminServices.list#ShopifyApiVersions`,
  `save#ShopifyApiVersion`; `methods.txt` 352 to 354), none removed or changed: `x-darpan-contract-version` stays `7`
  (a version names a released contract; additions do not break it). New entities and fields are additive, plus a
  registered migration (`SHOPIFY_API_2026_10`). Precedent: 3.1.0, 3.2.0 and 3.3.0 were minors for added methods.
- Components with features re-cut at a minor: darpan-hotwax 1.6.0 (new entity), shopify-darpan 0.14.0 (new API
  versions, admin services, migration, job), netsuite-darpan 0.10.0 (read by change from the snapshots), darpan-agent
  0.6.0 (run-scoped turns). darpan-ui 4.6.0 follows the backend minor.

## Source ranges

- darpan `v3.6.10...v3.7.0` (35 commits, two reverted pairs); darpan-hotwax `v1.5.5...v1.6.0` (16, three reverted);
  shopify-darpan `v0.13.6...v0.14.0` (2); netsuite-darpan `v0.9.3...v0.10.0` (4); darpan-agent `v0.5.5...v0.6.0` (2);
  darpan-ui `v4.5.16...v4.6.0` (10).
- Framework fork master `22d07c4c...e3f4ea3f` (DRP-194); moqui-runtime `726c3ef7` unchanged; darpan-docker-config
  `v3.6.10...v3.7.0` (6f553c0 DAR-OPS-006 deploy.sh verify exits 7 on a failed boot table change, plus the pin commit).
- Unchanged pins: database-darpan v0.4.3 and moqui-rules v0.2.2 (licence file only since), moqui-gql v1.1.4, moqui-jexl
  v0.2.2, moqui-sftp v1.0.3.

## Backend

### Added
- DAR-BE-455 open-order snapshots (darpan-hotwax 1a6e1d1, 676fa51, db397af, 103dfee, ee3af70, 8011dd7; darpan f7da2ec2,
  0473d79e, f40d01ec, 5544ae1c, cc26f5f3, 3490336c, c3ebe29e; netsuite-darpan d0a7cc1, da69c51, 84a11ef, 274135b): entity
  `darpan.hotwax.HotWaxOmsOpenOrderSnapshot` keeps one HotWax connection's open orders (statusId, orderDate) and line
  statuses for an audit window, per tenant, connection and window start, reused six hours, pruned at 45 days, read back
  only as its own tenant and connection (EntityFilter `DARPAN_SCOPE_HW_OPEN_ORDER_SNAPSHOT`). The order extracts take a
  change mark (`takeChangeMark`, `changeMarkFromDate`) and answer `changeMark`; a read by change (`changedSince` +
  `changeMarkSince`) reads the orders the snapshots say changed, by orderId, placed in the window; refused without a mark.
  `read#HotWaxOmsChangedOrderIds` compares basis marks with today's snapshot and answers `basisUnusable` for a pruned,
  foreign or narrower basis. darpan keeps each side's mark on the execution (`ReconciliationAutomationExecution.changeMarksJson`,
  text-very-long, shape `{"FILE_1": {"mark", "connection"}}`); a morning builds on the last complete read's marks, never
  on a narrow play or a basis older than 40 days. NetSuite reads by change of a query with `omsChangedStatusIds` ask HotWax
  through the marks; statusIds are no longer sent. The status timeline's document, filter, statuses and constants are
  deleted (adbbce1). The look-back variant (44971df1, 5ce4588a and the darpan-hotwax trio) was reverted in range and ships
  nothing.
- DAR-BE-456 / DAR-ADMIN-020 (shopify-darpan 98191f8, 055944b; darpan d780f34e, 5e8dc7aa): `SUPPORTED_API_VERSIONS` gains
  2026-07 and 2026-10 (new installs default to 2026-10); migration `SHOPIFY_API_2026_10` (seq 290, dry run,
  `migrate#ApiVersionTo202610`); `darpan.shopify.ShopifyApiVersion` retirement dates with the admin services
  `list#ShopifyApiVersions` / `save#ShopifyApiVersion` (admin-only, CliMethodAllowlist EXCLUDED); job
  `send_ShopifyApiVersionAlerts_daily` (03:30 UTC); connector label FULFILLMENT_NOT_REQUIRED.
- DAR-UI-176 (darpan a7dd4cd1, darpan-agent d313f04): `AgentConversation.savedRunId`, `runResultId`, `recordKey`;
  `get#AgentRunRecord` reads one run record for the agent, tenant-scoped and redacted; `send#AgentTurn` takes a run in
  place of an audit with the run tool set (`RoleSpec.RUN_TOOLS`); mascot seed regenerated.
- DAR-BE-454 (darpan 58589e41): a conclusion field may filter a list (`lineItems[unfulfilledQuantity>0].requiresShipping`;
  `=` `!=` `>` `<`, `a|b`, one number). darpan-hotwax f3a79ce: a run's HotWax side keeps each order's items through its
  projection.
- DRP-183 (90a4d401): `ReconciliationAutomationExecution.auditPlayChecks` (text-very-long); AuditPlay.playedChecks.
- DRP-184 (9427e7b5, ac64d5c6): `AuditSourceRead.sharedReadFrom`; copy blocks `reads.oneConnection`, `reads.once`.
- DRP-176 (darpan b3b76e44, darpan-agent c523222): ADD_CHECK drafts carry `fixOwner`.
- DAR-UI-174 (0756602b): an audit finding's HotWax return lists its own items as lines.

### Changed
- DRP-196 (981ad46b): an audit check's run sends no client notice (chat, subscriber, quiet-day); Darpan warnings and error
  cards stay.
- DRP-171 (ab05686c, e27ae596, 57053dc1): `record#CheckFindings` reads a morning's findings once (500 a query), writes
  events in line; a known finding's records and evidence are replaced when any part of the read differs.
- DRP-195 (9948fe2e): a dry run of one migration by id works while it is disabled.
- DRP-169 (25496460): a re-check or play is never retried; a later fire reporting the run's day holds the run update.
- DRP-185 (5e3b58fb): a morning reporting the same day as an earlier play refreshes and closes what the play left open.
- DRP-200 (126752ec): the verify-missing note says what the lookup found.

### Fixed
- DRP-149 (41027133): verify-missing skips a composite-keyed side (`COMPOSITE_KEY`) instead of a single-id lookup.
- DRP-160 (a7916f73): a chat space switches off with no webhook.
- DRP-152 (f7682202): a re-read with no exclusions removes the last read's Keep side file.
- DRP-198 (8d702165): the retry scanner clears the previous attempt's error.
- DRP-197 (be6b27a1): the signed-out ignore pattern ends at AuthenticationRequiredException.
- DRP-181 (darpan-hotwax 9e92088): a parallel HotWax read hands pages to the calling thread (OmsCallerHandoff), so the
  heartbeat and cancel run as the run's user.
- DRP-199 (darpan-hotwax a088995): HotWax's one-off HTTP 400 "No definition found for entity-name" retries like a timeout.
- DRP-194 (framework e3f4ea3f): the actions transition answers an unknown form or tree name with 404.

### Release-time syncs (darpan release commit, not booted on UAT)
- `src/test/resources/facade-contract.snapshot.txt` gains `get#AgentRunRecord` (allow-remote false; 236 to 237 services),
  the only diff of the regeneration (reviewed).
- `data/AppContentSeedData.xml` regenerated from darpan-ui `80c7c02` (unchanged at `5f131c0`) (`mascotSeedFresh.spec.ts` with MASCOT_SEED_REQUIRE=1 was
  red against a7916f73's seed): 5 AppRouteAnchor rows added (audit-report, reconciliation-run-live, reconciliation-run-result
  `proposal-owner`; reconciliation-run-live, reconciliation-run-result `run-result-unreadable`), seed mark 3c10efac91bcba29 to
  ff72db87d46be002 on every row; no text changes.

### Security
- New tenant-owned entity `HotWaxOmsOpenOrderSnapshot` is in `DARPAN_ACTIVE_COMPANY_SCOPE`; the filter row ships in this
  pack and `TenantOwnedEntityFilterContractTests.PENDING_NEXT_PACK` is emptied. Admin Shopify version methods are
  admin-only and not CLI-reachable. DRP-151 (f339f8fb): the CI Security Gate's NVD database has its own cache (CI only).
- DRP-148 (32ab613f): a test uses made-up tenants (test only).

## UI

- darpan-ui 4.6.0 (on `5f131c0`): DAR-UI-177 (6480981, 5f131c0: resets before identifying a different user) PostHog product analytics in production builds that set
  `VITE_POSTHOG_KEY` (prod builds need the main checkout's `.env.production`; prod CSP allows us.i.posthog.com and
  us-assets.i.posthog.com; adds the posthog-js dependency); DAR-UI-176 (2033423) agent on every run results page; DRP-176 (80c7c02) Owner row on the
  agent's new-check draft; DAR-BE-456 (b864549) new Shopify connections start on 2026-10 (needs backend 3.7.0: deploy the
  backend first); DRP-154 (639bc37), DRP-155 (356511f), DRP-156 (512a125), DRP-157 (528193c), DRP-159 (ea24537).

## Data and configuration

- `data/upgrade-data.xml`: 2,652 records (EntityFilter `DARPAN_SCOPE_HW_OPEN_ORDER_SNAPSHOT`; 2 EmailCopyBlocks; Shopify
  connector + one connector field; the mascot seed: 639 AppContentEntry, 1 AppContentSeed, 60 AppRoute, 1,942
  AppRouteAnchor). See `upgrade-data-review.md`.
- shopify-darpan darpan-seed (boot load): `SHOPIFY_API_2026_10` registry row (enabled) and `send_ShopifyApiVersionAlerts_daily`.
- Schema adds on boot: HOTWAX_OMS_OPEN_ORDER_SNAPSHOT; SHOPIFY_API_VERSION (global, no tenant column); RECONCILIATION_AUTOMATION_EXECUTION.CHANGE_MARKS_JSON and
  AUDIT_PLAY_CHECKS (LONGTEXT); AUDIT_SOURCE_READ.SHARED_READ_FROM; AGENT_CONVERSATION.SAVED_RUN_ID, RUN_RESULT_ID,
  RECORD_KEY. UAT's DB holds two orphan columns from the reverted look-back build (CHANGED_READ_LOOKBACK_DAYS,
  CHANGED_READ_SUPPORT_SERVICE_NAME); prod never had them.

## Validation and rollout notes

- Gates and suites in `release-checklist.md`. Prod roll gates: live runs and the next hour's schedule empty; Aditi's yes;
  backend before app 4.6.0. The first audit morning after the roll reads each HotWax window whole once (no basis
  snapshot), then by change. After the roll: `SHOPIFY_API_2026_10` dry run, then run on Aditi's go.

## References

- https://github.com/drpn-ai/darpan/compare/v3.6.10...v3.7.0
- https://github.com/drpn-ai/darpan-hotwax/compare/v1.5.5...v1.6.0
- https://github.com/drpn-ai/shopify-darpan/compare/v0.13.6...v0.14.0
- https://github.com/drpn-ai/netsuite-darpan/compare/v0.9.3...v0.10.0
- https://github.com/drpn-ai/darpan-agent/compare/v0.5.5...v0.6.0
- https://github.com/drpn-ai/darpan-ui/compare/v4.5.16...v4.6.0
- https://github.com/drpn-ai/darpan-docker-config/compare/v3.6.10...v3.7.0
