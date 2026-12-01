# Darpan 3.6.3 Release Notes

Release date: `2026-12-01`

## Scope note

Release `3.6.3` is a backend patch on 3.6, cut the same evening it deploys so November's month close can be re-run on
whole days (Aditi 2026-12-01: "Release 3.6.3", "Ship everything on main"). It carries every commit on `main` since
`v3.6.2`: the audit's whole-day report (DAR-BE-438), summed repeated keys (DAR-BE-439), the shared-read filter fix
(DAR-BE-430), the Shopify re-check search cap fix (DAR-BE-440), Moqui 4.0.1 (DAR-BE-435), the knowledge tier rows
(DAR-BE-161), the GraphQL API key methods (DAR-DOCS-010) and DRP-173/174, plus two test fixes that turned `main` green.

Deferred: the darpan-ui release with the Tenant Settings API keys section (DAR-DOCS-010 UI, 2028ea0 + 68dc292), its
docs.drpn.ai and developers pages (written after the deploy, by the Documentation session), and re-enabling the read by
change on GORJANA query 100307 (waits for this release to be verified on prod).

## Repo targets

- Backend repo: `drpn-ai/darpan` `main`, tag `v3.6.3`.
- Components re-cut: `drpn-ai/shopify-darpan` `v0.13.3`, `drpn-ai/darpan-agent` `v0.5.4`, `drpn-ai/moqui-gql` `v1.1.4`.
- Not re-cut (licence file only since their 3.6.x tag): `darpan-hotwax` (`v1.5.2`), `netsuite-darpan` (`v0.9.1`),
  `database-darpan` (`v0.4.3`), `moqui-rules` (`v0.2.2`); `moqui-jexl` unchanged (`v0.2.2`).
- `drpn-ai/darpan-docker-config` `v3.6.3`: `docker/prod/Dockerfile` pins the four re-cut tags; it already carries
  DAR-BE-435's framework `master` (upstream 4.0.1 merge) and moqui-runtime `726c3ef75779e2f7b4a7449766af4585e838bda1`.
- UI: not included (prod app stays `v4.5.4`).

## User-visible changes

- Each morning's audit reads whole days, through the end of yesterday, and reports that day. The run on the 1st closes
  the month just ended, so its last day is no longer left unread; a system read by date is no longer compared with the
  first hours of another (the RAILS R6 "Shopify side read no records" alarm on 2026-12-01). The audit page opens on
  yesterday once the morning's run has run.
- Older open findings are re-checked in Shopify however many there are; a re-check of more than about 190 orders no
  longer stops with "Older findings were not re-checked".
- Checks that read the same NetSuite query share one read only when they read it with the same filters, so a check
  that looks at part of the query no longer judges lines outside it.
- A run side can add up its records under one key (set by the Darpan team): two credit memos for one return compare
  as one credit.
- GraphQL API keys can be listed, created, rotated and disabled through the API by a tenant admin (the app's section
  ships with the next app release).

## Operator-visible changes

- Moqui 4.0.1 (framework fork merge + upstream runtime), fetched by commit. Sign-in timing reads the realm's
  `PASSWORD_COMPARED` flag. `update#Password` is no longer a remote service.
- A scheduled audit run reports the day before its fire. A sync pair's lag allowance counts from the end of that day,
  so a 1,440-minute allowance (GORJANA's sale periods) now holds a day after the day ends: its reports land two days
  late unless the allowance is lowered.
- `duplicateKeyHandling` takes `SUM:<field>[,<field>]` on `save#RuleSetRun` (blank and `FINDING` as before).
- New table `ProductKnowledgeEntry`, new nullable column `KnowledgeEntry.audience`; `darpan-admin kb publish` fills the
  product tier (optional, after the deploy).
- API contract stays at `7`: four new methods (`list/create/rotate/disable#GraphqlApiKey`).

## Rollback or fallback notes

- Redeploy the `v3.6.2` image (`darpan-docker-config` `v3.6.2`). No migration runs, so nothing to undo: the new table and
  column stay and are ignored, and the framework returns to the pre-4.0.1 fork commit. Audit reports filed under the
  new report day stay; the next 3.6.2 morning reports its fire date again.

## Upgrade data

- Generated from the generic seed files against `v3.6.2`; nothing hand-authored.
- Current upgrade file: `runtime/component/darpan/data/upgrade-data.xml` (2,469 `AppContentEntry` rows: the mascot's API
  key entries and the regenerated seed marks of the others; 36 lines of content change).
- Release-pack mirror: `upgrade-data.xml`; candidate review: `upgrade-data-review.md`.
- Previous current file archived at `data/releases/3.6.2/upgrade-data.xml`, byte-identical to the `v3.6.2` root.
- Load path: the image's boot load of every darpan-seed file (`DARPAN_LOAD_UPGRADE_DATA=Y`, the prod default). No
  migration to run.

## Verification

- Release gate in an isolated clone at the release state: see `release-checklist.md` "Verification".
- `verify_release_pins.py --version 3.6.3` before the docker-config tag.
- After the deploy: the first morning reports yesterday; GORJANA RS_100016 RECHECK succeeds; the November month close is
  re-run with a full read on RAILS, GORJANA, MALBON and DOLLS_KILL (Aditi 2026-12-01).

## Deferred items

- darpan-ui release with the API keys section (DAR-DOCS-010) and its user/integrator docs.
- Re-enabling GORJANA query 100307's read by change (DAR-BE-430).
- Sharing one unfiltered read and filtering per check (DAR-BE-430 follow-up).
- DRP-179 (both sides kept nothing reads as KEPT_NOTHING).
