# Docs Impact For Darpan 3.9.3

## Product docs (docs.drpn.ai)

| Item | Decision |
| --- | --- |
| An insight's script has no length cap; every save is a version (DAR-BE-466) | `reference/insights.mdx` |
| A play shows every row; each file downloads as the CSV a send attaches (DAR-UI-188) | `guides/insights.mdx` (Result) |
| A findings write that loses a deadlock is retried (DRP-235) | none: internal resilience, nothing a user does differently |

## GraphQL reference (developers.drpn.ai)

| Item | Decision |
| --- | --- |
| Schema | none: no GraphQL change in the range |
| Changelog | `graphql/changelog.mdx` (Darpan 3.9.3, no schema change) |

## Service catalog and public OpenAPI

| Item | Decision |
| --- | --- |
| run#TenantQuery result: `rows` (every row) replaces `previewRows` | `api-reference/changelog.mdx` (Darpan 3.9.3); `api-reference/openapi.json` regenerated at 3.9.3 |

## Engineering and self-host docs

| Item | Decision |
| --- | --- |
| Components, deploy order, the SCRIPT_BODY_NULLABLE migration, rollback | `self-host/upgrade-notes.mdx` (v3.9.3) |
| Where a script's text lives (ScriptBodyStore, dbresource versions), a play's rows | `backend/tenant-queries.mdx` |
| Runtime baseline | none: JDK, Moqui, Spark, Drools and JVM flags unchanged; moqui-jexl pin moves to v0.2.3 |
| Server settings, env vars, ports | `backend/tenant-queries.mdx` names `moqui.jexl.script.location` (optional) |
| Engineering process pages | none |

## Release notes and roadmap

| Item | Decision |
| --- | --- |
| Every user-visible item | `releases/updates.mdx` (folded into the 3.9 entry as v3.9.3) and `releases/roadmap.mdx` (Recently shipped) |
