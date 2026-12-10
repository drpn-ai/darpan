# Upgrade Data Review For Darpan 3.9.3

## Scope

- Backend compare range: `v3.9.2..HEAD`
- Data directory reviewed: `data`
- Generic source data files are the source of truth for release upgrade data.
- This report lists candidate seed/config records that were added or modified in generic source data files between the compared refs.
- Do not author records directly in `upgrade-data.xml`; add or update the appropriate `runtime/component/darpan/data/*.xml` file and regenerate.

## Candidate records

### Added in `data/MigrationRegistrySeedData.xml`

- Record: `darpan.migration.DarpanMigration|migrationId=SCRIPT_BODY_NULLABLE`
- Element: `darpan.migration.DarpanMigration`

```xml
<darpan.migration.DarpanMigration migrationId="SCRIPT_BODY_NULLABLE" componentName="darpan" serviceName="migration.MigrationServices.migrate#ScriptBodyNullable" sequenceNum="320" supportsDryRun="Y" enabled="N" description="Let a saved script have no text in its row (DAR-BE-466: an insight's script lives in its own file, every                 save a version, with no 4,095-character cap): UserScript.scriptBody becomes nullable. Schema only, no row                 changes. Idempotent: a nullable column is left alone. Until it runs, saving an insight fails; saved insights still                 run. Ships disabled (a seed load keeps it so): load the release, dry-run it, then enable and run it."/>
```

## Recommended operator review

- Confirm every candidate record truly needs to be loaded for the target environment.
- Keep final upgrade records reflected in the appropriate generic source data file, such as a type, security, mapping, job, or system-message seed file.
- Prefer keeping changes in the existing domain seed file unless the release needs a distinct generic setup bundle.
- State the final operator action in `release-notes.md` and `release-checklist.md`.
