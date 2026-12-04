# Upgrade Data Review For Darpan 3.6.10

## Scope

- Backend compare range: `v3.6.8..HEAD`
- Data directory reviewed: `data`
- Generic source data files are the source of truth for release upgrade data.
- This report lists candidate seed/config records that were added or modified in generic source data files between the compared refs.
- Do not author records directly in `upgrade-data.xml`; add or update the appropriate `runtime/component/darpan/data/*.xml` file and regenerate.

## Candidate records

### Added in `data/MigrationRegistrySeedData.xml`

- Record: `darpan.migration.DarpanMigration|migrationId=STRAY_PERIOD_FINDINGS`
- Element: `darpan.migration.DarpanMigration`

```xml
<darpan.migration.DarpanMigration migrationId="STRAY_PERIOD_FINDINGS" componentName="darpan" serviceName="migration.MigrationServices.migrate#StrayPeriodFindings" sequenceNum="280" supportsDryRun="Y" enabled="N" description="Delete the later-period copies of findings that a past-period re-check wrote on 3.6.3 or older                 (DAR-BE-443: a verify recorded under the period of the morning it fired in; gorjana R13 F-217112 is November's                 F-130294 re-checked on 2026-12-02). A copy is an open finding whose same check, statement and record has an                 open finding in an earlier period (a fixed twin keeps it), and that a complete morning of its own period, reported after it was last seen,                 did not see again: out of its period's reads, it can never close and raises FINDINGS_CANNOT_CLOSE each morning.                 Its records, conditions, events and acknowledgement go with it; the earlier finding, which owns the record,                 stays. The dry run lists each copy with its twin: read it on UAT, prod and SM first. Idempotent. Ships disabled                 (a seed load keeps it so): dry-run it, then enable and run it on Aditi's go."/>
```

## Recommended operator review

- Confirm every candidate record truly needs to be loaded for the target environment.
- Keep final upgrade records reflected in the appropriate generic source data file, such as a type, security, mapping, job, or system-message seed file.
- Prefer keeping changes in the existing domain seed file unless the release needs a distinct generic setup bundle.
- State the final operator action in `release-notes.md` and `release-checklist.md`.

## Final operator action (3.6.10)


- The record is the `STRAY_PERIOD_FINDINGS` registry row, shipped `enabled="N"`; the deploy boot's `loadDarpanUpgradeData`
  (types=darpan-seed) loads it, and every later boot writes `enabled="N"` back.
- darpan-hotwax 1.5.5's (carried from 3.6.9) changed data definitions (OMS_ORDER_ITEMS_GQL_V1, OMS_ORDERS_GQL_V1, OMS_RETURNS_GQL_V1) are
  in-place edits of existing `type="darpan-seed"` rows; the same boot load rewrites them. Before the prod roll, prod's
  three rows are checked against darpan-hotwax v1.5.4's seed (a prod edit would be overwritten).
- After the deploy: enable the migration (its dry run refuses a disabled row), dry run, real run only on Aditi's go and
  only if the list is GORJANA F-217112 alone, then disable it again.
