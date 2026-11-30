# Darpan 3.6.1 Release Notes

Release date: PENDING (cut prepared 2026-11-30 by Session 024 for the Coordinator; tags at the Coordinator's GO)

## Scope note

- **Hotfix on the 3.6 line** (Aditi 2026-11-30 10:27: "release last night's work on a hotfix"; name 3.6.1 hers). 3.6.1 =
  `v3.6.0` + everything on darpan `main` up to `e7066dcf` (CI fully green with Jacoco, 02:46). No new feature commits.
  PR #14 / DRP-150 is closed and stays out.
- Items: DAR-BE-417, DAR-BE-418, DAR-BE-419, DAR-BE-420, DAR-BE-402, DAR-BE-404, DAR-BE-400 (400a, 400b, step merge, OC-B),
  DAR-BE-414a, DAR-BE-399, DAR-BE-409, DAR-BE-413, DAR-UI-165, DAR-UI-166, DAR-UI-167, and the DAR-OPS-030 CI work.
- **Facade contract 7, unchanged.** `check_contract_compat.py` v3.6.0 → 3.6.1: 338 base methods preserved, 6 additive
  methods (the connection bin).
- **Upgrade data**: 2,438 records, loaded on boot. **Migrations** (all ship disabled): REKEY_MASCOT_ACTIONS (241),
  EXACT_RECORD_KEYS (250), ORPHAN_KEPT_DATA (260). Each goes enable, then `migrations run <id> --dry-run`, then run (a
  disabled row answers DISABLED to a dry run too). Order, gates and go/no-go: the wrapper runbook's 3.6.1 section
  (892a34b). RETIRED_SEED_ROWS (240) changed in code only (2392894f): a hidden SEED mascot entry now counts as an edit.
- **App** `v4.5.1` (from `v4.5.0`). **CLI** `0.7.2` (from `0.7.1`), released by the Coordinator right after the prod roll:
  its bundled list gains the five connection-bin methods (180), which need a 3.6.1 server.
- Public notes fold into the one 3.6 section of darpan-docs `releases/updates.mdx` (hotfix consolidation). No GitHub
  release pages.

## Repo targets

| Repo | From | To |
| --- | --- | --- |
| `drpn-ai/darpan` | `v3.6.0` | `v3.6.1` (release commit on `e7066dcf`) |
| `drpn-ai/darpan-hotwax` | `v1.5.0` | `v1.5.1` (on `18def03`: DAR-BE-417, 418, 420, 400a) |
| `drpn-ai/shopify-darpan` | `v0.13.0` | `v0.13.1` (on `2a7ebe2`: DAR-BE-420 bin and purge tombstone, DAR-BE-417 S2b) |
| `drpn-ai/netsuite-darpan` | `v0.9.0` | `v0.9.1` (on `1f50fb1`: DAR-BE-418) |
| `drpn-ai/database-darpan` | `v0.4.2` | `v0.4.3` (on `16898aa`: DAR-BE-417, 420) |
| `drpn-ai/darpan-agent` | `v0.5.2` | `v0.5.3` (on `79339ff`: DAR-OPS-030 CI only, no runtime change) |
| `drpn-ai/moqui-gql` | `v1.1.2` | `v1.1.3` (on `54200b1`: DAR-BE-417 API key writes) |
| `drpn-ai/moqui-rules` | `v0.2.1` | `v0.2.2` (on `3d11d26`: DAR-BE-414a) |
| `drpn-ai/moqui-jexl` | `v0.2.2` | unchanged |
| `drpn-ai/moqui-framework` fork | `master` | `master` (DAR-BE-399 3befa4e2, 4f46a9d2; DAR-BE-402's 30c6d701; R10 4c0ed356) |
| `drpn-ai/darpan-ui` | `v4.5.0` | `v4.5.1` (on `54df695`) |
| `drpn-ai/darpan-docker-config` | `v3.6.0` | `v3.6.1` (every prod pin above except moqui-jexl); `sm-v3.6.1` is cut at SM's roll |
| `drpn-ai/darpan-cli` + `homebrew-tap` | `v0.7.1` | `v0.7.2` (after the prod roll; the Coordinator's) |

## User-visible changes

Client-facing: the public `releases/updates.mdx` 3.6 section and the release email are written from this section. Plain
words. No API call counts, read tallies, cost or alerts-room changes (Darpan team only, D21).

### Connections
- Deleting a connection moves it to a bin for 14 days instead of erasing it at once. **Show archived** on each connection
  list shows what is in the bin; **Restore** brings it back with its settings. You can also restore from the CLI
  (darpan-cli 0.7.2 or later). After 14 days Darpan deletes it for good, with the data it kept for it. This covers NetSuite,
  HotWax, Shopify, SFTP and database connections. Automations that read a binned connection are paused, and stay paused
  after a restore until you turn them back on. A connection that an audit reads can't be deleted. (DAR-BE-420)
- SFTP servers can now be deleted (to the bin), like the other connections. (DAR-BE-420)

### Run results and counts
- A run of uploaded files goes through the same steps as a connected run: its timeline shows each file staged, then the
  compare, conclusions and write. Conclusions (CSV files included) and hiding apply to uploads, so their counts are the
  counts after hiding. An uploaded file with no records closes the run as "no data". A cancel takes effect between steps.
  Uploaded files are still not checked against a live system. (DAR-BE-400b)
- A scheduled run's result is named after its saved run: Cmd+K shows and finds it by the run's name instead of its file
  name, and the result page names it. Results from before this release keep their old label. (DAR-BE-400 OC-B)
- The result page's tiles, the run history, the diff page and search all show the run's stored counts, so they agree with
  each other and with the notification. Numbers change only for runs whose stored result and run row disagreed.
  (DAR-BE-404 OC-3, OC-4)
- Large results open and download without loading everything first: the result page and its CSV stream the result in
  one pass. (DAR-BE-413)
- A run-completed message reports the run's stored duplicate count as it is. (DAR-BE-404 OC-2)
- An evaluate run's or automation's run-completed message calls its findings value differences, not repeated keys. The
  total is unchanged. (DAR-BE-404 OC-1)
- Record keys compare exactly, case and trailing spaces included: "SO1", "so1" and "SO1 " are three findings from now on.
  Findings merged before are not split back. Typing an id in the order lookup still ignores case. A sync pulse no longer
  loses a batch of keys when one differs from another only by case or a trailing space. (DAR-BE-402)
- When a file is read again under the same name, an older Keep decision no longer applies to the new copy: every record of
  the new copy is read as kept. Keep files written before this release are accepted this once. (DAR-BE-418)

### Sign-in and access
- Every sign-in attempt, authenticator code and recovery code is counted toward the account lockout before it is checked.
  If an attempt can't be counted, it is refused, even with the right password; the person sees the usual "invalid
  credentials" answer and can try again. (DAR-BE-399)
- While an account is locked out after too many wrong passwords, authenticator and recovery codes are refused too. The
  lockout ends on its own after five minutes. (DAR-BE-399)
- Setting a password, including an admin reset, no longer re-enables a locked or disabled account; use **Enable** in the
  admin app. (DAR-BE-399)
- A query schedule owned by a Darpan admin is no longer switched off at its first run. (DAR-BE-417 OC-417b)

## Operator-visible changes

Darpan team only (internal pack). Never in client notes.

- DAR-BE-420: retention `CONNECTION_BIN` (`darpan.retention.connectionBin.days`, default 14) purges binned connections:
  Shopify tombstone first, then `drop#ConnectionKeptData` for the owner and every grantee, endpoint settings, grants and
  children, then the row; a refreshing copy waits a night; dry run counts only. Phase 1 (bin) never ships without phase 2
  (purge): both are in. Config transfer and config-version restore respect the bin; an export warns about a binned
  connection. `ORPHAN_KEPT_DATA` drops kept data left by deletes from before the bin (irreversible): enable, dry run on
  UAT, prod and SM, Aditi reads the group list, then run on her go, off-peak.
- DAR-BE-402: `AUDIT_FINDING.RECORD_KEY` and `SYNC_PULSE_PRESENT_KEY.RECORD_KEY` become `text-medium-exact`.
  `EXACT_RECORD_KEYS` (MySQL: `utf8_general_ci` → `utf8mb4_0900_bin`, `ALGORITHM=COPY, LOCK=SHARED`: writes wait for the copy)
  runs with darpan-admin `live` empty (enable, dry run, then run) on MySQL 8 only; the UAT run sets the time; never while
  any tenant's Cyber Monday pulses are on (it rebuilds SYNC_PULSE_PRESENT_KEY). SM needs fork master >= 30c6d701 before
  darpan 3.6.1 (its recipe keeps MOQUI_FRAMEWORK_REF=master). Not in the release that carries DAR-BE-401's migration (401 has no commits; not here).
- DAR-BE-417: one tenant access scope per request; every write re-checks live. Ships as one set: darpan >= 3b85784a with
  database-darpan >= 6de0da1, darpan-hotwax >= 745d93b and moqui-gql >= 54200b1 (component XML names darpan's *Live gates,
  which compile lazily). The CLI's Darpan-admin check dates memberships at the request's time instead of the wall clock
  (differs only under the user-less sync pulse's effective time).
- DAR-BE-418: Keep summaries carry the extract's identity (records, bytes, SHA-256). `KeepArtifacts.ACCEPT_UNIDENTIFIED`
  stays `true` in 3.6.1 (legacy summaries accepted and logged). Its switch to `false` belongs to the release AFTER 3.6.1.
- DAR-BE-404: six nullable `ReconciliationRunResult` columns (`ruleDifferenceCount`, `duplicateDifferenceCount`,
  `hiddenMissingInFile1Count`, `hiddenMissingInFile2Count`, `hiddenRuleCount`, `hiddenDuplicateCount`) arrive by add-missing
  (MySQL-proven); the conclude step and each verification pass check the counts record against the rows they kept.
- DAR-BE-399: count-first failed logins on darpan's and the framework's own services (fork 3befa4e2, 4f46a9d2 ride every image
  build). Sign-in failures that can't be counted log `ERROR [CNTFAIL]`.
- DAR-BE-419: 190 facade services reply through one `FacadeEnvelope` interface; openapi.json and the facade snapshot unchanged.
  Open: Aditi's contract decision on the three DataSourceDefinition services (adding `messages` = a contract change).
- DAR-BE-400a and step merge C1/C2: extract dispatch and verification move out of AutomationExecutionSupport (move only); one
  builder for the compare stage on both run paths; `reconcile#GenericFiles`' rule-set mode is gone (the mapping bridge stays
  for DAR-BE-421).
- DAR-BE-409: a landed extract path is stored relative only, through one resolver (`file1/file2/resultDataManagerPath`).
- DAR-BE-413: the run result page and CSV stream the result in one pass, never a whole-document load.
- DAR-BE-414a: a rule set's KieBase lives in `ec.cache`, cleared by EECAs; the rule-eval halt timer stops when Moqui stops
  (moqui-rules v0.2.2).
- DAR-UI-167: mascot control entries keyed by a stable id; `REKEY_MASCOT_ACTIONS` carries prod edits to the new keys
  (seed load on boot, then enable, dry run, run; a pair edited on both rows is listed for Aditi). DAR-UI-165: mascot anchors found through
  nested component imports (regenerated seed). DAR-UI-166: every popup on AppDialog/AppPopover (Esc, outside press, focus
  return, page blur).
- DAR-OPS-030: BouncyCastle's `[1.80,1.81)` range pinned to 1.80.2 (no Maven Central version-list lookup at build); every
  component repo's CI runs its tests.

## Upgrade data

- 2,438 records from 2 darpan-seed files (`release_preflight.py generate --backend-previous-ref v3.6.0` in an isolated
  clone of `origin/main` at `e7066dcf`): the mascot and route regeneration (AppContentEntry 621, AppContentSeed 1,
  AppRoute 60, AppRouteAnchor 1,753; every row's seedMark moved) and 3 DarpanMigration rows (REKEY_MASCOT_ACTIONS 241,
  EXACT_RECORD_KEYS 250, ORPHAN_KEPT_DATA 260, all `enabled="N"`).
- FK order checked by hand (ORDERING NOTE at the top of the file): the AppContent entities declare no relationship to each
  other, and no DarpanMigrationPrereq row rides here. No `seed`-type file changed, so no brain code needs restating.
- Previous archived: `data/releases/3.6.0/upgrade-data.xml` equals the `v3.6.0` root (cmp). Loaded at boot (entrypoint
  `DARPAN_LOAD_UPGRADE_DATA` default Y).

## Verification

- `release-checklist.md`.

## Deferred items

- DAR-BE-418 stale switch (`KeepArtifacts.ACCEPT_UNIDENTIFIED = false`, the test's stale assertion, the OC10 guard): the
  release after 3.6.1.
- DAR-BE-419: the DataSourceDefinition services' envelope (contract decision, Aditi).
- DAR-BE-410, 415, 416, 421 (remaining run-path items): design-first, not built.
- darpan-cli 0.7.2: released after the prod roll (needs a 3.6.1 server).

## Rollback or fallback notes

- Roll back by redeploying `v3.6.0` (docker-config `v3.6.0-r10` recipe). The new columns stay (nullable, unread by 3.6.0).
  Caveats (runbook 3.6.1-3): (a) connections binned under 3.6.1 come back as live on 3.6.0 (it does not read
  `isArchived`), and their automations can run: restore or purge them first; (b) after REKEY_MASCOT_ACTIONS, 3.6.0's seed
  re-inserts the name-keyed rows unedited, so carried mascot edits stop showing until 3.6.1 is back; (c) after
  EXACT_RECORD_KEYS, 3.6.0's order lookup matches finding keys case-sensitively. ORPHAN_KEPT_DATA's deletes are permanent.
  Run the three migrations only after the post-roll checks pass.
- Go/no-go: `darpan-admin --target prod live` shows no running run and nothing due in 30 minutes.
