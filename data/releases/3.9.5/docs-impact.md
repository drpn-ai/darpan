# Docs Impact For Darpan 3.9.5

## Product docs (docs.drpn.ai)

| Item | Decision |
| --- | --- |
| An audit re-checks its ended periods' open findings (DAR-BE-476) | `guides/audit-report.mdx` (How findings close: the setting, the CLI call, what it does) |
| A fix line names a list's items (DAR-BE-474) | none: the fix wording is described generally; only a malformed value is gone |

## GraphQL reference (developers.drpn.ai)

| Item | Decision |
| --- | --- |
| Schema | none: no GraphQL change in the range |
| Changelog | none: no schema change |

## Service catalog and public OpenAPI

| Item | Decision |
| --- | --- |
| `save#AuditSettings` / `get#AuditSettings` carry `recheckEndedPeriods` | `api-reference/service-catalog.mdx`, `api-reference/changelog.mdx` (3.9.5, plus the missing 3.9.4 line), `api-reference/openapi.json` regenerated at 3.9.5 |

## Engineering and self-host docs

| Item | Decision |
| --- | --- |
| Components, the two Audit columns, rollback | `self-host/upgrade-notes.mdx` (v3.9.5) |
| Runtime baseline | none: JDK, Moqui, Spark, Drools and JVM flags unchanged |
| Server settings, env vars, ports | none |

## Release notes and roadmap

| Item | Decision |
| --- | --- |
| Every user-visible item | `releases/updates.mdx` (folded into the 3.9 entry as v3.9.5); `releases/roadmap.mdx` card relabelled v3.9.5 |
