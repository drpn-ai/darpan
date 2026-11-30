# Docs Impact For Darpan 3.6.2

Each shipped item names the page changed in each surface, or none with a reason. 3.6.2 is a patch on the 3.6 line: its
release notes fold into the one 3.6 section of `releases/updates.mdx` (retitled v3.6.2; no new public section, no GitHub
release page). Written by Session 025; pages written from the code at darpan 339677f0 (the final cut), darpan-hotwax 95c2592 (v1.5.2), shopify-darpan
899c8f8 (v0.13.2), darpan-ui 9d2ef44 (v4.5.4) and the wrapper's darpan-cli a666e3f, not seen in a browser.

## Product docs (docs.drpn.ai)

| Item | Change | How-to | Reference | Troubleshooting | Setup / service details |
| --- | --- | --- | --- | --- | --- |
| DAR-BE-428 pulse names each newly late order | while a pair is already late, a pulse that finds more orders past the allowance posts "N more past the allowance: #A, #B (M in all)", oldest first, at most five named | `guides/peak-periods-and-sync-pulse.mdx` (what the pulse posts) | none: no field, setting or status changes | none: there is no new message to diagnose | none: no connection changes |
| DAR-BE-426 a pulse day reports on itself only | the first pulse of a new peak date closes what an earlier date left open, without a post; back-to-back dates stay one stretch | `guides/peak-periods-and-sync-pulse.mdx` (what the pulse posts) | none | `troubleshooting/automations-and-alerts.mdx` (yesterday's late orders left the pulse with no caught-up card) | none |
| DAR-BE-392 headline and "Do this" never show a {placeholder} | an unfillable headline falls back to the default; an unfillable fix gives way to the check's fix, else the stock instruction | `guides/audits.mdx` (Add a check: the words row) | none: the glossary's finding terms are unchanged | none: the braces no longer appear, so there is nothing new to diagnose | none |
| DAR-UI-169 + darpan a3b2cfb5 (app 4.5.4) "Fixed when" | the finding detail shows the check's passes-when line under Do this, only when it fills whole | `guides/audits.mdx` (Read the audit page: the finding's reading order; Add a check: the words row) | none | none | none |
| DRP-161 CHAT_WEBHOOK_URLS migration | internal: copies old chat-space webhook links before the orphan drop; operators run it | none: no step or label changes for tenants | none | none | none |
| darpan-cli 0.7.3 (DRP-163, DRP-164), released apart from this cut | `findings by-order` lists open findings by default (`--state acknowledged` or `all`); `darpan <command> --help` prints that command's flags | `getting-started/set-up-darpan-cli.mdx` (First commands: by-order row, help row) | none: the CLI's own reference is `darpan help` | none | none |
| app 4.5.2, 4.5.3 (DRP-153, DRP-158) | a no-data run opens its run page; run history's failed and running tiles show the run's own time | none: display fixes, no label, step or route changes; kept out of the release notes | none | none | none |
| DRP-170 findings write timeout | a big audit check's findings write gets 600 s instead of the 60 s default, so it records instead of failing | none: no step or label changes | none: no field or status changes | none: no troubleshooting page describes a check whose findings write failed (the 3.6.0 "Not checked this morning." entry is still owed, DAR-REL-007) | none |
| DAR-BE-430 shared whole-window read (34783545, c98cb68c, 0818aecf) | checks reading the same NetSuite query over the same window share one read when the read by change is refused, and however their source's metadata was saved; a refused shared read never stays READING | none: the audits guide already says the checks of one morning that read the same thing share one read | none | none: no page describes a check waiting on a shared read | none (release notes: Aditi's line under Audits) |
| DAR-BE-432 per-rule mismatch lines | a run-completed message's line for each rule counts only the rows the run reports; a rule whose every row is hidden has no line | `guides/run-completion-alerts.mdx` (What the alert says: the Details lines) | none: no field or status changes | none: the counts now agree, so there is nothing new to diagnose | none |
| DAR-BE-433 run update during a held peak period (41052d1e, 339677f0) | a check a peak period's sync lag allowance holds past the run's day belongs to the next run, so the update after a run goes out each morning | `guides/audits.mdx` (Audit settings: the update after each run) | none | none: `troubleshooting/audits.mdx` "The update after a run did not arrive" lists setting causes, and this one no longer happens | none |
| DRP-172 Shopify orders carry Return Status (shopify-darpan v0.13.2) | an order held for an online exchange's return can be told from one Shopify never fulfilled, by a cause | `guides/returns-and-exchanges.mdx` (Exchanges: the held exchange and **Return Status**) | none: the setup page does not list order fields | none | none: the Shopify connection needs no new scope |
| DAR-BE-434 isCancelled on HotWax and Shopify orders (darpan-hotwax v1.5.2, shopify-darpan v0.13.2) | each order record carries whether it is cancelled; no existing rule reads it, so no run's rows change | none: a field for a rule to compare; the setup pages list no derived order flags (`isCompleted`, `isFulfilled` are not listed either); release notes, Connections | none | none | none |
| DRP-162 dev:stack port check | local developer tooling | none: developer machine only | none | none | none |
| DAR-BE-429 PULSE_STALE_EPISODES migration | ends a pulse episode an earlier peak date left open, so a quiet pair posts its current late orders again; operators run it right after the roll | none: operator step only, no user-visible change of its own (release notes: one Operators line) | none | none | none |

The 3.6.0 pack's post-cut list stays owed in darpan-docs, outside this patch (DAR-REL-007 `next:`).

## GraphQL reference (developers.drpn.ai)

- SDL compared against: prod's SDL (`https://api.drpn.ai/rest/s1/graphql/sdl`, darpan 3.6.1); no 3.6.2 stack runs
  during the cut. darpan v3.6.1..339677f0 changes no entity, facade method or GraphQL schema file (DAR-BE-429 adds an
  internal migration service; DRP-170 changes a transaction timeout; DAR-BE-430, 432 and 433 change Groovy only), so 3.6.2's SDL is 3.6.1's;
  `FixVerify.passesWhen` was already nullable. v3.6.1..339677f0 adds only internal (non-facade) service changes; darpan-hotwax
  v1.5.1..95c2592 changes seed data and Groovy, shopify-darpan v0.13.1..899c8f8 changes Groovy (`returnStatus` is a field
  Darpan reads from Shopify's GraphQL, not one Darpan's schema serves). It matches the snapshot.
- Snapshot refreshed: none: the SDL is unchanged since 3.6.1.
- GraphQL changelog: `graphql/changelog.mdx`: 3.6.2: `headline`, `fix.action` and `fix.verify.passesWhen` never carry a
  raw `{placeholder}`; `passesWhen` is null when the check has no passes-when line or names a value the finding lacks.
  No schema change.
- Hand-written GraphQL pages: `graphql/tasks/read-one-finding.mdx` (the `fix.verify.passesWhen` row: its null cases).
  The generated FixVerify object page follows the SDL, whose description is unchanged, so it stays as generated.

## Service catalog and public OpenAPI

- Service catalog: `api-reference/service-catalog.mdx`: header moved to 3.6.2 (contract 7). No method added, removed or
  changed: `migrate#ChatSpaceWebhookUrls` is an internal migration service, not a facade method.
- Public OpenAPI: `api-reference/openapi.json` regenerated with `scripts/public_openapi.py` from the 3.6.2 contract
  (version 3.6.2, contract 7, 244 public methods, none added or removed).
- API changelog: `api-reference/changelog.mdx`: 3.6.2 in the contract 7 row and the no-method-change list; a
  "Darpan 3.6.2" note: a finding document's `headline`, `fix.action` and `fix.verify.passesWhen` never carry a raw
  `{placeholder}` (`get#AuditFinding` and the report's findings).

## Engineering and self-host docs

- Runtime baseline: none: unchanged (JDK 21, Moqui 4, Bitronix, Spark 4.2.1, Drools 10.2.0). DRP-170 sets one service's
  transaction timeout; no engineering page lists service timeouts.
- Backend:
  - `backend/migrations.mdx`: `CHAT_WEBHOOK_URLS` (seq 178, before `ORPHAN_SCHEMA_DROPS`; honours dry run; where the drop
    already ran, the drop needs `--force` afterwards), and `PULSE_STALE_EPISODES` (seq 270, dry run lists pairs and order names).
  - `backend/reconciliation-engine.mdx`: audit shared reads, the whole-window share, the source key by metadata parameters
    and a refused read's row (DAR-BE-430); the per-rule tally losing its hidden rows (`hiddenByRule`, DAR-BE-432).
  - DAR-BE-433: none: no engineering page describes when the run update counts a fire as still owed.
  - DRP-172, DAR-BE-434: none on engineering pages; `self-host/production.mdx` names the fields and the data definition.
  - DAR-BE-426, DAR-BE-428: none: no engineering page describes the pulse's post decisions (the
    `run_SyncPulse` job row in `backend/operations-and-validation.mdx` is unchanged).
  - DAR-BE-392, a3b2cfb5: none: template filling is not described on an engineering page.
- Self-host:
  - `self-host/production.mdx`: "Upgrading to 3.6.2" (pins: darpan, darpan-hotwax v1.5.2, shopify-darpan v0.13.2; upgrade
    data (two records) plus the boot load's `OMS_ORDERS_GQL_V1` row, `PULSE_STALE_EPISODES` right after the roll, then `CHAT_WEBHOOK_URLS`, each enable, dry run, read, run,
    then `ORPHAN_SCHEMA_DROPS` with `--force` where it already ran; backend before app 4.5.4).
  - `self-host/troubleshooting.mdx`: none: no new log line or refusal.

## Release notes and roadmap

- `releases/updates.mdx`: hotfix consolidation: the v3.6.1 section becomes `v3.6.2` (builds to deploy: darpan 3.6.2, app
  4.5.4, CLI 0.7.3), with 3.6.2's changes marked "(3.6.2)" in Run results, Audits, Notifications and Connections, the
  CLI line, and a 3.6.2 Operators line (darpan-hotwax v1.5.2, shopify-darpan v0.13.2 move with it). Outcomes only.
- `releases/roadmap.mdx`: "Recently shipped" is v3.6.2 (the 3.6 card, retitled, one sentence added) and v3.5.9; "Up next"
  unchanged. No security hardening or internal refactor on the roadmap.
