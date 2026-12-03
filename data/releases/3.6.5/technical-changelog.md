# Technical Changelog For Darpan 3.6.5

Release date: `2026-12-03`

## Versioning decision

- Patch on 3.6, backend and app. Three methods added (352, contract stays `7`: a version names a released contract,
  and additions do not break it); output fields added; one new table and two new nullable columns, created by the first
  boot; no migration. The framework and moqui-runtime are unchanged since 3.6.4. No component has code past its 3.6.4
  tag.

## Source ranges

- darpan `v3.6.4...v3.6.5` (`a7e3e1c0` + the release commit)
- darpan-ui `v4.5.5...v4.5.6` (`b1fb029` + the release commit)
- darpan-docker-config `v3.6.4...v3.6.5` (`DARPAN_REF` only)
- Not re-cut: darpan-hotwax, shopify-darpan, netsuite-darpan, darpan-agent, moqui-gql, moqui-jexl (no commits);
  database-darpan `15b3e1b`, moqui-rules `b4949a8` (licence file only).

## Backend

### Run email (DAR-BE-451)

- 6c2b1942: `ReconciliationAutomation.runEmailAddresses`; `RunEmailSupport` (recipients, `sendRun`) sends a finished
  automation run's chat-card lines (`RunNotificationVoice`) through `PasswordResetSupport.sendEmail` with template
  `DARPAN_RECON_RUN` (`RunEmailSeedData.xml`, six `EmailCopyBlock` rows), beside the chat card in
  `AutomationRunNotifier`; a quiet day sends its one line; disabled accounts are dropped at send; never throws.
  `set#AutomationRunEmail` (tenant admin) stores the addresses; `get#Automation` answers `runEmail {to, canEdit}`.
- 4b3af429: an automation an audit's checks run through (`AuditSchedule.auditOfAutomation`) sends no run email
  (`reason: AUDIT`) and `set#AutomationRunEmail` refuses it, naming the audit. e1317f39: mascot seed and the
  `AppContentRulesTests` sample for the run-email pattern.

### Run record acknowledgement (DAR-BE-450)

- cb195ce1: entity `RunRecordAcknowledgement` (PK tenant + savedRunId + recordKey; note, acknowledgedBy/Stamp,
  remindDate, lastChanged*), `ArtifactGroupMember` `DARPAN_APP` and EntityFilter `DARPAN_SCOPE_RUN_RECORD_ACK`. XML
  facade services `acknowledge#RunRecord` and `delete#RunRecordAcknowledgement` pin the tenant beside the filter.
  `get#GeneratedOutputDifferences` takes `state` (open|acknowledged|all) and answers `stateCounts`, `remindDays` and
  each row's `acknowledged` + `acknowledgement`. c9710845: both methods on `CliMethodAllowlist`.

### Query schedules (DAR-BE-452)

- 8a7d602d: `UserScriptDeployment.afterAutomationId`; `QueryAfterRun` fires such a schedule once per automation run
  that ends complete (a no-data run counts; failed or cancelled do not). `save#TenantQuerySchedule` takes
  `afterAutomationId`; an update that sends none of `dailyAt`, `cronExpression`, `afterAuditId`, `afterAutomationId`
  keeps the stored trigger (Save no longer wipes an after-audit schedule). `TransferSpecs` leaves `afterAutomationId`
  out.

### Mascot seed

- 4b165e18, 2740e2d2 (DAR-UI-172), a7e3e1c0 (DAR-BE-452 / DRP-188): `AppContentSeedData.xml` regenerated from the
  darpan-ui bundle; byte-identical to what darpan-ui 4.5.6 generates.

## UI (darpan-ui 4.5.6)

- DAR-UI-172 (3bd15b1, a87ddbf, 6833318): run page layout D, the run as one check of its audit, open / acknowledged /
  all; no conclusion question for now.
- DAR-UI-173 (b457c45): role-gated actions disabled with `data-needs`, never removed; `AppActionLink`; guard
  `roleGatedActionsAreDisabled.spec.ts`.
- DAR-BE-451 (3b0b2e5, b1fb029): the automation page's Run email cell and popup; "Set by audit X" for an audit's
  automation; `isEmailAddress` shared in `lib/utils/strings.ts`.
- DAR-BE-452 (08e26cc): the schedule popup sends exactly one trigger: daily at a time, after an audit, after a run
  automation.
- DRP-188 (4d001f3): Preview send shows each file's header and first five rows (`QueryFilePreview`).
- DAR-UI-171 (36b1fa0): the audit page passes its date to `get#AuditFindingsByOrder`.
- Release commit: version 4.5.6, contract synced from darpan 3.6.5.

## Data and configuration changes

- Upgrade data generated against `v3.6.4`: `DARPAN_RECON_RUN` template + six copy blocks, the
  `RunRecordAcknowledgement` artifact-group member and EntityFilter, mascot entries and seed marks. No migration.

## Validation and rollout notes

- Gate: `release-checklist.md` "Verification". Order: backend roll, then the app (the run page's state filter needs
  DAR-BE-450).

## References and compare links

- https://github.com/drpn-ai/darpan/compare/v3.6.4...v3.6.5
- https://github.com/drpn-ai/darpan-ui/compare/v4.5.5...v4.5.6
- https://github.com/drpn-ai/darpan-docker-config/compare/v3.6.4...v3.6.5
