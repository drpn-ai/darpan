# Darpan 3.9.5 Release Notes

Release date: `2026-12-11`

## Scope note

Release `3.9.5` is a hotfix on 3.9.4, cut from `main`. Aditi 2026-12-11 11:22 IST: "release and deploy as a hotfix",
for DAR-BE-476 so Malbon's outstanding-in-NetSuite insight (DAR-CLIENT-017) reads past months re-checked every morning.
It carries everything pushed to `main` after the 3.9.4 cut:

- DAR-BE-476: an audit can re-check its ended periods' open findings every morning, as far back as set.
- DAR-BE-474: a cause's fix line names a list's items, never "([])".
- `5086c5e5`: CI pins moqui-jexl to v0.2.3 (CI only).

## Repo targets

- `drpn-ai/darpan` `v3.9.5`: main `e0399850` plus the release commit.
- Not re-cut (no code since their tags): darpan-ui `v4.8.7`, darpan-agent `v0.8.2`, darpan-hotwax `v1.8.0`,
  shopify-darpan `v0.16.0`, netsuite-darpan `v0.12.0`, database-darpan `v0.4.4`, moqui-gql `v1.2.0`, moqui-jexl
  `v0.2.3`, moqui-sftp `v1.0.3`; moqui-rules stays `v0.2.2` (its one commit since adds the licence file).
- `drpn-ai/darpan-docker-config` `v3.9.5`: `docker/prod/Dockerfile` moves `DARPAN_REF`.

## User-visible changes

- **Past months stay current.** An audit can keep re-checking the open findings of periods that have ended: each
  morning, after its own check, it reads them again by key and closes the ones now fixed, the most recent 1 to 120
  periods or every one. Off until switched on per audit with `save#AuditSettings` (`recheckEndedPeriods`); no app
  control yet (DAR-BE-476).
- **Fix lines name their records.** "Import the NetSuite fulfillment IF1, IF2 of line ...", never "([])"; a fix with
  nothing to name falls back to its general wording (DAR-BE-474; Malbon R8, 101 findings).

## Operator-visible changes

- `Audit` gains `recheckEndedPeriods` and `recheckPeriodsBack`; Moqui's add-missing creates the columns at boot.
- Switched on, an audit automation's morning run appends keyed verify windows after its own (at most 100 orders each,
  recorded under each period's latest report day). The run keeps the morning window's name; the after-audit insight
  and run update fire once all windows are done.

## Upgrade data

- None. `data/upgrade-data.xml` is empty for 3.9.5; no migration.

## Verification

- Focused backend suites green in an isolated clone (`release-checklist.md`). No UAT step (UAT backend answering 502).

## Deferred items

- UAT test of both items.
- An app control for the re-check setting (Audit settings).
- MALBON month-close `recheckEndedPeriods` on (after deploy, Aditi's yes).

## Rollback or fallback notes

- Deploy the 3.9.4 image again. The two columns stay unused; a switched-on audit stops re-checking ended periods.
