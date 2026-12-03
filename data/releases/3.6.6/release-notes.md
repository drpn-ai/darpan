# Darpan 3.6.6 Release Notes

Release date: `2026-12-03`

## Scope note

Release `3.6.6` is a patch on 3.6, backend and app. Aditi 2026-12-03 17:06 IST: "cut the release and deploy it",
17:07 "deploy prod once verified". It carries DAR-BE-453 (Aditi 16:30: "dashes are unexeptable for information that is
expected when order is created"): every order read carries the facts an order has from creation, so a finding's card
names its customer, sales channel, ship method and total in every system that holds them. With it the run page's card
follow-ons (DAR-UI-174).

Deferred: the DAR-BE-418 stale switch (`KeepArtifacts.ACCEPT_UNIDENTIFIED = false`), unchanged since 3.6.5.

## Repo targets

- Backend repo: `drpn-ai/darpan` `main`, tag `v3.6.6`.
- `drpn-ai/darpan-hotwax` `v1.5.4`, `drpn-ai/shopify-darpan` `v0.13.5`, `drpn-ai/netsuite-darpan` `v0.9.3`.
- UI repo: `drpn-ai/darpan-ui` `main`, tag `v4.5.10`.
- Not re-cut: `darpan-agent` (`v0.5.5`), `moqui-gql` (`v1.1.4`), `moqui-jexl` (`v0.2.2`): no commits since their tags.
  `database-darpan` (`v0.4.3`) and `moqui-rules` (`v0.2.2`): the Apache-2.0 licence file only. Framework `master` and
  moqui-runtime unchanged.
- `drpn-ai/darpan-docker-config` `v3.6.6`: `docker/prod/Dockerfile` moves `DARPAN_REF`, `DARPAN_HOTWAX_REF`,
  `SHOPIFY_DARPAN_REF` and `NETSUITE_DARPAN_REF`.

## User-visible changes

- HotWax order reads always carry the order's customer (bill-to name), sales channel and ship groups, whatever a run
  keeps; an order-line read carries its order's sales channel. Before, a run that did not ask for them drew dashes
  (Rails, Malbon).
- Shopify order reads carry the ship method (the shipping line's title) and the app that created the order, which names
  the sales channel where Shopify's source is an app's id. No customer name is read from Shopify (protected data).
- A NetSuite source query can read a record's customer name with `ADDRESSEE(billingaddress, shippingaddress) AS name`:
  the name on the record's own bill-to address, else its ship-to, never the address.
- Audit and run cards name these facts, and a NetSuite query's `shipMethod` and `total` columns.
- Run cards: a NetSuite return document's date is its return day, not its order's.

## Operator-visible changes

- HotWax order reads cost 16.2 an order more when a run asked none of the three facts (ship groups 12.5, bill-to 2.2,
  sales channel 1.5): a presence-only page holds 26 orders, not 50, so such runs make about twice the HotWax calls.
- A kept HotWax orders copy made before this release lacks the facts: a side is served live, and the copy rebuilt, as
  for any missing field (`servingProblem` names them). Slower until rebuilt, never wrong.
- The `OMS_ORDERS_GQL_V1` and `OMS_ORDER_ITEMS_GQL_V1` drafts (data-defined reads, not used by any connector) follow
  the coded reads; their rows reach the database by the boot load of every darpan-seed file.
- A unit (order-line) read can now filter and keep on `salesChannelEnumId`.
- No new table, column, method or migration. API contract stays at `7`.

## Rollback or fallback notes

- Redeploy the `v3.6.5` image (`darpan-docker-config` `v3.6.5`) and the app `v4.5.9`. Nothing to undo. A NetSuite
  query saved with `ADDRESSEE(...)` is refused by 3.6.5 at run time (its column check does not know the macro), so
  roll back those query columns first.

## Upgrade data

- Generated from the generic seed files against `v3.6.5`: no record changed, so the current upgrade file is empty.
- Previous current file: `data/releases/3.6.5/upgrade-data.xml`, byte-identical to the `v3.6.5` root.
- Load path: the image's boot load of every darpan-seed file (`DARPAN_LOAD_UPGRADE_DATA=Y`, the prod default).

## After the deploy

- Per-tenant NetSuite sales order columns (tenant data, UAT first, then prod): `ADDRESSEE(billingaddress,
  shippingaddress) AS customer_name` as `customerName`, `foreigntotal` as `total`, `BUILTIN.DF(shipmethod) AS
  ship_method` as `shipMethod`, `otherrefnum` as `omsOrderName`, on runs and audit check runs.
- Re-sweep the day's runs: no dash for a fact the systems hold.

## Verification

- Release gate in the isolated `cp -c` clone `backend-worktrees/dar-be-453`: see `release-checklist.md`.
- `verify_release_pins.py --version 3.6.6` before the docker-config tag.
- After the UAT deploy: a HotWax orders run on UAT, its records carry `billToCustomer`, `salesChannelEnumId` and
  `shipGroups`; a Shopify orders run's records carry `shippingLine.title` and `app.name`.
