# Technical Changelog For Darpan 3.7.1

## Versioning decision

- Patch on 3.7.0: additive features and fixes, one new entity, one new facade method (`list#TenantMembers`) and one new
  parameter (`save#TenantQuerySchedule.webhook`); contract stays `7` (355 methods); no migration.

## Source ranges

- darpan `v3.7.0...v3.7.1`; darpan-hotwax `v1.6.0...v1.6.1`; shopify-darpan `v0.14.0...v0.14.1`; darpan-agent
  `v0.6.0...v0.6.1`; darpan-ui `v4.6.1...v4.6.2`.
- darpan-docker-config `v3.7.0...v3.7.1` (d018c04 DAR-OPS-032 web front ends on S3 + CloudFront, web stacks and
  web-deploy.sh only; the v3.7.1 pin commit). Framework and runtime unchanged.

## Backend

### Added
- DAR-BE-458 (c35bc183, darpan-hotwax faef30e): `query.QueryHostServices.deliver#QueryWebhook`
  (`QueryDelivery.webhook`) posts a scheduled query's data as JSON to an `HTTP_POST` DataSourceDefinition: its
  urlTemplate starts with a connection field, so the sign-in only reaches that connection's host; the connection is one
  of the tenant's own live configs, named by its config type's id key; an optional stamp writes queryId, queryRunId,
  scheduleId or sentAt at a dotted path; a non-2xx answer fails the delivery with a 300-character excerpt, the sign-in's
  values masked; 10 MB cap; one DataExportLog row (SCRIPT_WEBHOOK) per post. `DataDefinedExtract` refuses to read a
  destination. darpan-hotwax seeds `OMS_NETSUITE_RECON_REPORT_POST_V1` (`{baseUrl}/rest/s1/netsuite/reconciliationReports`).
- DAR-BE-458: `read#AuditReportSource` (`AuditReportQuerySource`), query source `auditReport`: parts `run`,
  `statements` (category, fix, checks with `settledThru` = window end less the input's `allowanceDays`) and `findings`
  (open of any period plus fixed that morning; records, history, cause, priority, filled fix), read in chunks of 200,
  as of moqui-jexl's `runDate`.
- DAR-BE-459 (9909ec6c, 25ee4a6b; darpan-agent 99b8c4f): `darpan.auth.KnownDevice`; a completed sign-in with a device
  token this person has not used in 365 days sends `DARPAN_NEW_DEVICE_SIGN_IN` (the first device is recorded silently);
  `approve#CliLogin` sends `DARPAN_CLI_SIGN_IN` every time. Writes run in their own transaction and mail is async, so
  neither can fail a sign-in. EmailFrame facts table; an EmailSmile slot per email (darpan-agent Haiku briefs).
- DAR-UI-181 (34028bb0): `facade.SettingsFacadeServices.list#TenantMembers` (active tenant's current, enabled members with
  a valid address, no Darpan admins; tenant admins only).
- DAR-BE-457 (f0c4f60c, darpan-hotwax 9fcf851, shopify-darpan ab42205 + a0a600d): connector fields OMS_GQL
  `completedLineIds` and SHOPIFY `closedLineIds`; shopify-darpan writes `closedLineIds` only on orders whose lines were
  read.

### Changed
- DAR-UI-181: `save#TenantQuerySchedule` refuses an Email to or Cc entry that is not an email address (the mail service
  only checked that To was not blank); DAR-BE-458: it takes
  `webhook` (checked at save and every post; omitted keeps it, `{}` removes it); transfer maps the webhook's connection.
- DAR-BE-444 (a) (8ae8db51): FINDINGS_CANNOT_CLOSE counts only open findings whose lastSeenDate is before the period's
  previous complete morning, so one missed morning is not counted (gorjana R8, NetSuite lastmodifieddate).

### Fixed
- DRP-202..205 (6cca1a02): four red tests on main, test-only.

## UI

- DAR-UI-181 (35ec28f): Email to and Cc are pill fields that offer the tenant's members.
- DAR-BE-459 (d3c70ae): the app sends and keeps the device token on sign-in.
- DAR-UI-180 (a4b2d63): the audit page lists only record types with statements.
- DRP-208 (ec11f1f): fact strip cells wrap.
- DAR-UI-179 (7ca73c6): the winter village, 21 December to 20 March.

## Data and configuration

- `data/upgrade-data.xml`: 27 records (2 EmailTemplate, 20 EmailCopyBlock, 1 ScriptSource, 2 ArtifactGroupMember, 2
  SourceSystemConnectorField). darpan-hotwax `HotWaxDataSourceDefinitionsSeedData.xml` (darpan-seed): the destination
  row, loaded by the boot.

## Validation and rollout notes

- Gates as in `release-checklist.md`. Prod roll gates: live runs and the next hour's schedule empty; Aditi's yes.

## References

- https://github.com/drpn-ai/darpan/compare/v3.7.0...v3.7.1
- https://github.com/drpn-ai/darpan-hotwax/compare/v1.6.0...v1.6.1
- https://github.com/drpn-ai/shopify-darpan/compare/v0.14.0...v0.14.1
- https://github.com/drpn-ai/darpan-agent/compare/v0.6.0...v0.6.1
- https://github.com/drpn-ai/darpan-ui/compare/v4.6.1...v4.6.2
- https://github.com/drpn-ai/darpan-docker-config/compare/v3.7.0...v3.7.1
