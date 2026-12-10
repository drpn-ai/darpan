# Docs Impact For Darpan 3.9.0

## Product docs (docs.drpn.ai)

| Item | Decision |
| --- | --- |
| Queries are Insights, Automations are Routines (DAR-UI-184, app a30f110..6696006; backend emails, cards, mascot) | `guides/insights.mdx`, `guides/set-up-a-routine.mdx` and the pages renamed in place with redirects in `docs.json` (shipped live with darpan-docs 2979d95, ee8b27b) |
| Audit findings named by the Shopify order name (DAR-UI-186, app 200ba20, 98c04c8) | `guides/audit-report.mdx` (Findings column row, finding header) |
| Sign-in facts table in the welcome email; new-device, CLI and reset emails laid out the same way (DAR-BE-461) | `guides/manage-users-and-access.mdx` (welcome email); the notices and the reset email: none, layout only, what they say is unchanged |
| CLI approve step: stays signed in, no Deny, Use authenticator (DAR-UI-185) | `getting-started/set-up-darpan-cli.mdx`, `guides/two-factor.mdx`, `troubleshooting/login-and-session.mdx` (darpan-docs 5c084be) |
| A brain cause's outcome decides as a tree rule's does (DAR-BE-462) | none: the guides already say a conclusion's Shows as decides its findings; built-in causes now behave as documented |
| Shopify product variants read; data-defined reads sign with fresh connection fields (DAR-BE-035) | `guides/setup-shopify.mdx` (Endpoints: Product variants) |
| NetSuite template fields and lifecycle columns as connector data (DAR-BE-311) | none: internal, nothing a user sees changes |
| Run chat message lines as copy data (DAR-BE-312) | none: internal, editable by Darpan admins only |
| Core boots without the system components (DAR-BE-177 slice A) | none: internal, no user-visible change |
| Admin SQL window refuses device and triage hashes (DRP-222) | none: Darpan staff tool only |
| DRP-230, DRP-231, DAR-REL-007, DAR-OPS-029, DAR-UI-182 CI fix, darpan-hotwax test fake | none: tests, CI and an internal scheduler fix; no behaviour change |

## GraphQL reference (developers.drpn.ai)

| Item | Decision |
| --- | --- |
| Schema | none: schema unchanged (printSdl from the release tree is identical to the snapshot); prod re-check after deploy |
| DAR-BE-462 effect on `auditReport` findings | `graphql/changelog.mdx` (Darpan 3.9.0, no schema change) |

## Service catalog and public OpenAPI

| Item | Decision |
| --- | --- |
| `deny#CliLogin` removed, contract 8 (DAR-UI-185) | `api-reference/service-catalog.mdx` (CLI sign-in rows), `api-reference/changelog.mdx` (contract 8, Darpan 3.9.0) |
| Contract version line | `api-reference/openapi.json` regenerated at 3.9.0 (contract 8, 254 public methods); check_service_catalog: 358 documented, 358 in the contract |

## Engineering and self-host docs

| Item | Decision |
| --- | --- |
| Components, upgrade data, connector columns, contract 8, deploy order, migrations after the roll, rollback | `self-host/upgrade-notes.mdx` (v3.9.0) |
| RETIRED_WELCOME_BLOCKS (seq 310), RETIRED_SEED_ROWS re-run | `backend/migrations.mdx` |
| System components seed their own tenant filter rows (DAR-BE-177 slice A) | `backend/data-access-and-tenancy.mdx` |
| Runtime baseline | none: JDK 21, Moqui 4, Spark 4.2.1, Drools 10.2.0, Bitronix unchanged |
| Server settings, env vars, ports | none: none added or changed |
| Engineering process pages | none: no process change |

## Release notes and roadmap

| Item | Decision |
| --- | --- |
| Every user-visible item | `releases/updates.mdx` (v3.9.0 entry) and `releases/roadmap.mdx` (Recently shipped) |
