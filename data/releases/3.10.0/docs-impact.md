# Docs Impact For Darpan 3.10.0

Every shipped item needs a decision in each column: the page path you changed
(for example `guides/audits.mdx`), or `none: <reason>`. `verify_release_docs.py`
fails when a page named here was not changed in its docs repo since the previous
release tag. Release notes alone do not count as documenting a change.

## Product docs (docs.drpn.ai)

Repo `darpan-docs`. How-to = `getting-started/`, `guides/`; reference = `reference/`;
troubleshooting = `troubleshooting/`; setup = the connection and integration guides
(the `connect-*` and `setup-*` guides). Grep every UI label you write against
`darpan-ui/src` (see `darpan-docs/AGENTS.md`).

| Item | Change | How-to | Reference | Troubleshooting | Setup / service details |
| --- | --- | --- | --- | --- | --- |
| DAR-OPS-027 | DAR-OPS-027: an instance with DARPAN_IMPORT_CHAT_WEBHOOKS off never writes a chat space... | none: an operator env var, no user step or label | none: no user-facing reference | none: operator-only; covered in developers self-host/production.mdx | none: not a connection setting; operator env var in developers self-host/production.mdx |
| DAR-BE-471 | DAR-BE-471: a reaped audit execution asks for that morning's run update, as a finished ... | guides/audits.mdx | none: no field or status added | troubleshooting/audits.mdx | none: no connection change |
| DAR-BE-470 | DAR-BE-470: every new transaction in darpan core carries the tenant. Moqui's runRequire... | none: tests-guarded internal guard, no visible change | none: no user-facing contract | none: no failure a user sees | none: engineering only (developers backend/data-access-and-tenancy.mdx) |
| DAR-UI-141 | DAR-UI-141: mascot seed regenerated (tab-tenant words for sign-in, activeTenant, tenant... | guides/manage-users-and-access.mdx, getting-started/ask-darpan-navigation.mdx, getting-started/core-concepts.mdx, guides/audits.mdx | reference/auth-and-access.mdx, reference/glossary.mdx | troubleshooting/login-and-session.mdx, troubleshooting/audits.mdx | none: no connection change |
| DAR-ADMIN-017 | DAR-ADMIN-017: SQL runner reads on the app's own connection (Aditi 2026-12-11: no separ... | none: admin app only, not in the product app | none: operator-only (developers api-reference and self-host/production.mdx) | none: no user-facing failure | none: operator setting, in developers self-host/production.mdx |
| DAR-BE-308 | DAR-BE-308 T3: limits.sharedPacing — a data-defined GraphQL read takes its turns with t... | none: read pacing is internal, no step or label changes | none: data-definition keys are engineering (developers backend/reconciliation-engine.mdx) | none: no new failure a user sees | none: HotWax setup unchanged; reads already pace to HotWax's cost limit as setup-hotwax says |
| DAR-BE-478 | DAR-BE-478: an automation only statements turned off use is paused, on the audit's time... | guides/audits.mdx | none: no field or status added | troubleshooting/audits.mdx | none: no connection change |
| DAR-BE-479 | DAR-BE-479: the old chat-space webhook column is no longer read or written, and a migra... | none: storage cleanup, chat spaces work as before | none: the field left the API in an earlier release | none: no user-facing failure | none: chat space setup unchanged |
| DAR-BE-480 | DAR-BE-480: an insight webhook posts only to an https URL the outbound policy allows | none: the webhook is set through the API or CLI, steps unchanged | reference/insights.mdx | troubleshooting/insights.mdx | none: connection setup pages unchanged; the refusal names the connection's address |
| DAR-BE-481 | DAR-BE-481: the returns connector keeps destinationFacilityId | none: no new step | none: no reference table lists return fields | none: no new failure | guides/setup-hotwax.mdx |
| DAR-BE-475 | DAR-BE-475: a condition reads a list field as its items, an empty one as blank | guides/review-results.mdx | none: the condition tests are documented in the how-to | none: no new failure | none: no connection change |
| DAR-BE-464 | DAR-BE-464: a 'Product not in NetSuite' cause names every such product of the order, by... | guides/audit-report.mdx | none: no field or status added | none: no new failure | none: no connection change |
| DAR-OPS-034 | DAR-OPS-034: issue#LoopKey refuses an account that must still change its password | none: the agent loops are Darpan's own operation, no user step | none: issue#LoopKey is operator-only (developers api-reference) | none: no user-facing failure | none: no connection change |
| DAR-OPS-034 (agent loops) | Darpan's own agent loops watch prod on a schedule (triage of Unexplained findings, log errors to fixes, cheaper reads, a morning digest, replies); a dry week from 11 Dec, triage applying on Gorjana only (at most 2 a day) | none: Darpan's own operation with no user step; announced first in releases/updates.mdx and on the roadmap card | none: no user-facing contract | none: no user-facing failure | none: the loops run outside the backend image; no connection change |
| DAR-OPS-034 (in-run triage) | An audit run is triaged on the audit's Unexplained findings (darpan 9513dc49); run triage says 'is set' / 'is blank' (darpan-agent f3b6974, 0.8.3) | none: Darpan's own operation, no user step | none: no service or field changed | none: no new refusal a user sees | `self-host/upgrade-notes.mdx` (v3.10.0: darpan-agent 0.8.3, in-run triage) |
| 63a09f99 (tests only) | CI (tests only): schedule counts carry DAR-BE-467's job; the data-defined extract also ... | none: tests only | none: tests only | none: tests only | none: tests only |
| UI be274f0 | DRP-239: Insight input sentence reads as one sentence | guides/insights.mdx | none: the read reference lists sources, not the sentence | none: wording polish, no failure | none: no connection change |

## GraphQL reference (developers.drpn.ai)

- SDL compared against (local stack at the release commit, then prod after deploy): printSdl from the release clone
  (moqui-gql `v1.2.0`, the only component with `*.gql.xml`, unchanged since 3.8.0); prod `--sdl-url` after the deploy
- GraphQL snapshot refreshed and pages regenerated, or `none: schema unchanged`: none: schema unchanged
- GraphQL changelog entry `## Darpan 3.10.0`, or `none: schema unchanged`: none: schema unchanged
- Hand-written GraphQL pages touched (overview, tasks, search syntax, examples), or `none: <reason>`: none: no public
  GraphQL type, field or search term changed (the one model change, TenantChatSpace's old webhook field, is not exposed)

## Service catalog and public OpenAPI

- `api-reference/service-catalog.mdx`: every contract method documented, none phantom: `scripts/check_service_catalog.py` OK, 358 of 358; rows changed for `get#ServerInfo`, `get#SqlQueryResult`, `issue#LoopKey`, `import#ConfigBundle`, `save#TenantQuerySchedule`
- `api-reference/openapi.json` regenerated with `scripts/public_openapi.py` at version 3.10.0: done (contract 9; public paths unchanged, only `admin.*` changed and those are stripped)
- `api-reference/changelog.mdx` entry for added, changed or removed methods, or `none: <reason>`: `api-reference/changelog.mdx` (contract 9: `serverInfo.sqlReadOnlyConfigured` removed, `SQL_READONLY_NOT_CONFIGURED` gone, `issue#LoopKey` refusal)

## Engineering and self-host docs

- Runtime baseline (JDK, Moqui, Spark, Drools, transaction manager, JVM flags) matches `build.gradle` in `backend/operations-and-validation.mdx` and `self-host/`: `backend/operations-and-validation.mdx` (MySQL Connector/J 9.7.0 corrected to 26.10.0, stale since DAR-OPS-015; the rest matches: JDK 21, Moqui 4.0.1 fork with Bitronix, Spark 4.2.1, Drools 10.2.0, Gradle 9)
- Backend pages changed for new services, entities, engine or tenancy behaviour (`backend/`), or `none: <reason>`: `backend/reconciliation-engine.mdx` (limits.sharedPacing, changeRead, schedules follow statements, reaped audit update, R7 order lines), `backend/data-access-and-tenancy.mdx` (X-Darpan-Tenant per tab, TenantAccessSupport.runRequireNew), `backend/service-layer.mdx` (insight webhook through OutboundHttpPolicy), `backend/migrations.mdx` (OFF_STATEMENT_PAUSE, SCRIPT_BODY_NULLABLE row that was missing, CHAT_WEBHOOK_URLS and ORPHAN_SCHEMA_DROPS notes)
- Self-host and deploy pages changed for new config, env vars, ports, components or failure modes (production, troubleshooting), or `none: <reason>`: `self-host/production.mdx` (SQL runner needs no datasource, `darpan_sql_ro_*` gone, `DARPAN_IMPORT_CHAT_WEBHOOKS`), `self-host/upgrade-notes.mdx` (## v3.10.0)
- Engineering process pages (`engineering/`), or `none: <reason>`: none: no change to the build, test or release process

## Release notes and roadmap

- `releases/updates.mdx` carries this release (hotfixes fold into the release line): `releases/updates.mdx` (v3.10.0 block)
- `releases/roadmap.mdx` "Recently shipped" and "Up next" rotated: `releases/roadmap.mdx` (v3.10.0 and v3.9.5; the NetSuite-product-id item removed, shipped by DAR-BE-464)
