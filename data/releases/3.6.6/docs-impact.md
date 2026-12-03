# Docs Impact For Darpan 3.6.6

| Item | Surface | Decision |
| --- | --- | --- |
| DAR-BE-453 HotWax order reads carry customer, sales channel, ship groups | How-to | darpan-docs `guides/setup-hotwax.mdx` (Orders row) |
| DAR-BE-453 Shopify orders carry ship method and creating app | Setup | darpan-docs `guides/setup-shopify.mdx` (protected-data paragraph: still Level 1) |
| DAR-BE-453 NetSuite `ADDRESSEE(...)` column | How-to / setup | darpan-docs `guides/connect-netsuite.mdx` (Write a SuiteQL query) |
| DAR-BE-453 audit and run cards name the facts | Reference | none: the audit report guide already lists Customer, Sales channel, Ship method per record kind |
| DAR-BE-453 read cost, kept copies, drafts | Engineering / self-host | darpan-developers `self-host/upgrade-notes.mdx` v3.6.6 |
| DAR-UI-174 a NetSuite return's date | How-to | none: a card value, no label or step changed |
| Troubleshooting | darpan-docs / developers | none: no new error message; the `ADDRESSEE` save refusal names its own fix |
| GraphQL | darpan-developers | none: moqui-gql not re-cut, SDL unchanged (verify_release_docs) |
| Service catalog / OpenAPI | darpan-developers | `api-reference/openapi.json` regenerated (version only); catalog and API changelog: none, no method or field changed |
| Release notes and roadmap | darpan-docs | `releases/updates.mdx` (3.6 entry relabelled v3.6.6, Audits + Connections bullets), `releases/roadmap.mdx` (card relabelled) |
| Runtime baseline | darpan-developers | none: JDK 21, Moqui 4, Spark 4.2.1, Drools 10.2.0, Bitronix unchanged |
