# Technical Changelog For Darpan 3.9.2

This file is the engineer-facing companion to the user release notes. Keep it curated and diffable.

## Versioning decision

- Patch (hotfix on 3.9.1, Aditi 2026-12-10). Additive read-source fields; no facade method or parameter change; contract
  stays 8.

## Source ranges

- Backend: `v3.9.1..HEAD`; darpan-agent `v0.8.0..HEAD`
- UI: `v4.8.1..HEAD`

## Backend

### Added
- 7ed4ea79 DAR-BE-465: insights read every finding whole: codes (findingId, statementCode, checkCode, category,
  conclusionCode, diagnosis), records (every AuditFindingRecord with all its stored data) and finding (the finding page's
  document, AuditFindingDocument.assembleFinding), the last two read lazily, only for rows a where keeps.
- darpan-agent 54e120a DAR-BE-465: the query-author prompt names the new fields.

### Changed
- AuditFindingQuerySource: RECORD_FIELDS adds `records`; DOCUMENT_FIELD `finding` has its own lazy loader in FindingRow.

### Fixed
- None.

### Security
- None: records read with an explicit tenant condition (unchanged); the finding document reads through
  TenantScopedFinder as get#AuditFinding does; the read runs inside QuerySourceScope as before.

## UI

### Fixed
- 400b89b DRP-234: switching tenant drops the link's old ?tenantId from the address, so the page's next click or a reload
  no longer switches back.

### Security
- None.

## Data and configuration

- Generic source data files under `runtime/component/darpan/data/*.xml` are the source of truth for seeded data.
- No seed, job, column or config change.

## Validation and rollout notes

- Backend and app 4.8.2 in either order.
- https://github.com/drpn-ai/darpan/compare/v3.9.1...v3.9.2
- https://github.com/drpn-ai/darpan-agent/compare/v0.8.0...v0.8.1
- https://github.com/drpn-ai/darpan-ui/compare/v4.8.1...v4.8.2

## References

- Keep a Changelog: https://keepachangelog.com/en/1.1.0/
- Semantic Versioning: https://semver.org/
