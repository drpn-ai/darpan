# Docs Impact For Darpan 3.9.4

## Product docs (docs.drpn.ai)

| Item | Decision |
| --- | --- |
| Re-check all runs at most 100 orders a run (DRP-236) | none: same button and outcome; only how many runs it starts |
| A feedback note is read by the feedback agent (DAR-BE-467) | none: staff-facing only; the sender sees the same thank-you, and no card reaches anyone until the feedback space is set |

## GraphQL reference (developers.drpn.ai)

| Item | Decision |
| --- | --- |
| Schema | none: no GraphQL change in the range |
| Changelog | none: no schema change |

## Service catalog and public OpenAPI

| Item | Decision |
| --- | --- |
| Facade contract 8 unchanged (version string only) | `api-reference/openapi.json` regenerated at 3.9.4 |

## Engineering and self-host docs

| Item | Decision |
| --- | --- |
| Components, deploy order, the new hourly job, rollback | `self-host/upgrade-notes.mdx` (v3.9.4) |
| Runtime baseline | none: JDK, Moqui, Spark, Drools and JVM flags unchanged; darpan-agent pin moves to v0.8.2 |
| Server settings, env vars, ports | none |

## Release notes and roadmap

| Item | Decision |
| --- | --- |
| Every user-visible item | `releases/updates.mdx` (folded into the 3.9 entry as v3.9.4) |
