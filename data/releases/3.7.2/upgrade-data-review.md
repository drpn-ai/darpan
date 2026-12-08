# Upgrade Data Review For Darpan 3.7.2

## Scope

- Backend compare range: `v3.7.1..HEAD`
- Data directory reviewed: `data`
- Generic source data files are the source of truth for release upgrade data.
- This report lists candidate seed/config records that were added or modified in generic source data files between the compared refs.
- Do not author records directly in `upgrade-data.xml`; add or update the appropriate `runtime/component/darpan/data/*.xml` file and regenerate.

## Candidate records

- No added or modified seed records were detected between the compared refs.
- If the release still needs operator data loading, explain the reason and required path here.

## Recommended operator review

- Confirm every candidate record truly needs to be loaded for the target environment.
- Keep final upgrade records reflected in the appropriate generic source data file, such as a type, security, mapping, job, or system-message seed file.
- Prefer keeping changes in the existing domain seed file unless the release needs a distinct generic setup bundle.
- State the final operator action in `release-notes.md` and `release-checklist.md`.

## Decision

- No candidates: `data/upgrade-data.xml` and `data/releases/3.7.2/upgrade-data.xml` are empty. DAR-BE-460 is code only.
- Previous current file archived: `data/releases/3.7.1/upgrade-data.xml`, byte-identical to the `v3.7.1` root.
- No migration.
