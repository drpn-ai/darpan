# Technical Changelog For Darpan 3.9.4

This file is the engineer-facing companion to the user release notes. Keep it curated and diffable.

## Versioning decision

- Hotfix on 3.9.3 (Aditi 2026-12-10). No facade method or parameter change; contract stays 8.
- darpan-agent moves to 0.8.2 (new writer service and role).

## Source ranges

- Backend: darpan `v3.9.3..HEAD`; darpan-agent `v0.8.1..v0.8.2`; moqui-rules `v0.2.2..main` (licence only, not re-cut).
- UI: none.

## Backend

### Changed
- darpan 1d3b4ab3 (DRP-236): `AuditFindingsVerifySupport.MAX_ORDERS_A_RUN = 100`; `verify()` plans runs of at most 100
  first keys (orders), one second apart, an order's lines together. A verify reads by key with no date window, so
  NetSuite matched ~490 ids against its whole history and timed out at 180s (runs 104903, 104905); 43 ids answered in
  4.6s (104904). The morning re-check keeps its window and `AuditRecheckSupport.MAX_KEYS` (1,000).

### Added
- darpan 445ddf36 (DAR-BE-467): a saved feedback note is handed async to darpan-agent `triage#Feedback`
  (`FeedbackAgentSupport`); the note is claimed by a locked read; the agent's read is kept on the note.
  - `audit.FeedbackAgentServices.process#PendingFeedback` and ServiceJob `process_PendingFeedback_hourly`.
  - `AuditFindingFeedback` columns for the agent's read; `FeedbackAdminServices` lists them.
- darpan-agent 6cc4468 (DAR-BE-467): `FeedbackTriageWriter`, one structured request (role FEEDBACK_TRIAGE, prompt
  `feedback-triage`, no tools); a change-asking note becomes one BrainChangeTicket.

## UI

- None (app stays v4.8.5).

## Data and configuration

- One ServiceJob record (`AuditSeedData.xml`): `process_PendingFeedback_hourly`. `AuditFindingFeedback` columns by add-missing. No migration.

## Validation and rollout notes

- Focused suites in `release-checklist.md`. Deploy the backend only; check live runs before the roll.

## References

- darpan `v3.9.3...v3.9.4`, darpan-agent `v0.8.1...v0.8.2` on github.com/drpn-ai.
- Linear DRP-236; backlog DAR-BE-467.
