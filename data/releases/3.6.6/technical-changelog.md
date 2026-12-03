# Technical Changelog For Darpan 3.6.6

## Versioning decision

- Patch on 3.6: read fields and a query macro added, no contract, table or migration change (contract stays `7`).

## Source ranges

- darpan `v3.6.5...v3.6.6` (cfa1e68e + the release commit)
- darpan-hotwax `v1.5.3...v1.5.4` (2c79a7d + the release commit)
- shopify-darpan `v0.13.4...v0.13.5` (4e3da3e + the release commit)
- netsuite-darpan `v0.9.2...v0.9.3` (625bd33 + the release commit)
- darpan-ui `v4.5.9...v4.5.10` (14894f0, 27167c3 + the release commit)
- darpan-docker-config `v3.6.5...v3.6.6` (the pins)

## Backend

### Added
- netsuite-darpan `NsSuiteQlOrderSupport`: the `ADDRESSEE(billingaddress[, shippingaddress]) AS alias` column macro,
  expanded by `selectColumns(spec, outer)` into one sub-select over `transaction` with LEFT JOINs to
  `transactionBillingAddress` / `transactionShippingAddress` (`COALESCE` inside it; NetSuite refuses a function over two
  sub-selects, "Invariant check"). Allowed on RECORDS and SALES_LINES; `normalizeSpec` refuses any other ADDRESSEE form
  at save. Test: `NsSuiteQlQueryTemplateTest.addresseeReadsTheOrdersBillToElseShipToNameOnly`.
- shopify-darpan `ShopifySourceCatalog` SHOPIFY_ORDERS: default fields and catalog gain `shippingLine.title` and
  `app.name` (single objects, inline on the bulk order row; live on malbon 2026-12-03). Order snapshots regenerated
  (document only).
- darpan `AuditRecordFacts.recordFacts`: `salesChannel` reads `app.name` before `sourceName`; `shipMethod` reads
  `shipMethod` and `shippingLine.title`; an order's `orderTotal` reads `total` last. Test: `OrderBasicFactsTests`.

### Changed
- darpan-hotwax `OmsGqlQueries`: `salesChannelEnumId` joins `ALWAYS_FIELDS` (`HEADER_COST` = measured 8 + 1.5);
  `BASIC_FACT_FIELDS` (billToCustomer, salesChannelEnumId, shipGroups) are always selected by `orderGrainPagePlan`
  and kept by `keepWithCompanions`; `OmsKeptFieldsProjection.OMS_ORDERS.alwaysKept` names them and `keptBy` gives
  always-kept fields their companions (shipGroups -> shipGroupsFull). `UNIT_FILTER_FIELDS` gains `salesChannelEnumId`.
  `HotWaxDataSourceDefinitionsSeedData.xml`: both drafts follow (`keepAlways`, unconditional nested selections,
  costPerRecord 9.5 / 33.7, reservation 993, the items filter field).

### Fixed
- None beyond the above.

### Security
- None. Shopify protected customer data stays at Level 1 (no name read); the NetSuite macro reads the addressee only.

## UI

### Changed
- `runRecordCard.ts`: Shopify `app.name` as the sales channel and `shippingLine.title` as the ship method, a NetSuite
  `shipMethod` kept as written (27167c3); a NetSuite return document's `tranDate` is its return day (14894f0).
