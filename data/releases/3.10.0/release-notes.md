# Darpan 3.10.0 Release Notes

Release date: `2026-12-11`

## Scope note

Release `3.10.0` is a minor release cut on 2026-12-11 from what UAT ran (darpan `b7d70357`, darpan-hotwax `e5970a5`,
darpan-agent `a3dfcd6`, app `be274f0`, UAT 16:27 IST) plus two commits that went to prod without a UAT run, on Aditi's
call (17:02 IST, "skip UAT"): darpan `9513dc49` and darpan-agent `f3b6974`. They are proven by unit and smoke tests
(RunTriageSupportTests, RunTriageSmokeTests, RunTriageWriterTests) and by the GORJANA triage test after the deploy. Aditi 2026-12-11 16:07 IST: "we can cut the release"; 17:00 IST: "a
couple new commits.. include those and then create a release" (darpan `9513dc49`, darpan-agent `f3b6974`). It is a minor, not a patch, because API
contract 8 -> 9 (`get#ServerInfo` drops `serverInfo.sqlReadOnlyConfigured`, DAR-ADMIN-017).

It leads with the agent loops (DAR-OPS-034). They run outside the backend image (their own AWS task); this release
carries the backend changes they needed (`511e8106`, `9513dc49`, darpan-agent `f3b6974`). Since 2026-12-11 15:57 IST all five loops run on schedule in a
dry week: they read, propose and draft, but send and change nothing. Triage is live on GORJANA only, from 16:13 IST, at
most 2 applied re-categorisations a day; other tenants and loops go live tenant by tenant on Aditi's yes.

Everything else pushed to `main` after the 3.9.5 cut:

- DAR-OPS-034: a loop key is refused up front for an account that must still change its password (`511e8106`); an
  audit run is triaged on the audit's own Unexplained findings, not every unexplained row of the run (`9513dc49`); run
  triage says a field "is set" or "is blank", never quoting a record's date (darpan-agent `f3b6974`).
- DAR-BE-464: an R7 "Product not in NetSuite" cause names every such product of the order by SKU and HotWax product,
  and the finding lists the order's lines (`14a698da`, `b7d70357`).
- DAR-BE-478: an automation that only switched-off statements use is paused, on the audit's time and zone
  (`b790c173`); OFF_STATEMENT_PAUSE pauses the ones left running from before (`0f8fa945`).
- DAR-BE-479: the old chat-space webhook column is no longer read or written, and the field leaves the entity model so
  ORPHAN_SCHEMA_DROPS can drop it (`a79291bc`, `dfeb2857`).
- DAR-BE-480: an insight webhook posts only to an https URL the outbound policy allows (`a341b655`).
- DAR-BE-471: a reaped audit execution still asks for that morning's run update (`2dd314e3`).
- DAR-BE-470: every new transaction carries the tenant (`d5638da2`).
- DAR-BE-475 part 2: a condition reads a list field as its items, an empty one as blank (`98d35116`).
- DAR-BE-481: the HotWax returns read keeps the return's facility, `destinationFacilityId` (`2dac6654`, hotwax `e5970a5`).
- DAR-BE-308 T3 + T4: data-defined HotWax reads take the tenant's shared pacing turn, and read by change
  (`df98f375`, `71e30348`, `66456aac`; hotwax `e9bd7c1`, `203bdf5`).
- DAR-ADMIN-017: the admin SQL runner reads on the app's own connection, read-only and always rolled back; the
  `darpan_sql_readonly` datasource is gone (`856a19f3`).
- DAR-OPS-027: with `DARPAN_IMPORT_CHAT_WEBHOOKS=off` a config bundle never writes a chat space's webhook (`8f190201`).
- DAR-UI-141: each browser tab keeps its own tenant (app `185f805`; mascot seed `87666cbb`).
- DRP-239: the insight input sentence reads as one sentence (app `be274f0`).
- Tests only: `63a09f99` updates three CI tests main was red on (schedule job counts since 3.9.4; the data-defined
  extract's `changeMark` output). It changes no src/main or data file.

## Repo targets

| Repo | Tag | Release commit on |
| --- | --- | --- |
| `drpn-ai/darpan` | `v3.10.0` | `9513dc49` + `63a09f99` (tests only) |
| `drpn-ai/darpan-hotwax` | `v1.9.0` | `e5970a5` |
| `drpn-ai/darpan-agent` | `v0.8.3` | `f3b6974` |
| `drpn-ai/darpan-ui` | `v4.8.8` | `be274f0` |
| `drpn-ai/darpan-docker-config` | `v3.10.0` | `92827c8`; `docker/prod/Dockerfile` moves `DARPAN_REF`, `DARPAN_HOTWAX_REF`, `DARPAN_AGENT_REF` |
| `drpn-ai/darpan-admin-ui` | none (no tags) | deploy `e0fe73a` with this backend (drops the read-only-user gate) |

Not re-cut (no code since their tags): shopify-darpan `v0.16.0`, netsuite-darpan `v0.12.0`, database-darpan `v0.4.4`,
moqui-gql `v1.2.0`, moqui-jexl `v0.2.3`, moqui-sftp `v1.0.3`; moqui-rules stays `v0.2.2` (its
one commit since adds the licence file). darpan CLI `0.8.1` shipped earlier today on Homebrew.

## User-visible changes

- **Agent loops.** Darpan's own agents now watch prod on a schedule: one triages an audit's Unexplained findings, one turns log
  errors into fixes, one looks for cheaper reads, plus a morning digest and replies. A dry week from 11 Dec: they
  propose and draft but change nothing, except triage on Gorjana, which applies at most 2 re-categorisations a day.
- **Every tab keeps its own tenant.** Opening another tenant's link in a new tab no longer switches tabs already open.
- **"Product not in NetSuite" names the products.** The cause reads "SKU Diagnostics, HotWax product 1234" for every
  such product of the order, in SKU order, and the finding lists the order's lines.
- **A switched-off statement stops reading.** Its automation is paused on the audit's own time and zone.
- **A stopped check no longer holds back the morning update.** The client room gets the update with the checks that
  ran; only Darpan's alerts room names the stopped check.
- **Insight webhooks are https only.** A schedule save, and every post, refuse an http:// or policy-blocked URL.
- **Conditions on a list field.** "Blank" and "not blank" work on a list field, and a check shows "IF1, IF2" or
  nothing, never "[]".

## Operator-visible changes

- API contract 9: `admin.SystemAdminServices.get#ServerInfo` no longer returns `serverInfo.sqlReadOnlyConfigured`.
  The admin app `e0fe73a` no longer reads it; deploy it with this backend.
- The `darpan_sql_readonly` datasource and the `darpan_sql_ro_*` settings are gone. The SQL runner opens a fresh pool
  connection on the app's own datasource, `START TRANSACTION READ ONLY` on MySQL, always rolled back.
- `TenantChatSpace.googleChatWebhookUrl` leaves the entity model; its column stays until ORPHAN_SCHEMA_DROPS drops it.
- Data definitions gain `limits.sharedPacing` and a top-level `changeRead`; darpan-hotwax 1.9.0 registers the HOTWAX
  pacer and change reader. darpan 3.10.0 and darpan-hotwax 1.9.0 move together.
- `DARPAN_IMPORT_CHAT_WEBHOOKS=off` (env) stops a config bundle writing chat-space webhooks; set on UAT, unset on prod.
- `issue#LoopKey` refuses an account with `requirePasswordChange=Y`: sign in once and set a password, then issue.

## Upgrade data

- `data/upgrade-data.xml`, 2,663 records, type `darpan-seed` (every boot loads it too):
  - 2,660 app-content rows: the mascot seed restated (DAR-UI-141 words), as each release since 3.3.0 does.
  - 2 migration registry rows: CHAT_WEBHOOK_URLS (seq 178, description only) and OFF_STATEMENT_PAUSE (seq 330, new,
    disabled).
  - 1 connector row: OMS_RETURNS_GQL keeps `destinationFacilityId` (DAR-BE-481).
- No new brain codes. No FK hazard: no new parent rows (every route an anchor names already exists).

## Prod steps owed, in order

1. Live-runs check, then Aditi's prod yes: app `v4.8.8`, then backend `--ref v3.10.0`, then admin app `e0fe73a`.
2. OFF_STATEMENT_PAUSE (UAT first): dry run, expect about 6 (GORJANA 100110 and 100111, RAILS 100435, MALBON 100512,
   DOLLS_KILL 100116 and 100117); then enable and run.
3. DAR-BE-479: CHAT_WEBHOOK_URLS dry run (expect nothing to copy); then ORPHAN_SCHEMA_DROPS dry run and `--force`
   on Aditi's yes, which drops `TENANT_CHAT_SPACE.GOOGLE_CHAT_WEBHOOK_URL`.
4. Once the column is gone on prod: `darpan-docker-config/aws/uat-clone-scrub.sql` drops `GOOGLE_CHAT_WEBHOOK_URL` from
   the TENANT_CHAT_SPACE UPDATE and read-back (else the next UAT restore's scrub errors).
5. Triage test on GORJANA's month-close audit (Aditi): an audit run's in-run triage reads the audit's Unexplained
   findings (9513dc49). After the deploy, before the email.
6. `verify_release_docs.py --sdl-url https://api.drpn.ai/rest/s1/graphql/sdl`.
7. Release email led by the agent loops (Lane 1 drafts it): after the prod deploy and Aditi's OK on the text.

## Verification

- See `release-checklist.md`.

## Deferred items

- DAR-BE-308 Task 5 (order items cutover), held for the January peak.
- Agent loops live beyond GORJANA triage: tenant by tenant on Aditi's yes after the dry week.

## Rollback or fallback notes

- Deploy the 3.9.5 image (`DARPAN_REF v3.9.5`, `DARPAN_HOTWAX_REF v1.8.0`, `DARPAN_AGENT_REF v0.8.2`) and app `v4.8.7`. The schema change is
  additive until ORPHAN_SCHEMA_DROPS runs; do not run step 3 until the roll is settled. After the column drop, 3.9.5
  still boots (Moqui's add-missing re-creates an empty column).
