# Darpan 3.7.1 Release Notes

Release date: `2026-12-08`

## Scope note

Release `3.7.1` is a patch on 3.7.0 with app `4.6.2`. Aditi 2026-12-08 15:17 IST: "include all committed work from local
and cut a hotfix"; 15:31 IST: UAT first, then cut. It is cut from exactly the commits UAT booted in
`uat-main-202612081004-d018c04` (app-uat `35ec28f`). It carries the webhook delivery for queries and the `auditReport`
source behind HotWax's NetSuite report (DAR-BE-458), emails for a sign-in from a new device and for every approved CLI
sign-in (DAR-BE-459), the query schedule's member pills (DAR-UI-181), item-level fulfilment fields for R4 (DAR-BE-457), a
calmer "cannot close" count (DAR-BE-444 a), the winter village (DAR-UI-179, shows from 21 December), the audit page's
record types (DAR-UI-180) and the fact strip wrap (DRP-208). DAR-OPS-034 (agent loops) is held out.

## Repo targets

- Backend repo: `drpn-ai/darpan` `main`, tag `v3.7.1` (on `34028bb0`).
- `darpan-hotwax` `v1.6.1` (DAR-BE-457, DAR-BE-458), `shopify-darpan` `v0.14.1` (DAR-BE-457), `darpan-agent` `v0.6.1`
  (DAR-BE-459).
- `darpan-ui` `v4.6.2` (on `35ec28f`).
- Unchanged from 3.7.0: `netsuite-darpan` `v0.10.0`, `database-darpan` `v0.4.3`, `moqui-gql` `v1.1.4`, `moqui-rules`
  `v0.2.2`, `moqui-jexl` `v0.2.2` (database-darpan and moqui-rules gained only a licence file since their tags).
- `drpn-ai/darpan-docker-config` `v3.7.1`: `docker/prod/Dockerfile` moves `DARPAN_REF`, `DARPAN_HOTWAX_REF`,
  `SHOPIFY_DARPAN_REF` and `DARPAN_AGENT_REF`; framework and runtime unchanged.

## User-visible changes

- Darpan emails you when your account signs in from a browser it has not seen before, and every time you approve a CLI
  sign-in, with the time, address and browser or computer name in a table (DAR-BE-459). Your first device after the
  release is recorded quietly, so the release itself sends no emails.
- A query schedule can post its result to a webhook as well as email or chat: a destination the tenant's own connection
  signs in to (DAR-BE-458). gorjana's NetSuite report to HotWax's OMS is the first.
- Queries can read an audit's latest morning (`auditReport`): its run, its statements with each check's settled date, and
  its open and just-fixed findings with records, history, cause, priority and fix (DAR-BE-458).
- A query schedule's Email to and Cc are pill fields that offer the tenant's members by name; any other address can still be
  typed, and text that is not an email address is refused when the schedule is saved (DAR-UI-181).
- The audit page lists only record types that have statements (DAR-UI-180); a long address under Sends to wraps in its
  cell (DRP-208).
- From 21 December to 20 March a hand-drawn winter village sits along the bottom of the app (DAR-UI-179).

## Operator-visible changes

- An audit's "cannot close" alert counts an open finding only when two complete mornings in a row missed it, not one
  (DAR-BE-444 a; gorjana R8's lagged NetSuite read).
- New connector fields OMS_GQL `completedLineIds` and SHOPIFY `closedLineIds`: R4 can check item-level fulfilment with
  "closedLineIds contains all completedLineIds" (DAR-BE-457). No rule changes in the release; each tenant's switch is its
  own config change, UAT first.
- New DataSourceDefinition protocol `HTTP_POST` (a destination, never read) and darpan-hotwax's
  `OMS_NETSUITE_RECON_REPORT_POST_V1`; `save#TenantQuerySchedule` takes `webhook`; new method
  `list#TenantMembers` (355 methods, contract stays 7, additive).
- New entity `darpan.auth.KnownDevice` (per person, SHA-256 of the device token, up to 20), created at boot.

## Upgrade data

- `data/upgrade-data.xml`: 27 records, all in the generic seed files: the two sign-in email templates and their 20 copy
  blocks (EmailCopySeedData, TwoFactorSeedData), the `auditReport` ScriptSource with its JEXL_SOURCES member and the
  JEXL_SCRIPT_SCHEDULE member for `deliver#QueryWebhook` (QuerySeedData), and the two connector fields
  (SourceSystemConnectorSeedDataFields). Copy blocks name their template by a no-FK relationship, so their order is
  safe. darpan-hotwax's destination row loads through the boot's darpan-seed load. No migration.

## Verification

- UAT booted `uat-main-202612081004-d018c04` (docker-config `d018c04`; darpan `34028bb`, darpan-hotwax `faef30e`,
  shopify-darpan `a0a600d`, darpan-agent `99b8c4f`); app-uat `35ec28f` (`index-CFlCK2z5.js`). Gate runs on the release
  tree are listed in `release-checklist.md`.

## Rollback or fallback notes

- Previous image `prod-v3.7.0-202612050938-22d7111`. On 3.7.0 the new rows are unused: an unknown source or delivery is
  never called, the connector fields are only offered, and `KnownDevice` stays as an unread table. A schedule saved with a
  webhook on 3.7.1 would fail its delivery on 3.7.0.

## Deferred items

- DAR-OPS-034 (agent loops: darpan clone commits and darpan-admin-ui `4d570d2`), held for Aditi's plan review.
- The winter village's windy snowman (uncommitted in darpan-ui), held by Aditi.
