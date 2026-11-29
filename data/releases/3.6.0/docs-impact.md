# Docs Impact For Darpan 3.6.0

Each shipped area names the page changed in each surface, or none with a reason. The sweep has ~250 OCs; they are grouped by
area here, with the OC lists in `release-notes.md`.

## Product docs (docs.drpn.ai)

| Area | Change | How-to | Reference | Troubleshooting | Setup / service details |
| --- | --- | --- | --- | --- | --- |
| Run results (Duplicated group, partner rows, honest counts) | new group, rows and warnings | `guides/review-results` (Duplicated bucket, result badges) | `reference/reconciliation-runs` (repeated keys with partner rows, blank keys) | `troubleshooting/reconciliation-runs` (badges, repeated and blank keys) | none |
| Failed/cancelled/no-data runs shown everywhere | banners and badges | none: no step changes (the badge is described in the run history section above) | none | `troubleshooting/reconciliation-runs` (run says failed) | none |
| Windows and zones | saved in the schedule zone | automation guide: window note | none | none | none |
| Audits (not checked this morning, per-statement close, Not covered by any rule) | report and email wording | audit report guide | none | audit troubleshooting: "Not checked this morning." | none |
| Sign-in and sessions (sign out everywhere, lockout keeps sessions, passkey without username) | behaviour | sign-in / two-factor guide | none | sign-in troubleshooting | none |
| NetSuite RESTlet connection type removed | page gone | `guides/connect-netsuite.mdx`: rewritten to today's NetSuite pages (no endpoint sections; profile facts, delete refusal, sharing from the edit form), written from the 4.5.0 Vue templates, not seen in a browser | none | none | same page |
| Legacy mapping saved runs retired | gone from Cmd+K | none if no page names them (check at cut) | none | none | none |
| Shopify erasure, install endpoints on | behaviour | none | none | none | Shopify connection setup: endpoints start on |
| Database connections (DB2, TLS error, backslash refusal) | messages | none | database connection reference | database troubleshooting | none |
| Rules "needs a path" | marker | rules-board guide | none | none | none |
| Requests and Roadmap page gone | page gone | `getting-started/ask-darpan-navigation.mdx`: "Roadmap and requests" row dropped | none | none | none |
| AI provider settings gone | page gone | `ask-darpan-navigation.mdx`: "AI provider settings" row dropped (the palette entry has no ai/llm aliases in 4.5.0); `getting-started/tenant-admin-quickstart.mdx`: "Change AI provider settings." removed; `index.mdx` card retitled "AI features". The configure-AI guide and the connections troubleshooting page already said it is gone before 3.5.9 (unchanged) | none | none | none |

Done in the darpan-docs release commit: the NetSuite guide, the two navigation rows, the quickstart line, the index card and the three run-result pages.
Owed after the cut, in darpan-docs only (no tag depends on them): the automation guide's window note, the audit report guide and
audit troubleshooting ("Not checked this morning."), the sign-in and two-factor guide and sign-in troubleshooting, the database
connection reference and troubleshooting, the Shopify setup note (endpoints start on) and the rules-board guide ("needs a path").

## GraphQL reference (developers.drpn.ai)

- SDL compared against: the release commit's local SDL (`verify_release_docs.py`), then prod after deploy.
- Snapshot refreshed: at cut if the SDL differs (moqui-gql OC211/OC243 change cost limits, not the schema).
- GraphQL changelog: an entry only if the SDL differs.
- Hand-written GraphQL pages: none expected.

## Service catalog and public OpenAPI

- Service catalog: done ahead of the cut (darpan-developers b94e8bc): the 5 removed methods out, `admin.SystemAdminServices` in;
  `check_service_catalog.py` 338/338.
- Public OpenAPI: `api-reference/openapi.json` regenerated with `scripts/public_openapi.py` from the 3.6.0 contract (238 public
  methods, contract 7).
- API changelog: `api-reference/changelog.mdx` contract 7 entry (patch in the scratchpad).

## Engineering and self-host docs

- Runtime baseline: unchanged (JDK 21, Moqui 4, Bitronix).
- Self-host: `self-host/production.mdx` "Upgrading to 3.6" (pins, retention pause, migrations, rollback line), the SQL runner's SELECT-only datasource (`darpan_sql_ro_url/user/password`) and the closed framework apps
  (`/apps/system`, `/apps/tools`, `/notws`, `/groovysh`, `/fop`); `backend/component-layout.mdx` already drops NsRestletConfig
  (b94e8bc).

## Release notes and roadmap

- `releases/updates.mdx`: new `v3.6.0` section (patch in the scratchpad).
- `releases/roadmap.mdx`: "Recently shipped" rotates to v3.6.0 and v3.5.9; "Up next" unchanged (Fulfillment reconciliation).
