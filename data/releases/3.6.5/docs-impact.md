# Docs Impact For Darpan 3.6.5

Every shipped item needs a decision in each column: the page path you changed
(its path in the docs repo), or `none: <reason>`. `verify_release_docs.py`
fails when a page named here was not changed in its docs repo since the previous
release tag. Release notes alone do not count as documenting a change.

## Product docs (docs.drpn.ai)

Repo `darpan-docs`. How-to = `getting-started/`, `guides/`; reference = `reference/`;
troubleshooting = `troubleshooting/`; setup = the connection and integration guides. Grep every UI label you write against
`darpan-ui/src` (see `darpan-docs/AGENTS.md`).

| Item | Change | How-to | Reference | Troubleshooting | Setup / service details |
| --- | --- | --- | --- | --- | --- |
| DAR-BE-450 | DAR-BE-450: a run's records can be acknowledged, per saved run (open / acknowledged / a... | guides/review-results.mdx (Acknowledge a record; open, acknowledged, all) | reference/glossary.mdx (Acknowledged covers a run's record), reference/auth-and-access.mdx (every role can acknowledge a run's record) | troubleshooting/reconciliation-runs.mdx (A record's acknowledgement is refused) | none: no connector or connection change |
| DAR-UI-172 | DAR-UI-172: mascot seed for the record card's reworded Decide answers (darpan-ui) | guides/review-results.mdx (the run page as one check of its audit: Run health and its steps, Result, Rule, Records, the record card; no conclusion question for now), guides/run-reconciliation.mdx (stages under Run health; bell and cross icons) | none: the run page's parts are a how-to; no reference fact changes | troubleshooting/reconciliation-runs.mdx (Failed run: Run health names the step) | none: no connector change |
| DAR-BE-451 | DAR-BE-451: an automation's runs emailed to its chosen recipients | guides/setup-automation.mdx (Email each run; Set by audit for an audit's automation), guides/run-completion-alerts.mdx (Email a run) | reference/auth-and-access.mdx (only a tenant admin changes an automation's run email) | troubleshooting/automations-and-alerts.mdx (Run email never arrived: the three refusals, disabled accounts, failed and hand-played runs) | none: no connector change; the email uses the instance's existing SYSTEM mail server |
| DAR-BE-452 | DAR-BE-452: a query schedule can run after an automation (afterAutomationId); a save wi... | guides/queries.mdx (When: Daily at, After an audit, After a run automation) | reference/queries.mdx (the three triggers; a save that leaves When unchanged keeps it) | troubleshooting/queries.mdx (Pick the audit/automation, choose one, not found, after-automation did not run, lost audit) | none: no connector change |
| DAR-UI-171 | DAR-UI-171: the audit page's finding groups follow the page's date | guides/audit-report.mdx (the board follows the report's date) | none: the audit report guide holds the rule | none: removes a mismatch, adds no message | none: no connector change |
| DAR-UI-173 | DAR-UI-173: an action the user's role can't take is shown disabled, never removed | guides/manage-users-and-access.mdx (actions shown disabled; the mascot names the access) | reference/auth-and-access.mdx (Needs run access, Needs edit access, Tenant admins only) | none: a disabled action is not an error; the mascot answers on it | none: no connector change |
| UI 4d001f3 | DRP-188: the send preview shows each file's header and first 5 rows; preview and run ic... | guides/queries.mdx (Preview send shows each file's first 5 rows) | reference/queries.mdx (Preview send row) | none: no new message | none: no connector change |

## GraphQL reference (developers.drpn.ai)

- SDL compared against (local stack at the release commit, then prod after deploy): not compared live (no stack started for the docs pass). moqui-gql is unchanged since `v1.1.4` (no commits since the tag), and its schema (`DarpanSchema.gql.xml`) exposes one entity, `ReconciliationRunResult`, field by field; the audit types read services. The new `RunRecordAcknowledgement` table and the columns `ReconciliationAutomation.runEmailAddresses` and `UserScriptDeployment.afterAutomationId` are on no gql type, so 3.6.5 serves the 3.6.4 SDL. Re-check against prod after the deploy with `generate_graphql_reference.py --check --sdl-url https://api.drpn.ai/rest/s1/graphql/sdl`.
- GraphQL snapshot refreshed and pages regenerated, or `none: schema unchanged`: none: schema unchanged.
- GraphQL changelog entry `## Darpan 3.6.5`, or `none: schema unchanged`: none: schema unchanged.
- Hand-written GraphQL pages touched (overview, tasks, search syntax, examples), or `none: <reason>`: none: schema unchanged.

## Service catalog and public OpenAPI

- `api-reference/service-catalog.mdx`: every contract method documented, none phantom: api-reference/service-catalog.mdx (`acknowledge#RunRecord`, `delete#RunRecordAcknowledgement`, `set#AutomationRunEmail`; `runEmail` on `get#Automation`; `state`, `stateCounts`, `remindDays` and the row acknowledgement on `get#GeneratedOutputDifferences`; `afterAutomationId` and the kept trigger on `save#TenantQuerySchedule` and `list#TenantQuerySchedules`); `check_service_catalog.py`: 352 documented, all in the contract.
- `api-reference/openapi.json` regenerated with `scripts/public_openapi.py` at version 3.6.5: regenerated from `darpan/docs/api-contract/openapi.json` (version 3.6.5, contract 7, 251 public methods).
- `api-reference/changelog.mdx` entry for added, changed or removed methods, or `none: <reason>`: api-reference/changelog.mdx ("Darpan 3.6.5": three methods added, fields added, contract stays 7).

## Engineering and self-host docs

- Runtime baseline (JDK, Moqui, Spark, Drools, transaction manager, JVM flags) matches `build.gradle` in the operations and self-host pages: none: unchanged from 3.6.4 (framework `master` and moqui-runtime unchanged; no dependency moved).
- Backend pages changed for new services, entities, engine or tenancy behaviour (`backend/`), or `none: <reason>`: backend/reconciliation-engine.mdx (Run email; run record acknowledgements, `RunRecordAcknowledgement`, `DARPAN_SCOPE_RUN_RECORD_ACK`); backend/tenant-queries.mdx (After-run schedules: `afterAutomationId`, `QueryAfterRun`, the kept trigger, transfer drops it).
- Self-host and deploy pages changed for new config, env vars, ports, components or failure modes (production, self-host troubleshooting), or `none: <reason>`: self-host/upgrade-notes.mdx (v3.6.5 operators, To 3.6.5, rollback); production.mdx and troubleshooting.mdx none: no new config, env var, port or failure mode (the run email uses the existing SYSTEM mail server and `DARPAN_MAIL_FROM`).
- Engineering process pages (`engineering/`), or `none: <reason>`: none: no process change.

## Release notes and roadmap

- `releases/updates.mdx` carries this release (hotfixes fold into the release line): releases/updates.mdx (the 3.6 entry relabelled `v3.6.5`, December 3, 2026, app `v4.5.6`; 3.6.5 items under Run results, Audits, Notifications, Sign-in and access and Settings).
- `releases/roadmap.mdx` "Recently shipped" and "Up next" rotated: releases/roadmap.mdx (the 3.6 card is `v3.6.5`; "Up next" unchanged, nothing in it shipped).
