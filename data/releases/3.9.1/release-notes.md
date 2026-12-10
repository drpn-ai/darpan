# Darpan 3.9.1 Release Notes

Release date: `2026-12-10`

## Scope note

Release `3.9.1` is a hotfix on 3.9.0, cut from `main` the same day (Aditi 2026-12-10, "can you cut a hotfix and push it
to prod"). It carries what reached `main` after the 3.9.0 cut: DAR-BE-463 (an insight schedule held to some weekdays,
backend and app), DRP-232 (a run's record list keeps its page) and DRP-233 (sign-in waits for Darpan to answer). No UAT
step (UAT's database is stopped); the cut rests on focused tests and green app CI.

## Repo targets

- `drpn-ai/darpan` `v3.9.1` (main `3bec83d3` + the release commit); `drpn-ai/darpan-ui` `v4.8.1` (main `93c03f9` + the
  version commit).
- Not re-cut (no commits since their 3.9.0 tags): darpan-hotwax `v1.8.0`, shopify-darpan `v0.16.0`, netsuite-darpan
  `v0.12.0`, darpan-agent `v0.8.0`, database-darpan `v0.4.4`, moqui-gql `v1.2.0`, moqui-rules `v0.2.2` (licence file
  only since), moqui-jexl `v0.2.2`, moqui-sftp `v1.0.3`.
- `drpn-ai/darpan-docker-config` `v3.9.1`: `docker/prod/Dockerfile` moves only `DARPAN_REF`.

## User-visible changes

- An insight's schedule can be held to some weekdays: When is At a time, After an audit or After a routine, and Day holds
  any of them to chosen weekdays ("Mondays and Saturdays after Month close") (DAR-BE-463).
- Picking a record on a run keeps the list on its page and scroll (DRP-232).
- Sign-in takes nothing while Darpan does not answer, and opens itself when it does (DRP-233).

## Operator-visible changes

- `save#TenantQuerySchedule` takes an optional `afterRunDay` (`MON`..`SUN`, comma-separated, week order); contract stays
  `8` (additive). One nullable column, added on boot.
- Deploy app `v4.8.1` with the backend (the schedule popup sends `afterRunDay`).

## Upgrade data

- None: no seed file changed since `v3.9.0` (0 records). Previous current file archived at
  `data/releases/3.9.0/upgrade-data.xml`, byte-identical to the `v3.9.0` root.
- No migration.

## Verification

- Release tree, `--rerun`, fresh result XML: contract, snapshot, tenant filter, ratchet, schedule-job, data-file and
  static-seam gates, plus QueryAfterRunUnitTests and TenantQueryFacadeSmokeTests (counts in the checklist).
- `check_contract_compat.py` v3.9.0 -> release: compatible, 358 methods preserved, contract 8.
- printSdl from the release tree: identical to the published GraphQL snapshot.
- darpan-ui CI green on `93c03f9`; darpan backend CI on `3bec83d3` was still running at the cut.
- Not run: full suites; no UAT or browser smoke before prod.

## Deferred items

- Gorjana schedule 100000 set to Saturday (DAR-BE-463), on Aditi's yes after the deploy.

## Rollback or fallback notes

- Redeploy the `v3.9.0` image (`prod-v3.9.0-202612101026-6318d2e`) with app `v4.8.0`. The new column stays unused; a
  schedule held to some days fires after every run again.
