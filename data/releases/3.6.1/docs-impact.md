# Docs Impact For Darpan 3.6.1

Each shipped item names the page changed in each surface, or none with a reason. 3.6.1 is a hotfix on the 3.6 line: its
release notes fold into the one 3.6 section of `releases/updates.mdx` (no new public section, no GitHub release page).
Written by Session 025; pages written from the code at darpan e7066dcf, darpan-ui 54df695 and the component mains, not
seen in a browser.

## Product docs (docs.drpn.ai)

| Item | Change | How-to | Reference | Troubleshooting | Setup / service details |
| --- | --- | --- | --- | --- | --- |
| DAR-BE-420 connection bin | delete moves a connection to the bin; Show archived + Restore; SFTP delete; purge after the window | none: the bin is described on each connection's setup page (right) | `reference/glossary.mdx` (Connection bin) | `troubleshooting/connections.mdx` (a deleted connection is in the bin; the audit refusal) | `guides/setup-shopify.mdx`, `guides/setup-hotwax.mdx`, `guides/connect-netsuite.mdx`, `guides/connect-sftp.mdx` (new Delete a server), `guides/connect-database.mdx` (API bin and restore) |
| DAR-BE-399 count-first lockout | codes refused during a lockout; an uncountable attempt refused; a password set keeps a lock or disable | `guides/manage-users-and-access.mdx` (Reset Password does not re-enable) | `reference/auth-and-access.mdx` (two lockout rows) | `troubleshooting/login-and-session.mdx` (lockout paragraph) | none: no connection changes |
| DAR-BE-402 exact record keys | "SO1", "so1", "SO1 " are three findings | none: no step changes | none: the composite-key reference covers run keys, which were already exact | `troubleshooting/audits.mdx` (Two findings for what looks like one record) | none |
| DAR-BE-404 one counts record (OC-1 to OC-4) | tiles, history, diff page, search and the run message read stored counts | `guides/review-results.mdx` (tiles match history and notification) | `reference/reconciliation-runs.mdx` (How differences are counted) | none: the counts now agree, so there is nothing new to diagnose | none |
| DAR-BE-400a/b + OC-B | uploads take the staged pipeline (steps, conclusions, HIDE, No data, cancel between steps); a scheduled result is named after its saved run | `guides/review-results.mdx` (scheduled result name) | `reference/reconciliation-runs.mdx` (Stage sequence: upload steps, CONCLUDE on uploads, cancel) | `troubleshooting/file-upload.mdx` (No data after an upload) | none |
| DAR-BE-413 streamed result page and CSV | a cut-off result is refused with a named problem | `guides/review-results.mdx` (pointer) | none: no field or status changes | `troubleshooting/reconciliation-runs.mdx` (A result cannot be shown: the three messages) | none |
| DAR-BE-417 access scope + OC-417b | no visible change; an admin-owned query schedule is no longer switched off | none: no step changes | `reference/queries.mdx` (OWNER_LOST row) | none | none |
| DAR-BE-418 Keep extract identity | a stale set-aside list no longer applies to a re-read file | none: a correctness fix with no step or label | none: the set-aside section describes filters, which are unchanged | none: there is no new message | none |
| DAR-BE-419 facade envelope | contract-neutral | none: internal refactor, no behaviour change | none | none | none |
| DAR-BE-414a rule set KieBase cache | engine internals | none: internal refactor, no behaviour change | none | none | none |
| DAR-BE-409 landed extract path | one resolver | none: internal refactor, no behaviour change | none | none | none |
| DAR-OPS-030 component CI + BouncyCastle pin | CI and build only | none: CI only | none | none | none |
| DAR-OPS-029 / DAR-OPS-026 test guards; Lane A follow-ups (51f9f1c3, 4c91fb89) | XmlStaticReferenceGuardTest, ScheduleJobDefaultsSmokeTests, wildcardIsLinear; a result described from its bounded header | none: tests and internal refactor, no behaviour change | none | none | none |
| DAR-UI-166 / 165 / 167 (app 4.5.1) | every popup on one dialog (Esc, outside press, focus back); mascot entries keyed by id | none: no label, step or route changes; kept out of the release notes (Coordinator 10:46) | none | none | none |

The 3.6.0 pack's post-cut list (automation window note, audit report and troubleshooting "Not checked this morning.", sign-in
guide, database reference, Shopify endpoints-on note, rules-board "needs a path") is outside this hotfix and stays owed in
darpan-docs. One of them is closed here as a side fix: the service catalog's Shopify row said a new install starts with no
endpoint on (3.6.0 turned every endpoint on).

## GraphQL reference (developers.drpn.ai)

- SDL compared against: the 3.6.1 floor stack's local SDL (`http://localhost:8080/rest/s1/graphql/sdl`, darpan e7066dcf,
  moqui-gql 54200b1; the release commit changes no entity, service or GraphQL file): it matches the snapshot.
- Snapshot refreshed: none: the SDL is unchanged since 3.6.0 (moqui-gql 54200b1 changes access checks, not the schema).
- GraphQL changelog: none: no schema change.
- Hand-written GraphQL pages: none: no query, field or cost rule changed.

## Service catalog and public OpenAPI

- Service catalog: `api-reference/service-catalog.mdx`: the six new methods (`delete#SftpServer`, `restore#SftpServer`,
  `restore#NsAuthConfig`, `list#BinnedConnections`, `restore#ShopifyAuthConfig`, `restore#HotWaxOmsRestSourceConfig`),
  the bin behaviour on each connector's delete and list, the header moved to 3.6.1 (contract 7; it said 3.4.0), and the
  Shopify install row's endpoints-on fix. `check_service_catalog.py` 344/344.
- Public OpenAPI: `api-reference/openapi.json` regenerated with `scripts/public_openapi.py` from the 3.6.1 contract
  (version 3.6.1, contract 7, 244 public methods; 6 added, none removed).
- API changelog: `api-reference/changelog.mdx`: a "Darpan 3.6.1" entry under contract 7 (six methods, `binned` and
  `pausedAutomationIds` on deletes, `includeArchived` on lists, `counts` on `get#GeneratedOutputDifferences`, the shared
  reply interface) and the table row (3.6.0, 3.6.1; 244). database-darpan's `restore#DatabaseSourceConfig` is outside the
  generated contract; the database connection guide documents it.

## Engineering and self-host docs

- Runtime baseline: none: unchanged (JDK 21, Moqui 4, Bitronix, Spark 4.2.1, Drools 10.2.0); `build.gradle` only pins
  BouncyCastle `[1.80,1.81)` to 1.80.2, the jar the range already resolved to.
- Backend:
  - `backend/data-access-and-tenancy.mdx`: one access scope per request (DAR-BE-417) and the connection bin (DAR-BE-420).
  - `backend/component-layout.mdx`: the two new EECA files.
  - `backend/service-layer.mdx`: the FacadeEnvelope interface (DAR-BE-419).
  - `backend/reconciliation-engine.mdx`: run path split and staged uploads (DAR-BE-400a/b), Keep extract identity
    (DAR-BE-418), the counts record (DAR-BE-404), streamed result page and CSV (DAR-BE-413).
  - `backend/rules-and-schemas.mdx`: the rule set KieBase in Moqui's cache (DAR-BE-414a); the nonexistent
    `clear#RuleSetCache` dropped.
  - `backend/operations-and-validation.mdx`: retention's `CONNECTION_BIN` pass and its setting.
  - `backend/migrations.mdx`: `REKEY_MASCOT_ACTIONS`, `EXACT_RECORD_KEYS`, `ORPHAN_KEPT_DATA`, plus the eight 3.4.16 to
    3.6.0 migrations the table lacked.
  - DAR-BE-409: none: no engineering page describes the landed-path stamp.
- Self-host:
  - `self-host/production.mdx`: "Upgrading to 3.6.1" (pins, the four repos that ship as one set, fork at `3befa4e2` or
    later, upgrade data, new columns, the three migrations with dry runs, resume retention, app 4.5.1).
  - `self-host/troubleshooting.mdx`: sign-in refusals (the `could not be counted` and `[CNTFAIL]` log lines; a password
    reset does not re-enable a user).

## Release notes and roadmap

- `releases/updates.mdx`: hotfix consolidation: the v3.6.0 section becomes `v3.6.1` (builds to deploy: darpan 3.6.1, app
  4.5.1, CLI 0.7.2), one story for the 3.6 line, with
  3.6.1's changes marked "(3.6.1)" in Run results, Audits, Sign-in and access, Connections and Settings, and a 3.6.1
  Operators line.
- `releases/roadmap.mdx`: "Recently shipped" is v3.6.1 (the 3.6 card, retitled and rewritten) and v3.5.9; "Up next"
  unchanged (Fulfillment reconciliation, not shipped). No security hardening or internal refactor on the roadmap.
