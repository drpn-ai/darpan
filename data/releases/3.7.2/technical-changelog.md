# Technical Changelog For Darpan 3.7.2

## Versioning decision

- Patch on 3.7: one read behaviour fixed, no contract, table, data or migration change (contract stays `7`).

## Source ranges

- darpan `v3.7.1...v3.7.2` (eb8cf9e5 + the release commit)
- darpan-docker-config `v3.7.1...v3.7.2` (the `DARPAN_REF` pin)

## Backend

### Added

- `AuditReportGraph.heldMorning(automations, now, startOf)` (pure): of the active automations whose due fire is held
  (next fire due by now, its start after now), the report day of the latest last-started fire, in each automation's zone.
  Test: `AuditHeldMorningTests`.

### Changed

- None.

### Fixed

- `AuditReportGraph.latestMorning`: when the audit is scheduled and the default morning has no `AuditCheckRun`, it
  moves back to `heldMorning` of the audit's automations (`AuditSettingsSupport.automationsOfAudit`), whose start is
  `AutomationPeakGate.peakNextRun(...).effectiveNextStart`, the same start the scheduler and the automation page use.
  Test: `AuditMorningsSmokeTests.aBlankDateShowsTheMorningAPeakHeldRunFilesUnder` (allowance loader swapped, reset in
  `@AfterAll`). (DAR-BE-460)

## UI

- None.

## Data and configuration

- No upgrade data, seed, setting or migration.

## Validation and rollout notes

- See `release-notes.md` (Verification). Roll after checking live prod runs.

## References

- Backlog: DAR-BE-460, DAR-BE-458 (the `auditReport` source it fixes), DAR-REL-007.
