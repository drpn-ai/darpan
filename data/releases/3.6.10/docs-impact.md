# Docs Impact For Darpan 3.6.10

## Product docs (docs.drpn.ai)

| Item | Decision |
| --- | --- |
| An automation with an extract option reads in sync after a sync; the agent's apply works on its run (3607bcb8) | none: a fix to behaviour the automations guide already describes; no new step or message |
| An order line's item type on an audit finding (DAR-BE-454) | none: the audits guide already describes a finding's order lines; the release note names the new word |
| Re-check all re-checks Shopify store exchanges (DRP-191); a summed run with an empty side (DRP-192); both sides kept nothing is a quiet day (DRP-179) | none: fixes to behaviour the guides already describe as working; no new step, label or error message |

## GraphQL reference (developers.drpn.ai)

| Item | Decision |
| --- | --- |
| All 3.6.10 items | none: no moqui-gql or schema change (moqui-gql stays v1.1.4); post-deploy SDL re-check owed |

## Service catalog and public OpenAPI

| Item | Decision |
| --- | --- |
| Contract version line | `api-reference/openapi.json` regenerated (version only; 352 methods, contract stays 7) |

## Engineering and self-host docs

| Item | Decision |
| --- | --- |
| 3.6.9 and 3.6.10 as one step; STRAY_PERIOD_FINDINGS migration (DAR-BE-443); error email duplicate line (DRP-193); HotWax definitions ask productTypeId; framework 22d07c4c | `self-host/upgrade-notes.mdx` (v3.6.10 lines and steps) |
| Runtime baseline | none: the framework commit raises a build-time Groovy compiler heap only; JDK, Moqui, Spark, Drools unchanged |

## Release notes and roadmap

| Item | Decision |
| --- | --- |
| Every user-visible item | `releases/updates.mdx` (3.6 entry relabelled v3.6.10, Audits and Run results lines), `releases/roadmap.mdx` (card relabelled) |
