# Technical Changelog For Darpan 3.9.5

This file is the engineer-facing companion to the user release notes. Keep it curated and diffable.

## Versioning decision

- Hotfix on 3.9.4 (Aditi 2026-12-11). One optional parameter added (`save#AuditSettings` `recheckEndedPeriods`);
  `check_contract_compat.py` passes, contract stays 8 (358 methods).

## Source ranges

- Backend: darpan `v3.9.4..HEAD` (`5086c5e5`, `bc784572`, `e0399850`).
- UI: none.

## Backend

### Added
- darpan e0399850 (DAR-BE-476): `Audit.recheckEndedPeriods` / `recheckPeriodsBack`.
  - `AuditAutomationSupport.resolveWindows`: on a morning (no replay), `endedPeriodWindows` appends one keyed verify
    window (`auditVerifyKeys`) per batch of the automation's checks' open findings in periods before the morning's,
    the most recent `periodsBack` or all, batched by `AuditFindingsVerifySupport.plan` (100 orders); each window ends
    the day after the period's latest report day. Errors are logged and skip the windows.
  - `namingWindow`: the run is named after the last non-verify window (`AutomationExecutionSupport`).
  - `AuditSettingsSupport.save/settings` and `save#AuditSettings` take and return `recheckEndedPeriods`
    `{active, periodsBack}` (1 to 120, blank for all).

### Fixed
- darpan bc784572 (DAR-BE-474): `AuditFindingDocument` saves list evidence as `IF1, IF2`, an empty list as no value,
  and fills stored `[...]` values the same way.

## UI

- None (app stays v4.8.7).

## Data and configuration

- No seed records; two `Audit` columns by add-missing. No migration.

## Validation and rollout notes

- Focused suites in `release-checklist.md`. Deploy the backend only; check live runs before the roll.

## References

- darpan `v3.9.4...v3.9.5` on github.com/drpn-ai.
- Backlog DAR-BE-476, DAR-BE-474, DAR-CLIENT-017.
