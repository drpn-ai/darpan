# Darpan 3.6.7 Release Notes

Release date: `2026-12-03`

## Scope note

Release `3.6.7` is a patch on 3.6.6, backend only, cut before 3.6.6 reached prod. Aditi 2026-12-03 18:17 IST: "go ahead
with 3.6.7". UAT verification of 3.6.6 found that a run whose cause tree reads a conclusion lookup on its HotWax side
(Malbon R11 RS_100562, node 30 `soByShopifyId.tranId`) asked the HotWax order read for the lookup's name as if it were a
field, and the live read refused the run. Prod had hidden it because R11 is served from Malbon's kept copy; 3.6.6 sends
every copy kept before it to a live read, so 3.6.6 alone would have failed R11 on prod. 3.6.7 carries all of 3.6.6.

## Repo targets

- Backend repo: `drpn-ai/darpan` `main`, tag `v3.6.7`.
- Unchanged from 3.6.6: `darpan-hotwax` `v1.5.4`, `shopify-darpan` `v0.13.5`, `netsuite-darpan` `v0.9.3`, app `v4.5.10`;
  every other component at its 3.6.4 tag.
- `drpn-ai/darpan-docker-config` `v3.6.7`: `docker/prod/Dockerfile` moves `DARPAN_REF` to `v3.6.7`.

## User-visible changes

- 3.6.6's, plus: a run whose causes read a record another system was asked for (a conclusion lookup) no longer fails on
  a live HotWax read with "cannot supply field(s)".

## Operator-visible changes

- A conclusion condition's field whose top-level name is one of its scope's conclusion lookups is no longer added to that
  side's keep fields or read fields. No contract, table, method or migration change. API contract stays at `7`.

## Rollback or fallback notes

- Redeploy the `v3.6.5` image (`darpan-docker-config` `v3.6.5`) and app `v4.5.9`; see 3.6.6's notes for the `ADDRESSEE`
  column. Never roll back to 3.6.6 alone.

## Upgrade data

- Generated against `v3.6.6`: no record changed; the current upgrade file is empty. Previous: `data/releases/3.6.6/`.

## Verification

- Red-green: `SavedRunsFacadeSmokeTests.resolveExtractKeepFieldsLeavesOutTheNameOfAConclusionLookup`.
- On UAT after the deploy: Malbon RS_100562 for 2026-12-02 runs to a result on a live HotWax read, its HotWax records
  carrying `billToCustomer`, `salesChannelEnumId` and `shipGroups`.
