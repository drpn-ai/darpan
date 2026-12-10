# Technical Changelog For Darpan 3.9.3

This file is the engineer-facing companion to the user release notes. Keep it curated and diffable.

## Versioning decision

- Patch on 3.9.2 (Aditi 2026-12-10 "skip and cut"). No facade method or parameter change; contract stays 8.
- moqui-jexl moves to 0.2.3: a new column, and `scriptBody` becomes nullable.

## Source ranges

- Backend: darpan `v3.9.2..HEAD`; moqui-jexl `v0.2.2..v0.2.3`; darpan-agent `v0.8.1..main` (test fixtures only, not
  re-cut).
- UI: `v4.8.4..HEAD`.

## Backend

### Added
- moqui-jexl fbf2a81, 32fa0a5 (DAR-BE-466): `org.moqui.jexl.script.ScriptBodyStore` {read, write, delete, locationFor}.
  - A script's text lives at `<moqui.jexl.script.location, default dbresource://jexl/scripts>/<userScriptId>.jexl`.
  - Each change is a DbResourceFileHistory version; saving the same text writes none.
  - `UserScript.scriptLocation` is a new column and a core field, so `ownerFields` cannot set it.
  - A read falls back to `scriptBody` for a row with no location, and refuses a location outside the base.
  - `store#UserScript` stores the row first, then writes the file as the system (security review).
  - `run#UserScript`, ScriptDeploymentRunner and the EditScript screen read through the store.
- darpan 51709955 (DAR-BE-466): insights list, get and save read through the store; one unreadable file shows that
  insight with no text and logs it.
  - `delete#TenantQuery` removes the file and its versions.
  - Config transfer and version packs export the text, not the location (`dropFields: scriptLocation`).
  - An import writes the target's own file after the row's create or update (b7227aac).
- darpan 51709955: registered migration `SCRIPT_BODY_NULLABLE` (seq 320) and `NullableColumn`, the one
  suspend-transaction-and-ALTER helper. AGENT_TURN_CONVERSATION_NULLABLE and ACK_NOTE_NULLABLE now use it.
- `ScriptBodyNullableMoquiMysqlTests` (`@Tag("mysql")`, listed in `mysqlTest`).

### Changed
- darpan 51709955 (DAR-UI-188): `TenantQuerySupport.runQuery` returns each file's `rows` (every row), not
  `previewRows` (`take(20)`). The agent's proposal preview runs the same way; the query author's model still reads only
  row counts (`AgentToolExecutor.queryView`).

### Fixed
- ba8dc376 DRP-235: a findings write refused as a deadlock or lock-wait victim is tried again.

### Security
- The script file is read and written as the system:
  - The location comes only from the store, built from the script's own id.
  - A read refuses one outside the base.
  - The write follows the caller's authorized row store, in one transaction.
- Tenant scope stays on the UserScript row (tenant-scoped finder), as before.

## UI

### Added
- 2315b97 DAR-UI-188:
  - `lib/csv.ts` `toCsv` mirrors `ScriptResult.toCsv`: BOM, RFC 4180, CRLF, and a leading `'` on a formula-lead cell,
    fullwidth signs and invisible leads included; numbers are never guarded.
  - Each run file gets a download icon.
  - Every row is drawn in the run's scroll box.

### Changed
- `QueryFile.previewRows` is now `rows`. The schedule preview (DRP-188, 5 rows) is unchanged.

### Security
- None: the CSV is built from rows already on the page; no request.

## Data and configuration

- Upgrade data: the `SCRIPT_BODY_NULLABLE` registry row, which ships disabled. Dry-run it, enable it, then run it after
  the deploy.
- Startup add-missing creates `DB_RESOURCE`, `DB_RESOURCE_FILE` and `DB_RESOURCE_FILE_HISTORY` (when absent) and
  `USER_SCRIPT.SCRIPT_LOCATION`.
- New optional setting `moqui.jexl.script.location`; unset means `dbresource://jexl/scripts`.

## Validation and rollout notes

- Backend first, then app 4.8.5. Run the migration right after the backend roll; until then, saving an insight fails.
- https://github.com/drpn-ai/darpan/compare/v3.9.2...v3.9.3
- https://github.com/drpn-ai/moqui-jexl/compare/v0.2.2...v0.2.3
- https://github.com/drpn-ai/darpan-ui/compare/v4.8.4...v4.8.5

## References

- Keep a Changelog: https://keepachangelog.com/en/1.1.0/
- Semantic Versioning: https://semver.org/
