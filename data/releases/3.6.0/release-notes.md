# Darpan 3.6.0 Release Notes

Release date: PENDING (cut when the DAR-OPS-029 sweep is green; draft 2026-11-29 by Session 006 for the Coordinator)

## Scope note

- **The DAR-OPS-029 code-health sweep, released as one** (Aditi D18: no release and no hotfix until every slice, S99 and
  every release gate is done; D38 2026-11-29 09:58: darpan v3.6.0, app v4.5.0, darpan-cli 0.7.1; component tags and moqui-gql v1.1.2 by the Coordinator 10:13; UAT, then prod when green,
  SM after one clean prod morning). 3.6.0 = `v3.5.9` + the sweep's darpan commits on `main`.
- **Facade contract 7** (from 6): methods and fields removed, list fields typed as arrays of objects (S31, OC159). One bump
  covers every break since 3.5.9, because contract 7 has never shipped (see `technical-changelog.md`).
- **Upgrade data**: 2,285 records, loaded on boot (`upgrade-data-review.md`). **Migrations**: NSRESTLET_DROP (175),
  ORPHAN_SCHEMA_DROPS (180), LLM_WORKSPACE_REMOTES (190), AGENT_TURN_CONVERSATION_NULLABLE (200), DARPAN_SETTING_VALUE_WIDE
  (210), RULE_LOGIC_SHAPE_CHECK (230, report only) and RETIRED_SEED_ROWS (240, c139be57; D38). All ship disabled; run them one id at a
  time after the roll (runbook §4).
- **App** `v4.5.0` (from `v4.4.20`). **CLI** `0.7.1` (from `0.7.0`): its bundled method list drops `get#LlmSettings`.

## Repo targets

| Repo | From | To |
| --- | --- | --- |
| `drpn-ai/darpan` | `v3.5.9` | `v3.6.0` |
| `drpn-ai/darpan-hotwax` | `v1.4.1` | `v1.5.0` |
| `drpn-ai/shopify-darpan` | `v0.12.0` | `v0.13.0` |
| `drpn-ai/netsuite-darpan` | `v0.8.1` | `v0.9.0` |
| `drpn-ai/database-darpan` | `v0.4.1` | `v0.4.2` |
| `drpn-ai/darpan-agent` | `v0.5.1` | `v0.5.2` (2f90013d: OC186, OC233, OC244) |
| `drpn-ai/moqui-gql` | `v1.1.1` | `v1.1.2` (11f6557: OC211, OC243) |
| `drpn-ai/moqui-rules` | `v0.2.0` | `v0.2.1` (2ecc6f2: OC242) |
| `drpn-ai/moqui-jexl` | `v0.2.2` | unchanged |
| `drpn-ai/moqui-framework` fork | `master` | `master` (OC41, OC149, OC208, OC217 ride every image build) |
| `drpn-ai/darpan-ui` | `v4.4.20` | `v4.5.0` |
| `drpn-ai/darpan-docker-config` | `v3.5.9` | `v3.6.0` (every prod pin above); `sm-v3.6.0` is cut at SM's roll |
| `drpn-ai/darpan-cli` + `homebrew-tap` | `v0.7.0` | `v0.7.1` |

## User-visible changes

Client-facing (the public `releases/updates.mdx` entry is written from this section). Plain words, what a user sees. No API
call counts, read tallies or cost (Darpan-team only, D21).

### Run results and counts
- When a key repeats on one side, its partner record shows as its own row ("Paired with a key repeated in …"). Totals add
  up; runs with repeated keys show more rows. Hiding a key's repeats also hides its partner rows once every repeat is hidden.
- The run result page has a fourth group, **Duplicated**, for repeated keys. The Rule differences group matches its count.
- A run that failed, was cancelled or found no data says so on every page that shows it: the saved result, run history and
  the automation dashboard.
- The Missing and Rule difference tiles show the number of rows you get when you click them.
- Rows hidden by a conclusion come off the difference counts, and off the "N mismatches" in notifications.
- Records with a blank key, and a side that read no records, add a warning to the run instead of passing silently.
- Mapping runs count a repeated key as a duplicate instead of a clean match, and honour files without a header row.
- A run with nothing to compare, or with only value differences or repeated keys, is no longer reported as clean.
- A rule-engine or result-file failure fails the run with a reason.
- A count of 0 shows as 0, not blank.
- Keys written as decimals ("7.0") and keys ending in a tab or line break match their plain form.
- Runs comparing two sources with the same label are checked per side again.
- Rows in a result file come in a stable order.
- An automation run whose rule failed is stored as failed, matching the run.
- SFTP rule-set runs tell **Notify me** how many rule differences they found, and in which fields, like API runs do.

### Dates and time zones
- An automation's custom date window is saved in its own time zone. Editing an automation keeps its window sizes.
- Manual runs and their retries use the window the data was actually read over, in the tenant's zone.
- Automations created from the CLI run on the tenant's clock, and an edit keeps the stored zone. A tenant with no zone set
  uses UTC for windows for every user; times on screen still follow each person's preferred zone.

### Audits
- Audit reports count an order once per morning, an audit with no checks is not "complete", steps sort the same
  everywhere, and a statement with an unknown category shows under Uncategorised.
- A check that could not read, compare or record its results shows as not checked that morning, and no longer closes
  findings that are still true.
- Findings close per statement: a record still breaking another statement keeps its finding open.
- The audit email and the daily digest show "Not checked this morning." for a rule that did not run.
- Rows no statement owns appear under **Not covered by any rule**.
- Picking a cause lists only the orders headed by that cause.
- An audit retry uses the read time of its own data, and is refused when a later run has already recorded.
- Replaying an older day no longer overwrites a finding's current state.
- When two statements hold the same record, the earliest finding is kept.
- Fewer wrong causes when payment or return status data is incomplete ("never paid", "partly given back", "still open").
- A cause with several products names them in a fixed order.
- Scheduled audit-finding query files keep the same row order.
- Runs with a Keep step stop skipping or mislabelling records after a stale or lost Keep file.

### Notifications and chat rooms
- A run the watchdog stops posts a neutral "did not finish, produced no results" line, and its run page says why.
- Raw error text no longer reaches client chat rooms.
- A sync pulse whose upstream data can't be read no longer reports "caught up".
- A new sync pair starts with the pulse off; peak periods still turn it on.
- Tenant Settings shows "—" when a read fails, and connection checks say how many were skipped.
- A chat space's stored webhook is sent to only over https and only to its provider (Google Chat, Slack).

### Sign-in and access
- Changing or resetting a password, or **Sign out everywhere**, ends every session: other tabs, CLI keys and pending CLI
  sign-ins included.
- Failed sign-in attempts are counted safely under load, so the lockout limit holds. A temporary lockout no longer signs out
  sessions or CLI keys that are already open; changing the password stays refused until it ends.
- Five wrong codes while setting up two-factor end the setup.
- Passkey sign-in without a username works with passkeys stored on the device. Security keys that don't store the account
  use password and code.
- A person required to use two-factor loses web access at the required date until they add one.
- The "Password changed" and "session ended" messages on the sign-in page are informational, not errors.
- View-only members can't cancel runs, run database queries, test database connections or read live NetSuite fields.
- Chat webhook links and NetSuite header values are shown only to people who may edit them.
- The in-app agent looks up records only through the tenant's own connections; the CLI's change-ticket list is for editors
  and admins.
- A connection another tenant has not shared can't be used for a dataset, a NetSuite check or a saved run's side.
- A User who may save a connection may also test it and edit its endpoints.
- Connection addresses in reserved network ranges are refused, for API and database connections alike.
- Security hardening across sign-in, the API, GraphQL, database queries and stored error text.

### Connections and sources
- The NetSuite RESTlet connection type is gone: NetSuite checks use SuiteQL connections. Old RESTlet bookmarks no longer
  redirect.
- Legacy mapping saved runs are retired; SFTP mapping compares are unchanged. Cmd+K no longer offers them.
- A new Shopify install starts with every endpoint on.
- When a Shopify store uninstalls and asks for erasure, Darpan also deletes that store's kept copies and ID index, for every
  tenant that held access, and for a connection already deleted.
- A Shopify status filter takes one value.
- Shopify return and refund reads fail or warn when they can't finish, instead of passing a partial read.
- NetSuite reads page safely while records change, fail instead of truncating, and treat an empty exception field as "not
  waived". A SuiteQL query may contain words like 'Drop Ship' inside quotes.
- HotWax lookups report a lookup the server ignored instead of calling every order missing. HotWax windows read as UTC, and
  a backwards window is refused. Editing a HotWax connection with the headers field blank keeps the saved headers.
- HotWax order records say when one of their lists (identifications, ship groups, notes, statuses) was cut short.
- Exchange and return checks still run, or warn, when a side file can't be read; one HotWax return line can't match two
  Shopify events.
- ID search results come in a stable order; erased connections stay erased.
- Data-defined reads fail loudly at their limits; padded ids ("007") match as text; bad money text gives no total instead of
  a wrong one; time rules use the run's reference time.
- Database connections: a healthy DB2 source no longer reads as failed, a TLS connect failure says so in plain words, and a
  query with a backslash before a quote is refused with the fix.

### Rules and settings
- A stored rule with no field path is kept and marked "needs a path"; saving waits until each rule has one (it was dropped).
- Long text settings save correctly.
- A peak period name can't contain a date. Held runs on a peak period are listed in a fixed order.
- Config transfer gives imported audit automations the target audit's schedule and checks enum values.
- Creating a user needs an email address.
- The "Requests and Roadmap" page is gone. The unused AI provider settings are gone.
- The old admin screens under `/apps/darpan`, and the framework's System and Tools apps, are closed; the app and the admin app
  cover them.
- The rule-set wizard's Esc works again after a visit to a connection page. The connection dashboard opens with the record
  title and fact strip.
- API contract version 7: list fields are typed as arrays of objects and bare maps as open objects (the wire is unchanged);
  `run#GenericDiff`, `get#LlmSettings`, `save#LlmSettings`, `list#NsRestletConfigs` and `save#NsRestletConfig` are removed.

## Operator-visible changes

Darpan team only (internal pack). Never in client notes.

- Alerts room and error surfaces: secret masking (OC3, OC59, OC83, OC143, OC156); new alerts-room cards (OC54 tail, OC97,
  OC107, OC119, OC141); SFTP failure reason (OC117); request-id log forging (OC88); run-row, dataset, alerts-room and digest text
  redacted before storing and on read (OC215, OC216, OC239); artifact-hit query strings masked, OAuth callbacks untracked
  (OC217, fork); one secret rule set for core and agent, redact before truncating (OC218, OC227, OC233, OC244).
- OC102 (D21): the audit read-count line moves from client emails and cards to the alerts room and the staff digest.
- OC95: a connection refused before any request is not counted as a Shopify call (call tallies are team-only).
- OC186 (D29): one-shot agent writers record their model spend in AgentUsageLedger. Needs AGENT_TURN_CONVERSATION_NULLABLE.
- DAR-ADMIN-017: the admin app and darpan-admin gain a read-only SQL runner (fresh two-factor code, 15-minute window, audited),
  server info and cache list/clear. Fails closed until the SELECT-only datasource exists (runbook §4 S1-S4).
- OC62: rule-set child rows are stamped on create; the hourly stamp job is retired (RULE_TENANT_STAMPS is the backfill).
- OC142: a parked migration stays parked on deploy; migration runs can't double-run.
- OC149, OC208: the framework masks password/token/code values in artifact hits and re-checks a lockout after a password match
  (fork; ships with every build).
- OC28, OC30, OC42: judge replay counts and warnings. OC168-OC171: the agent proposal's backtest preview refuses cut-off or
  incomplete inputs.
- OC6: tenant rules compile only as generated (RULE_LOGIC_SHAPE_CHECK lists any that won't, right after the roll). OC29: rules
  on Keep decisions are refused.
- OC213, OC214, OC240: `/rest/s1/moqui/**`, `/apps/system/**`, `/notws`, `/groovysh` and `/fop` are closed; the route fences match
  the screen path.
- OC199, OC212, OC220, OC223, OC225, OC230, OC235, OC237, OC238, OC241: correctness and safety fixes with no expected visible
  change. Also OC38, OC58, OC63, OC69, OC106, OC116, OC118, OC121, OC147, OC130, OC49, OC40, OC64, OC65, OC66, OC131, OC162,
  OC163, OC91.
- DoS bounds: OC210, OC211, OC219, OC231, OC242, OC243 (GraphQL cost walk, Shopify field guard, huge-exponent numbers).
- S36b: deploys stop re-upserting the NsRestletConfig `__TABLE_BOOTSTRAP__` row; NSRESTLET_DROP drops the table.
- D28: the dead NetSuite inventory-adjustment path is deleted.
- C16: NetSuite SESSION_ZONE is America/Los_Angeles; no NetSuite dataset for a non-Pacific account yet.
- The HotWax definitions file (darpan-hotwax `HotWaxDataSourceDefinitionsSeedData.xml`, darpan-seed) loads on boot:
  OMS_ORDERS_GQL_V1 gains orderItems and itemQuantity (S40d, OC225) and the fullness flags (OC224). The definition is DRAFT, so
  no live read changes until it is promoted.

## Upgrade data

- 2,285 records from 7 darpan-seed files (`release_preflight.py generate --backend-previous-ref v3.5.9` in a throwaway
  worktree of `origin/main`): the mascot and route regeneration (AppContentEntry 617, AppContentSeed 1, AppRoute 60,
  AppRouteAnchor 1,588; every row's seedMark moved); AuditSharedRead type + 3 enums (moved from AuditSeedData); EmailCopyBlock
  `rule.notrun`, `rule.partly`; 9 DarpanMigration rows (RETIRED_SEED_ROWS included); ServiceJob `sweep_RuleChildTenantStamps_hourly` (retired, paused by
  apply#JobDefaults); ArtifactGroup `DARPAN_SCREEN_UI` (description only); EntityFilter `DARPAN_SCOPE_RECORD_ID_INDEX_DROP`;
  SourceSystemConnector SHOPIFY. Rows the sweep retired leave by migration, not by seed: NSRESTLET_DROP deletes `SCFG_NS_RESTLET`
  and `DARPAN_SCOPE_NS_RESTLET`; RETIRED_SEED_ROWS deletes the D10 route row, `AUT_WIN_STATE`, `CDS_KEEP_FILE_1/2` and stale mascot rows.
- FK order checked by hand (ORDERING NOTE at the top of the file). No `seed`-type file gained a row (ConclusionCatalogSeedData
  lost one comment), so no brain code needs restating.
- Previous archived: `data/releases/3.5.9/upgrade-data.xml` equals the `v3.5.9` root. Loaded at boot (entrypoint
  `DARPAN_LOAD_UPGRADE_DATA` default Y, every darpan-seed file by type, every component).

## Verification

- `release-checklist.md`.

## Deferred items

- RETIRED_SEED_ROWS landed (c139be57, seq 240); the pack was regenerated on it (10:37). Any later sweep commit to `data/` means
  regenerating again (`regen-darpan-pack.sh`).
- Parked P-3 is answered by D38 (RETIRED_SEED_ROWS).

## Rollback or fallback notes

- Roll back by redeploying `v3.5.9` (prod image from the 3.5.9 roll). Once NSRESTLET_DROP or ORPHAN_SCHEMA_DROPS has run, a
  rollback image still boots (Moqui re-creates dropped tables empty and adds dropped columns null), but the dropped data is gone:
  run the drops only after the first post-roll checks pass.
- Go/no-go: `darpan-admin --target prod live` shows no running run, nothing due in 30 minutes, well before the nightly schedule.
