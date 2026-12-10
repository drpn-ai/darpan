# Darpan 3.9.3 Release Notes

Release date: `2026-12-10`

## Scope note

Release `3.9.3` is a patch on 3.9.2, cut from `main` the same day. Aditi 2026-12-10: "yes, build both", then "skip and
cut". The UAT step was skipped because UAT's database is stopped by the AWS spend limit. It carries everything pushed to
`main` after the 3.9.2 cut:

- DAR-BE-466: an insight's script lives in a versioned file, with no 4,095-character cap.
- DAR-UI-188: a play gives every row, and each file downloads.
- DRP-235: a findings write that loses a deadlock or lock wait is tried again.

## Repo targets

- `drpn-ai/darpan` `v3.9.3`: main `b7227aac` plus the release commit.
- `drpn-ai/moqui-jexl` `v0.2.3`: main `32fa0a5`, already tagged so UAT's image could build `main`.
- `drpn-ai/darpan-ui` `v4.8.5`: main `2315b97` plus the version commit.
- Not re-cut:
  - darpan-agent stays `v0.8.1`. Its only commit since, `c0b3a9f`, is test fixtures.
  - No code since their tags: darpan-hotwax `v1.8.0`, shopify-darpan `v0.16.0`, netsuite-darpan `v0.12.0`,
    database-darpan `v0.4.4`, moqui-gql `v1.2.0`, moqui-rules `v0.2.2`, moqui-sftp `v1.0.3`.
- `drpn-ai/darpan-docker-config` `v3.9.3`: `docker/prod/Dockerfile` moves `DARPAN_REF` and `MOQUI_JEXL_REF`.
  `docker/Dockerfile` (UAT) already points at moqui-jexl `v0.2.3`.

## User-visible changes

- **No length cap on insights.** An insight's script can be any length; the 4,095-character cap is gone. Every save that
  changes it is kept as a version. Gorjana's "NetSuite report for HotWax" (5,897 characters) was refused before this
  (DAR-BE-466).
- **Every row after a play.** Playing an insight shows every row of each file, not the first 20. Each file has a
  download button that saves the same CSV a scheduled send attaches (DAR-UI-188).
- **Deadlock retry.** A findings write refused as a deadlock or lock-wait victim is tried again instead of failing the
  check (DRP-235).

## Operator-visible changes

- moqui-jexl `0.2.3`: `ScriptBodyStore` keeps a script's text at `dbresource://jexl/scripts/<userScriptId>.jexl`
  (setting `moqui.jexl.script.location`), and `UserScript.scriptLocation` names the file.
  - `scriptBody` stays empty for every script saved from now on.
  - Rows saved before keep their text in the column and still run. Each one moves to a file on its next save.
  - Moqui's startup add-missing creates the `DB_RESOURCE*` tables and the `SCRIPT_LOCATION` column.
- `run#TenantQuery` returns each file's `rows` (every row) in place of `previewRows` (the first 20). Contract stays `8`;
  only the result description changed.
- Config transfer and version packs carry a script as its text, never its file location.
- **Deploy order:** backend first, then app `v4.8.5`. App 4.8.5 against a 3.9.2 backend draws header-only result
  tables.

## Upgrade data

- One record: the `SCRIPT_BODY_NULLABLE` registry row (`data/MigrationRegistrySeedData.xml`, seq 320). It ships
  disabled.
- **Migration, required.** Saving any insight fails until it runs, because `SCRIPT_BODY` is still NOT NULL. Saved
  insights and schedules keep running. Steps:
  1. Dry run: `darpan-admin --target prod migrations run SCRIPT_BODY_NULLABLE --dry-run`. It must print
     `ALTER TABLE USER_SCRIPT MODIFY SCRIPT_BODY VARCHAR(4095) NULL`.
  2. `migrations enable SCRIPT_BODY_NULLABLE`.
  3. `migrations run SCRIPT_BODY_NULLABLE`.
- Previous current file archived at `data/releases/3.9.2/upgrade-data.xml`.

## Verification

- moqui-jexl, on a standalone Moqui host with a fresh database: 72/72 across the touched specs, including
  UserScriptBodyFileTests 7/7.
- darpan, in an isolated clone:

  | Suite | Result |
  | --- | --- |
  | TenantQueryFacadeSmokeTests | 26/26 |
  | ConfigTransferSmokeTests | 84/84 |
  | TenantConfigRestoreSmokeTests | 9/9 |
  | QueryMigrationSmokeTests | 6/6 |
  | AcknowledgementNoteMigrationTests | 2/2 |
  | XmlStaticReferenceGuardTest | 2/2 |
  | DisableAuthzRatchetTest | 3/3 |
  | StaticSeamResetGuardTests | 5/5 |
  | MigrationRegistrySmokeTests | 4/4 |

- darpan-agent: ProposeQueryTests 9/9, AgentOrchestratorTests 60/60.
- UI: csv.spec 26 and InsightPage.spec 48 pass; the `src/__tests__` guards, type-check, eslint and stylelint pass.
- Not run:
  - `ScriptBodyNullableMoquiMysqlTests`: local MySQL is broken (Homebrew mysqld is missing a dylib) and Docker's
    engine answered 500.
  - UAT: the RDS instance has been stopped by the spend limit since 2026-12-09 17:10 IST.
  - The full suites.
- The MySQL proof is prod's own dry run, which prints the statement before anything runs. The ALTER path is shared
  with AGENT_TURN_CONVERSATION_NULLABLE, which ran on prod in 3.6.0.

## Deferred items

- After the roll and the migration: save Gorjana's "NetSuite report for HotWax" (DAR-BE-458 pack), with no schedule,
  and preview it.
- When UAT is back: the UAT dry run, then the MySQL test on the `darpan-mysql84-test` container.

## Rollback or fallback notes

- Redeploy the `v3.9.2` image (`prod-v3.9.2-202612101141-1fb75be`) with app `v4.8.4`.
- A script saved under 3.9.3 lives only in its file. The 3.9.2 code reads the empty column, so that insight reads as
  having no script until 3.9.3 is back. Don't roll back after saving scripts unless needed.
- The nullable column is harmless under 3.9.2.
