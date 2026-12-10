# Docs Impact For Darpan 3.9.1

## Product docs (docs.drpn.ai)

| Item | Decision |
| --- | --- |
| An insight schedule held to some weekdays (DAR-BE-463, darpan f76d4e67/3bec83d3, app 889b235/93c03f9) | `guides/insights.mdx` (When, Day, the Schedule fact), `reference/insights.mdx` (When: days in the cron and afterRunDay), `troubleshooting/insights.mdx` (At a time), `reference/glossary.mdx` (Insight schedule) |
| A run's record list keeps its page and scroll (DRP-232, app 5558982) | none: no page says the list jumps; the fix makes it behave as the guides already imply |
| Sign-in waits for Darpan to answer (DRP-233, app 327442f) | `troubleshooting/login-and-session.mdx` (the stepped-out message row) |

## GraphQL reference (developers.drpn.ai)

| Item | Decision |
| --- | --- |
| Schema | none: schema unchanged (printSdl from the release tree is identical to the snapshot) |
| Changelog | `graphql/changelog.mdx` (Darpan 3.9.1, no schema change) |

## Service catalog and public OpenAPI

| Item | Decision |
| --- | --- |
| `save#TenantQuerySchedule` takes `afterRunDay` (additive, contract 8) | `api-reference/service-catalog.mdx`, `api-reference/changelog.mdx` (Darpan 3.9.1), `api-reference/openapi.json` regenerated at 3.9.1 (254 public methods) |

## Engineering and self-host docs

| Item | Decision |
| --- | --- |
| Components, deploy order, rollback | `self-host/upgrade-notes.mdx` (v3.9.1) |
| afterRunDay storage and the run-day read | `backend/tenant-queries.mdx` |
| Runtime baseline | none: only the darpan pin moves; JDK, Moqui, Spark, Drools and JVM flags unchanged |
| Server settings, env vars, ports | none: none added or changed |
| Engineering process pages | none: no process change |

## Release notes and roadmap

| Item | Decision |
| --- | --- |
| Every user-visible item | `releases/updates.mdx` (v3.9.0 entry folded into v3.9.1) and `releases/roadmap.mdx` (Recently shipped) |
