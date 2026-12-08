# Darpan 3.7.2 Release Notes

Release date: `2026-12-08`

## Scope note

Release `3.7.2` is a backend-only patch on 3.7. Aditi 2026-12-08 17:43 IST: "yes" to cutting 3.7.2 and deploying it to
prod, after "fix the bug" (16:44) and "push and deploy" (16:54). It carries DAR-BE-460: during a peak period that holds an
audit's due checks past their time, an audit read with no date opened the empty scheduled morning, so gorjana's
month-close page and the HotWax NetSuite report (DAR-BE-458's `auditReport` source) read every statement as not run.

Cut from UAT build `uat-main-202612081124-e864bca` (darpan `eb8cf9e5`; every other component at its 3.7.1 release commit).

## Repo targets

- Backend repo: `drpn-ai/darpan` `main`, tag `v3.7.2`.
- Not re-cut: `darpan-hotwax` (`v1.6.1`), `shopify-darpan` (`v0.14.1`), `darpan-agent` (`v0.6.1`), `netsuite-darpan`
  (`v0.10.0`), `database-darpan` (`v0.4.3`), `moqui-gql` (`v1.1.4`), `moqui-rules` and `moqui-jexl` (`v0.2.2`): no
  commits since their tags. Framework and moqui-runtime unchanged.
- UI: none. App stays at `v4.6.2`.
- `drpn-ai/darpan-docker-config` `v3.7.2`: `docker/prod/Dockerfile` moves `DARPAN_REF` only.

## User-visible changes

- While a peak period holds an audit's morning checks past their time (a sync pair's lag allowance), the audit page, and a
  query reading the audit, open on the morning the held checks reported, not the empty scheduled one that read "not run".
  A morning with a run never moves, and with no hold an empty morning still shows, so a missed morning stays visible.

## Operator-visible changes

- An audit read with no date (`get#AuditReport`, the `auditReport` query source) asks the peak gate whether the audit's
  automations are held only when the scheduled morning has no run: one peak-period read per such request.
- No new table, column, method, setting or migration. API contract stays at `7`.

## Upgrade data

- Generated from the generic seed files against `v3.7.1`: no record changed, so the current upgrade file is empty.
- Previous current file: `data/releases/3.7.1/upgrade-data.xml`, byte-identical to the `v3.7.1` root.

## Verification

- Focused tests in `backend-worktrees/rel-3.7.1`: `AuditHeldMorningTests` 6/6, `AuditDefaultMorningTests` 8/8,
  `AuditMorningsSmokeTests` 12/12 (incl. the held case through the real peak gate), `StaticSeamResetGuardTests` 5/5.
- UAT `uat-main-202612081124-e864bca`: deployed healthy; gorjana's month-close blank date unchanged on a morning with runs.
  UAT has no held audit (no peak period, fires stopped 26 Nov), so the held case is proven by tests only.
- Prod after the roll (read-only): gorjana's month-close blank date opens a morning with runs.

## Rollback or fallback notes

- Redeploy the `v3.7.1` image (`darpan-docker-config` `v3.7.1`). Nothing to undo.

## Deferred items

- DAR-BE-418 stale switch (`KeepArtifacts.ACCEPT_UNIDENTIFIED = false`), unchanged.
