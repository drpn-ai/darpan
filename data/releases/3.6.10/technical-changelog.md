# Technical Changelog For Darpan 3.6.10

## Versioning decision

- Patch on 3.6.8 through 3.6.9 (3.6.9 never deployed; fixes, one record fact, one disabled cleanup migration; no facade method change, contract stays `7`).

## Source ranges

- darpan `v3.6.8...v3.6.10` (`v3.6.9...v3.6.10` is 3607bcb8 alone); darpan-hotwax `v1.5.4...v1.5.5`; shopify-darpan `v0.13.5...v0.13.6`.
- Prod image framework: fork master `830f8443...22d07c4c` (DRP-190, build heap only); darpan-docker-config
  `v3.6.8...v3.6.10` (b6af62e buildGradle.patch for 22d07c4c; dd321a9 UAT's own DbMasterSecret, UAT template only; the
  v3.6.9 and v3.6.10 pin commits). Every other repo unchanged from 3.6.8.

## Backend

### Fixed
- DRP-192 (6ad3f132): `sumRepeatedKeys` (DAR-BE-439) passes a side whose data is not a record of fields as it came (an
  empty read by key's frame carries data as a map), instead of failing the compare with "Cannot cast MapType to
  StructType". Malbon RS_100511 / automation 100516, November's Re-check all.
- DRP-179 (63118bb0): `noDataFinding` returns null when both sides of a two-sided run kept nothing (the QUIET_DAY notice
  still goes out); one empty side beside a side with records still alerts KEPT_NOTHING; an evaluate is unchanged. RAILS
  R7 Loop exchanges.
- DRP-191 (shopify-darpan e6837dc): `extract#ShopifyOrderReturnRefs` declares `lookupKeys`/`lookupKeyField`; a
  completedReturns read by key searches the order ids, 250 to a search, closedAt window kept; a per-event read by key, a
  key field other than orderId, or a non-digit id is refused before Shopify is called. Malbon automation 100517.
- DRP-193 (a207cbf1): `errors.email.ignorePatterns` catalog default adds the `Duplicate entry '<id>-<timestamp>'` shape of
  a same-millisecond UserLoginHistory insert; other duplicate shapes (RECAUTEX_IDEMP, DRP-182) still email.

### Changed
- DAR-BE-454 follow-up (3607bcb8): `AutomationSyncSupport.storedRowsForSync` keeps `safeMetadataJson`
  (`attachCapturedFilters` dropped it), so `get#Automation` syncStatus and the agent's apply
  (`AuditChangeLevers.automationDrift`) no longer read an automation with an extract option (withLineItems,
  withOrderItems, keepExchangeOrders) as out of sync for ever, and the apply no longer refuses. No data change.
- DAR-BE-454 (darpan 128ae03a, darpan-hotwax 9baa58e, shopify-darpan f3ecfbe): `AuditRecordFacts.orderLines` gives each
  line an `itemType` in words: HotWax `productTypeId` (Digital good, Finished good); Shopify `isGiftCard` /
  `requiresShipping` (Gift card, Digital good, Physical good); null when the read gave neither. HotWax's cached
  OmsProductNames read asks `productTypeId` (PRODUCT_NAMES_RESERVATION 450) in OMS_ORDER_ITEMS_GQL_V1, OMS_ORDERS_GQL_V1
  and OMS_RETURNS_GQL_V1; the orders definition's `orderItemSku` join copies it and `orderItemLines` lists it. Shopify's
  orders-with-lines read selects `requiresShipping` and `isGiftCard` (LineItem Boolean!, API 2025-07 on).

### Added
- DAR-BE-443 cleanup (94611d8b): migration `STRAY_PERIOD_FINDINGS` (seq 280, `supportsDryRun`, ships `enabled="N"`,
  `migrate#StrayPeriodFindings`, `StrayPeriodFindings.groovy`). Deletes an open finding whose same check, statement and
  record has an open finding in an earlier period, and that a complete morning of its own period, reported after it was
  last seen, did not see again; its records, conditions, events and acknowledgement go with it. Expected on prod: one row,
  GORJANA F-217112 (twin F-130294).

### Security
- None.

## UI

- None: backend-only patch; the app stays 4.5.14 (DAR-UI-176 deferred to 3.6.10).

## Data and configuration

- `data/upgrade-data.xml`: the `STRAY_PERIOD_FINDINGS` registry row (seq 280, `enabled="N"`).
- darpan-hotwax `HotWaxDataSourceDefinitionsSeedData.xml` (darpan-seed): three OmsProductNames documents ask
  `productTypeId`, reservation 350 to 450, `orderItemSku` copies it, `orderItemLines` lists it; loaded by the boot.
- `errors.email.ignorePatterns` catalog default gains the login-history duplicate shape (DRP-193).

## Validation and rollout notes

- Gates and suites as in `release-notes.md` (Verification). Prod roll gates: live runs and the next hour's schedule
  empty; prod's three HotWax definitions equal darpan-hotwax v1.5.4's seed; Aditi's yes. After the deploy: enable
  STRAY_PERIOD_FINDINGS, dry run (expect GORJANA F-217112 only), run on her go, disable.

## References

- https://github.com/drpn-ai/darpan/compare/v3.6.8...v3.6.10
- https://github.com/drpn-ai/darpan-hotwax/compare/v1.5.4...v1.5.5
- https://github.com/drpn-ai/shopify-darpan/compare/v0.13.5...v0.13.6
- https://github.com/drpn-ai/darpan-docker-config/compare/v3.6.8...v3.6.10
