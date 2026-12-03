# Technical Changelog For Darpan 3.6.8

## Versioning decision

- Patch on 3.6.7 (card facts only, no contract change; contract stays `7`).

## Source ranges

- darpan `v3.6.7...v3.6.8`; darpan-ui `v4.5.10...v4.5.11`. Every other repo unchanged from 3.6.7.

## Backend

### Fixed
- `AuditRecordFacts.recordFacts` `shipMethod`: a Shopify order read asks `shippingLine.title` and `app.name` together
  (DAR-BE-453, `ShopifySourceCatalog`), and a null shipping line drops from the record, so `app` present with no
  `shippingLine` is "No shipping" (0a50d4de).
- `orderTotal` reads `total` (a NetSuite query's `foreigntotal`) on every kind but a return; a sales order line's
  `total` is its order's (da6aeea5).
- DAR-BE-447 (9) (d9482cec): on an audit morning the missing-diff pass's 5% lookup gate neither counts nor looks up the
  edge-slack rows its ledger leaves unjudged (rows only the non-OMS side holds, dated before the recent OMS read could hold
  their twin, for every check of the window). Ends the false "Verification pass skipped ... above the 5%" (Malbon
  RS_100511 run 104086: 13 of 27, all Dec 1 memos paired the day before). `MissingDiffVerificationSupport`
  (sideUnjudgedIds), `RunVerificationSupport.prepareMissingDiffPass`, `AuditAutomationSupport.unjudgedBySide` /
  `commonUnjudged`, `AutomationVerifyStep` and `AutomationExecutionSupport` (pass auditChecks).

## App (4.5.11)
- `runRecordCard.ts`: `orderLines` mirrors `AuditRecordFacts.orderLines` (Shopify `lineItems`, HotWax `orderItems`),
  `RunRecordCard.lines` from `orderLineRows`; `shipMethodOf` gives "No shipping" as above (c9223ff).
- `ReconciliationRunStartingPage.vue` draws the run page's waiting frame and `LoadingState`; the Run steps panel is gone
  (e4ceb6c).

### Security
- None.
