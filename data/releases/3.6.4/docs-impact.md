# Docs Impact For Darpan 3.6.4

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
| DAR-DOCS-010 | DAR-DOCS-010: mascot seed — 'Expires in' says rotating keeps the same end date (it did ... | none: mascot hint text only | none: guides/manage-tenant-settings.mdx already says a rotated key keeps the old expiry | none: no new message | none: no connector change |
| DAR-BE-441 | DAR-BE-441: the Shopify returns connector's completedReturns label names exchangedEach ... | none: an extract option the Darpan team sets on a Shopify returns side, no app control | none: connector options are not listed in the reference | none: no new message | none: no connection setup change |
| DAR-BE-442 | DAR-BE-442: a past period's audit page opens on its latest report; findings by order as... | guides/audit-report.mdx | none: the audit report guide holds the rule | none: removes a mismatch, adds no message | none: no connector change |
| DAR-BE-443 | DAR-BE-443: a read's step keeps its request timing (requests, pages, NetSuite ms, slowe... | guides/audit-report.mdx (a past month's re-check reads that month) | none: read speed and shared reads are internal | none: no new message | none: the NetSuite connection's setup is unchanged |
| DAR-BE-445 | DAR-BE-445: OMS_RETURNS_GQL offers returnGrandTotal and returnGiftCardRefund | none: the fields show on the rules board only on a side the Darpan team set up | none: connector fields are not listed in the reference | none: no new message | none: no connection setup change |
| DAR-ADMIN-019 | DAR-ADMIN-019: a config transfer's plan blocks a value too long for its column (VALUE_T... | none: config transfer is an admin-app operation | none: not a user surface | none: no user message (the plan's block is in the developers service catalog) | none: no connector change |
| DAR-BE-446 | DAR-BE-446: a return finding's Sales channel and Channel come from what the returns rea... | guides/audit-report.mdx | none: the finding fields were already listed | none: no new message | none: no connector change |
| DAR-BE-444 | DAR-BE-444 (g): automation sync status compares the run side's extract options | guides/audits.mdx (expected causes can hand rows to another check), guides/audit-report.mdx (Re-check all reads every open finding) | none: no reference fact changes | none: the cannot-close alarm goes to the Darpan team's alerts room | none: no connector change |
| DAR-BE-447 | DAR-BE-447 (2): return presence looks up every candidate order; the 1,000-order cap is ... | guides/returns-and-exchanges.mdx | reference/reconciliation-runs.mdx (blank keys ignored) | troubleshooting/audits.mdx (Partial names an unchecked lookup), troubleshooting/reconciliation-runs.mdx (a rule that cannot run fails the run; blank keys) | none: no connector change |
| DRP-187 | DRP-187: queries run from the app and CLI again: the script starts outside the request's transaction | none: Run and the CLI work as reference/queries.mdx already says | none: behaviour restored, no fact changes | none: the error is gone; no page named it | none: no connector change |
| DAR-BE-449 | DAR-BE-449: queries read a finding's records and can run after their audit | none: schedules after an audit are set through the API until the app's Queries page offers it (DRP-186) | reference/queries.mdx (darpan-docs bba8c58) | none: no new message in the app | none: no connector change |

## GraphQL reference (developers.drpn.ai)

- SDL compared against (local stack at the release commit, then prod after deploy): prod (3.6.3) with `generate_graphql_reference.py --check --sdl-url https://api.drpn.ai/rest/s1/graphql/sdl` ("deployed SDL matches the snapshot"); moqui-gql is unchanged since `v1.1.4` and darpan adds no schema, so 3.6.4 serves the same SDL. Re-checked against prod after the deploy.
- GraphQL snapshot refreshed and pages regenerated, or `none: schema unchanged`: none: schema unchanged.
- GraphQL changelog entry `## Darpan 3.6.4`, or `none: schema unchanged`: none: schema unchanged.
- Hand-written GraphQL pages touched (overview, tasks, search syntax, examples), or `none: <reason>`: none: schema unchanged.

## Service catalog and public OpenAPI

- `api-reference/service-catalog.mdx`: every contract method documented, none phantom: api-reference/service-catalog.mdx (the 3.6.4 fields: `date` on `get#AuditFindingsByOrder`, `notChecked`, a node's `owner`, `afterAuditId`, `causesOthersExpect`, re-check batching, the transfer plan's `VALUE_TOO_LONG`); 349 methods, none added.
- `api-reference/openapi.json` regenerated with `scripts/public_openapi.py` at version 3.6.4: regenerated at the cut from `darpan/docs/api-contract/openapi.json` (version 3.6.4, contract 7).
- `api-reference/changelog.mdx` entry for added, changed or removed methods, or `none: <reason>`: api-reference/changelog.mdx ("Darpan 3.6.4": fields added only, contract stays 7).

## Engineering and self-host docs

- Runtime baseline (JDK, Moqui, Spark, Drools, transaction manager, JVM flags) matches `build.gradle` in the operations and self-host pages: none: unchanged from 3.6.3 (framework and runtime pins unchanged; the operations page already says Moqui 4.0.1).
- Backend pages changed for new services, entities, engine or tenancy behaviour (`backend/`), or `none: <reason>`: backend/reconciliation-engine.mdx (hand-offs and `AuditHandOff`, findings that cannot close, re-check batching and period, past-period morning); backend/tenant-queries.mdx (after-audit schedules, darpan-developers 639bd85).
- Self-host and deploy pages changed for new config, env vars, ports, components or failure modes (production, self-host troubleshooting), or `none: <reason>`: self-host/upgrade-notes.mdx (3.6.4 operators and steps); production.mdx and troubleshooting.mdx none: no new config, env var, port or failure mode.
- Engineering process pages (`engineering/`), or `none: <reason>`: none: no process change.

## Release notes and roadmap

- `releases/updates.mdx` carries this release (hotfixes fold into the release line): the 3.6 entry is relabelled `v3.6.4` (December 2, 2026) with the 3.6.4 items under Run results, Audits and Settings.
- `releases/roadmap.mdx` "Recently shipped" and "Up next" rotated: the 3.6 card is `v3.6.4`; "Up next" unchanged (nothing in it shipped).
