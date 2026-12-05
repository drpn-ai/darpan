# Docs Impact For Darpan 3.7.0

## Product docs (docs.drpn.ai)

| Item | Decision |
| --- | --- |
| Audit mornings read HotWax by what changed, from open-order snapshots (DAR-BE-455) | `releases/updates.mdx` only: no guide describes how a morning reads HotWax or the status timeline; troubleshooting/audits.mdx's "not re-read" row is still accurate |
| A conclusion field may filter a list (DAR-BE-454, 58589e41) | `guides/review-results.mdx` (Filter a list: `= != > <`, `a|b`, one number, grounded in ConclusionConditionSupport.pathSegments) |
| The agent on every run results page; the new-check draft shows its owner (DAR-UI-176, DRP-176) | `guides/review-results.mdx` (Ask the agent), `guides/audits.mdx` |
| An audit check's run sends no client notice (DRP-196) | `guides/run-completion-alerts.mdx` |
| A play speaks only of the checks it played (DRP-183) | `releases/updates.mdx` only: no guide lists what a play's update names |
| Read report counts a shared read once; "1 connection" / "once" (DRP-184) | none: Darpan's alerts room and read counts are internal-only |
| A same-day morning closes what a play left open (DRP-185); a re-check or play is never retried (DRP-169) | `troubleshooting/audits.mdx` (no automatic retry), `releases/updates.mdx` |
| A retry clears the old error (DRP-198); HotWax one-off 400 retried (DRP-199); parallel read keeps progress and cancel (DRP-181) | `releases/updates.mdx` only: fixes to behaviour the guides already describe as working |
| Verify-missing skips a composite-keyed side and its note says what the lookup found (DRP-149, DRP-200) | `troubleshooting/reconciliation-runs.mdx` (Verification pass skipped, strings from MissingDiffVerificationSupport) |
| A chat space switches off with no webhook (DRP-160) | `guides/run-completion-alerts.mdx` (Turning alerts off) |
| Shopify API 2026-07 / 2026-10, new connections on 2026-10, "Fulfillment not required" (DAR-BE-456) | `guides/setup-shopify.mdx` (API version) |
| Shopify API version board and daily retirement alert (DAR-ADMIN-020) | none: admin app and Darpan alerts room only, no tenant-facing surface |
| Database saved run asks for a period; database automation side editable (DRP-154, DRP-155) | `guides/run-reconciliation.mdx`, `quickstart.mdx`, `guides/setup-automation.mdx` |
| "Run not found in this tenant." (DRP-156) | `troubleshooting/reconciliation-runs.mdx` |
| PostHog product analytics in production builds with `VITE_POSTHOG_KEY` (DAR-UI-177, app 6480981 + 5f131c0) | none: no page, control or message in the app; whether docs.drpn.ai should disclose analytics and masked session replay is Aditi's call (flagged at the cut); the build switch is in the developers `self-host/upgrade-notes.mdx` |
| "Your session has ended. Sign in again to continue." (DRP-157) | `troubleshooting/login-and-session.mdx` |
| Rules board marks the pairing fields (DRP-159) | `guides/author-rules.mdx` |
| An audit finding's HotWax return lists its items (DAR-UI-174) | `releases/updates.mdx` only: the audits guide already describes a finding's lines |
| DRP-148 (test tenants), DRP-151 (CI NVD cache), DRP-152 (Keep side file), DRP-171 (record#CheckFindings speed), DRP-194 (404 for unknown form names), DRP-195 (migration dry run while disabled), DRP-197 (errors email pattern) | none: tests, CI, internals or operator-only; DRP-171/195/197 are in the developers upgrade notes |

## GraphQL reference (developers.drpn.ai)

| Item | Decision |
| --- | --- |
| All 3.7.0 items | none: the release commit's local SDL equals the v3.6.10 snapshot (verify_release_docs: 6 generated pages current, no changelog entry needed); moqui-gql stays v1.1.4; post-deploy SDL re-check owed |

## Service catalog and public OpenAPI

| Item | Decision |
| --- | --- |
| `admin.ShopifyApiVersionAdminServices.list#ShopifyApiVersions` and `save#ShopifyApiVersion` (DAR-ADMIN-020) | `api-reference/service-catalog.mdx`, `api-reference/changelog.mdx` |
| `send#AgentTurn` / `get#AgentConversation` run fields (DAR-UI-176); migration dry run while disabled (DRP-195) | `api-reference/service-catalog.mdx`, `api-reference/changelog.mdx` |
| Contract version line | `api-reference/openapi.json` regenerated (3.7.0; 354 methods, contract stays 7) |

## Engineering and self-host docs

| Item | Decision |
| --- | --- |
| Components, upgrade data, new tables, SHOPIFY_API_2026_10, rollback, app 4.6.0's `VITE_POSTHOG_KEY` switch | `self-host/upgrade-notes.mdx` (v3.7.0) |
| Open-order snapshot design (DAR-BE-455) | `backend/reconciliation-engine.mdx` |
| SHOPIFY_API_2026_10 (seq 290) and the disabled-migration dry run (DRP-195) | `backend/migrations.mdx` |
| `send_ShopifyApiVersionAlerts_daily` job (DAR-ADMIN-020) | `backend/operations-and-validation.mdx` |
| Runtime baseline | none: JDK 21, Moqui 4, Spark 4.2.1, Drools 10.2.0 unchanged; the framework commit (DRP-194) changes one transition's answer |

## Release notes and roadmap

| Item | Decision |
| --- | --- |
| Every user-visible item | `releases/updates.mdx` (v3.7.0 entry), `releases/roadmap.mdx` (Recently shipped: v3.7.0, v3.6.10) |
