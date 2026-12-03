# Darpan 3.6.8 Release Notes

Release date: `2026-12-03`

## Scope note

Release `3.6.8` is a patch on 3.6.7 with app `4.5.11`. Aditi 2026-12-03 19:12 IST: "yes" to cutting both. Both follow her
looks at Malbon's audit and runs after 3.6.7: "ship method is still missing" (a Leap store sale, RS_100714 #772051-L),
"can you show item details too? like SKU and item status", and "when i play an automation... it briefly shows the old
layout then loads to the new one". It also carries DAR-BE-447 (9) from another session (Malbon RS_100511 run 104086's
false "Verification pass skipped").

## Repo targets

- Backend repo: `drpn-ai/darpan` `main`, tag `v3.6.8`.
- App: `darpan-ui` `v4.5.11`.
- Unchanged from 3.6.7: `darpan-hotwax` `v1.5.4`, `shopify-darpan` `v0.13.5`, `netsuite-darpan` `v0.9.3`; every other
  component at its 3.6.4 tag.
- `drpn-ai/darpan-docker-config` `v3.6.8`: `docker/prod/Dockerfile` moves `DARPAN_REF` to `v3.6.8`.

## User-visible changes

- A Shopify order with no shipping line (a store sale) says "No shipping" for its ship method, as HotWax does, never a
  dash: on the audit card (this release) and the run card (app 4.5.11).
- A NetSuite sales order line's card shows its order's total, read from the sales order query's `total` column.
- App 4.5.11: a run's record card lists the order's lines by SKU, each system's status and the quantity, as the audit card
  does, when the read carries them (a Shopify read with `withLineItems`, a HotWax read with its items). Play opens the
  run page's own waiting view, not the older Run steps page.
- An audit no longer warns that a read or pairing needs fixing when the only records left are ones the next morning checks
  (DAR-BE-447 (9)).

## Operator-visible changes

- `AuditRecordFacts.recordFacts`: `shipMethod` falls back to "No shipping" for a Shopify order read carrying `app` and no
  `shippingLine`; `orderTotal` reads `total` for any record kind but a return. On an audit morning the
  missing-diff pass's 5% lookup gate no longer counts or looks up the edge-slack rows its ledger leaves unjudged (rows only
  the non-OMS side holds, dated before the recent OMS read could hold their twin, for every check of the window). No contract, table, method or migration
  change. API contract stays at `7`.

## Rollback or fallback notes

- Redeploy the `v3.6.7` image (`darpan-docker-config` `v3.6.7`) and app `v4.5.10`. Nothing stored changes.

## Upgrade data

- Generated against `v3.6.7`: no record changed; the current upgrade file is empty. Previous: `data/releases/3.6.7/`.

## Verification

- Red-green: `OrderBasicFactsTests.aShopifyOrderReadWithItsAppAndNoShippingLineHasNoShipping`,
  `aSalesOrderLineCarriesItsOrdersTotalAndAReturnDoesNot`; app specs `runRecordCard.spec.ts`, `RunRecordCard.spec.ts`,
  `ReconciliationRunStartingPage.spec.ts`; DAR-BE-447 (9): `MissingDiffVerificationSupportTests` (23),
  `AuditGateUnjudgedTests` (3).
- Aditi 19:21 IST: "roll direct to prod when done" (no UAT step). Prod: the app's run page and Play in a browser.
