# Docs Impact For Darpan 3.7.2

## Product docs (docs.drpn.ai)

| Item | Decision |
| --- | --- |
| A held audit's blank date opens the morning the held checks reported (DAR-BE-460) | `troubleshooting/audits.mdx` (The audit did not run this morning: a peak period is holding it; "moved for" from ReconciliationAutomationDashboardPage) |
| Audit page behaviour (DAR-BE-460) | none: the audit report guide does not describe which morning a blank date opens |

## GraphQL reference (developers.drpn.ai)

| Item | Decision |
| --- | --- |
| All 3.7.2 items | none: moqui-gql not re-cut and no entity or service changed, so the SDL equals the v3.7.0 snapshot (verify_release_docs) |

## Service catalog and public OpenAPI

| Item | Decision |
| --- | --- |
| `get#AuditReport` and the auditReport source with no date (DAR-BE-460) | `api-reference/changelog.mdx` (Darpan 3.7.2: no method, parameter or field changed); catalog: none |
| Contract version line | `api-reference/openapi.json` regenerated (3.7.2; version only, contract stays 7) |

## Engineering and self-host docs

| Item | Decision |
| --- | --- |
| darpan only, no upgrade data, rollback to 3.7.1 | `self-host/upgrade-notes.mdx` (v3.7.2, folded into the 3.7 section) |
| Runtime baseline | none: JDK 21, Moqui 4, Spark 4.2.1, Drools 10.2.0 unchanged |
| Engine, migrations, jobs | none: no migration, job or engine change |

## Release notes and roadmap

| Item | Decision |
| --- | --- |
| Every user-visible item | `releases/updates.mdx` (v3.7.2 folded into the 3.7 entry, one Audits bullet), `releases/roadmap.mdx` (Recently shipped card relabelled v3.7.2) |
