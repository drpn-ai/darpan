# Docs Impact For Darpan 3.9.2

## Product docs (docs.drpn.ai)

| Item | Decision |
| --- | --- |
| Insights read a finding's codes, every record whole and its finding document (DAR-BE-465, darpan 7ed4ea79) | `reference/insights.mdx` (auditFindings fields; darpan-docs c03f6c5) |
| Switching tenant from a link stays switched (DRP-234, app 400b89b) | none: no page says it switches back; the fix makes it behave as the guides imply |

## GraphQL reference (developers.drpn.ai)

| Item | Decision |
| --- | --- |
| Schema | none: no GraphQL change in the range |
| Changelog | `graphql/changelog.mdx` (Darpan 3.9.2, no schema change) |

## Service catalog and public OpenAPI

| Item | Decision |
| --- | --- |
| auditFindings read fields (catalog output values, no method or parameter change) | `api-reference/changelog.mdx` (Darpan 3.9.2); `api-reference/openapi.json` regenerated at 3.9.2 (version line only) |

## Engineering and self-host docs

| Item | Decision |
| --- | --- |
| Components, deploy order, rollback | `self-host/upgrade-notes.mdx` (v3.9.2) |
| auditFindings rows, records and the finding document | `backend/tenant-queries.mdx` (darpan-developers ab2a3e4) |
| Runtime baseline | none: only the darpan and darpan-agent pins move; JDK, Moqui, Spark, Drools and JVM flags unchanged |
| Server settings, env vars, ports | none |
| Engineering process pages | none |

## Release notes and roadmap

| Item | Decision |
| --- | --- |
| Every user-visible item | `releases/updates.mdx` (folded into the 3.9 entry as v3.9.2) and `releases/roadmap.mdx` (Recently shipped) |
