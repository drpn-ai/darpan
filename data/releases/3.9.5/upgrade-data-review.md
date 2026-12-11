# Upgrade Data Review For Darpan 3.9.5

## Scope

- Backend compare range: `v3.9.4..HEAD`
- Data directory reviewed: `data`
- Generic source data files are the source of truth for release upgrade data.
- This report lists candidate seed/config records that were added or modified in generic source data files between the compared refs.
- Do not author records directly in `upgrade-data.xml`; add or update the appropriate `runtime/component/darpan/data/*.xml` file and regenerate.

## Candidate records

- No added or modified seed records were detected between the compared refs.
- None needed: DAR-BE-476 adds two `Audit` columns (`recheckEndedPeriods`, `recheckPeriodsBack`), created by Moqui's add-missing at boot, off by default. DAR-BE-474 changes code only. No migration.

## Recommended operator review

- Confirm every candidate record truly needs to be loaded for the target environment.
- Keep final upgrade records reflected in the appropriate generic source data file, such as a type, security, mapping, job, or system-message seed file.
- Prefer keeping changes in the existing domain seed file unless the release needs a distinct generic setup bundle.
- State the final operator action in `release-notes.md` and `release-checklist.md`.
