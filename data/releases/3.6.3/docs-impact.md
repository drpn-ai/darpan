# Docs Impact For Darpan 3.6.3

Every shipped item needs a decision in each column: the page path you changed
(for example `guides/audits.mdx`), or `none: <reason>`. `verify_release_docs.py`
fails when a page named here was not changed in its docs repo since the previous
release tag. Release notes alone do not count as documenting a change.

## Product docs (docs.drpn.ai)

Repo `darpan-docs`. How-to = `getting-started/`, `guides/`; reference = `reference/`;
troubleshooting = `troubleshooting/`; setup = the connection and integration guides. Grep every UI label you write against
`darpan-ui/src` (see `darpan-docs/AGENTS.md`).

| Item | Change | How-to | Reference | Troubleshooting | Setup / service details |
| --- | --- | --- | --- | --- | --- |
| backend d30b7b50 | DRP-174: a parsed data definition holds plain maps, so a run's parallel readers can share it | none: internal concurrency fix, no visible behaviour | none: no reference fact changes | none: no new message | none: no connector change |
| DAR-BE-435 | DAR-BE-435: sign-in timing reads the realm's PASSWORD_COMPARED flag (Moqui 4.0.1) | none: sign-in steps unchanged | none: no user-facing fact | none: no new message | none: no connector change |
| DAR-DOCS-010 | DAR-DOCS-010: tenant admins manage public GraphQL API keys through the facade | none: the app section ships with the next darpan-ui release; its Tenant Settings guide is written then (Documentation session) | none: same, with the UI | none: no new message before the UI | none: no connector change |
| DAR-BE-161 | DAR-BE-161: knowledge entries carry an audience; product tier rows published by an admin | none: admin- and agent-only (agent is off for users) | none: not a user surface | none: no user message | none: no connector change |
| DAR-BE-439 | DAR-BE-439: a compare side can add up the records under one key (SUM) | none: set by the Darpan team, no app control | reference/reconciliation-runs.mdx | none: no new message (a missing field adds a run warning, worded like the others) | none: no connector change |
| DAR-BE-438 | DAR-BE-438: a scheduled audit run reports the day before its fire | guides/audit-report.mdx | none: the audit report guide holds the rule | none: removes a false alarm, adds none | none: no connector change |
| DAR-BE-430 | DAR-BE-430: checks share a read only when they read with the same filters | none: internal read sharing | none: no user-facing fact | none: removes wrong findings, adds no message | none: no connector change |

## GraphQL reference (developers.drpn.ai)

- SDL compared against (local stack at the release commit, then prod after deploy): moqui-gql changes are description-only
  (b648ec4) plus facade outputs not in the SDL (b48da46); the developers snapshot was hand-matched by the Documentation
  session (darpan-developers 2b0450b) and is re-checked against prod after the deploy
  (`generate_graphql_reference.py --check --sdl-url https://api.drpn.ai/rest/s1/graphql/sdl`, Documentation session).
- Snapshot `graphql-reference/schema.graphql` refreshed and pages regenerated, or `none: schema unchanged`: done before
  the cut by the Documentation session (2b0450b); post-deploy check owed.
- `graphql/changelog.mdx` entry `## Darpan 3.6.3`, or `none: schema unchanged`: graphql/changelog.mdx (descriptions only; `auditReport` with no `date` answers the last reported day under DAR-BE-438).
- Hand-written pages touched (`graphql/overview.mdx`, `graphql/tasks/`, `search-syntax.mdx`, examples), or `none: <reason>`:
  the API key authentication pages are written after the deploy with the UI (Documentation session).

## Service catalog and public OpenAPI

- `api-reference/service-catalog.mdx`: every contract method documented, none phantom: api-reference/service-catalog.mdx
  (the API key methods in 32648e3; `publish#ProductKnowledge` and the knowledge audience at the cut; check_service_catalog 349/349).
- `api-reference/openapi.json` regenerated with `scripts/public_openapi.py` at version 3.6.3: regenerated at the cut from
  `darpan/docs/api-contract/openapi.json` (version 3.6.3).
- `api-reference/changelog.mdx` entry for added, changed or removed methods, or `none: <reason>`: darpan-developers
  c139a26 ("Darpan 3.6.3": the four GraphQL API key methods).

## Engineering and self-host docs

- Runtime baseline (JDK, Moqui, Spark, Drools, transaction manager, JVM flags) matches `build.gradle` in `backend/operations-and-validation.mdx` and `self-host/`: backend/operations-and-validation.mdx (Moqui 4.0.1).
- Backend pages changed for new services, entities, engine or tenancy behaviour (`backend/`), or `none: <reason>`: none: the new entity and services are admin- and agent-internal; the audit window rule is in the upgrade notes.
- Self-host and deploy pages changed for new config, env vars, ports, components or failure modes (`self-host/production.mdx`, `self-host/troubleshooting.mdx`), or `none: <reason>`: self-host/upgrade-notes.mdx (3.6.3 operators and steps); production.mdx none: MOQUI_FRAMEWORK_REF/RUNTIME_REF rows already describe the fetch by commit.
- Engineering process pages (`engineering/`), or `none: <reason>`: none: no process change.

## Release notes and roadmap

- `releases/updates.mdx` carries this release (hotfixes fold into the release line): the 3.6 entry is relabelled `v3.6.3` with the 3.6.3 items under Run results and Audits.
- `releases/roadmap.mdx` "Recently shipped" and "Up next" rotated: the 3.6 card is `v3.6.3`; "Up next" unchanged (nothing in it shipped).
