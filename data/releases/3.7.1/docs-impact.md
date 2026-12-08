# Docs Impact For Darpan 3.7.1

## Product docs (docs.drpn.ai)

| Item | Decision |
| --- | --- |
| Query schedule recipients as member pills; non-addresses refused (DAR-UI-181) | `guides/queries.mdx` (Schedule it: Email to and Cc rows), `reference/queries.mdx` (Recipients limit) |
| A schedule posts its result to a webhook (DAR-BE-458) | `guides/queries.mdx` (the webhook paragraph), `reference/queries.mdx` (Deliveries: Webhook row), `troubleshooting/queries.mdx` (refused post, connection and definition save errors, strings from QueryDelivery and TenantQuerySupport) |
| The auditReport query source (DAR-BE-458) | `reference/queries.mdx` (What a query may read: auditReport row, parts and fields from AuditReportQuerySource) |
| New-device and CLI sign-in emails (DAR-BE-459) | `troubleshooting/login-and-session.mdx` (An email says your account signed in; subjects from TwoFactorSeedData, 365 days from KnownDeviceSupport), `getting-started/set-up-darpan-cli.mdx` (See and end your sign-ins) |
| Line-id connector fields OMS_GQL completedLineIds, SHOPIFY closedLineIds (DAR-BE-457) | none: no rule uses them yet; each tenant's switch is its own config change |
| 'Cannot close' counts a finding only after two complete mornings missed it (DAR-BE-444 a) | none: Darpan's alerts room is internal-only; operators read it in the upgrade notes |
| The audit page lists only record types with statements (DAR-UI-180) | `releases/updates.mdx` only: no guide lists the record types |
| Winter village (DAR-UI-179); fact strip cells wrap (DRP-208) | `releases/updates.mdx` only: decoration and a layout fix |
| Four red tests green (DRP-202 to DRP-205) | none: test-only |

## GraphQL reference (developers.drpn.ai)

| Item | Decision |
| --- | --- |
| All 3.7.1 items | none: UAT's SDL (uat-aws runs the release commits, uat-main-202612081004-d018c04) equals the v3.7.0 snapshot (verify_release_docs: 6 generated pages current, no changelog entry needed); moqui-gql stays v1.1.4; post-deploy SDL re-check against prod owed |

## Service catalog and public OpenAPI

| Item | Decision |
| --- | --- |
| `list#TenantMembers` (DAR-UI-181) | `api-reference/service-catalog.mdx`, `api-reference/changelog.mdx` |
| Schedule `webhook`, email validation, `HTTP_POST` definitions (DAR-BE-458, DAR-UI-181) | `api-reference/service-catalog.mdx`, `api-reference/changelog.mdx` |
| Contract version line | `api-reference/openapi.json` regenerated (3.7.1; 355 methods, 252 public, contract stays 7) |

## Engineering and self-host docs

| Item | Decision |
| --- | --- |
| Components, 27 upgrade records, KnownDevice, webhook and auditReport, 'cannot close', app 4.6.2 order | `self-host/upgrade-notes.mdx` (v3.7.1, folded into the 3.7 section) |
| Runtime baseline | none: JDK 21, Moqui 4, Spark 4.2.1, Drools 10.2.0 unchanged; framework e3f4ea3f as for 3.7.0 |
| Engine, migrations, jobs | none: no migration, job or engine change |

## Release notes and roadmap

| Item | Decision |
| --- | --- |
| Every user-visible item | `releases/updates.mdx` (v3.7.1 folded into the 3.7 entry), `releases/roadmap.mdx` (Recently shipped: v3.7.1, v3.6.10) |
