# Darpan 3.6.5 Release Notes

Release date: `2026-12-03`

## Scope note

Release `3.6.5` is a patch on 3.6, backend and app. Aditi 2026-12-03 15:00 IST: "set up new release and deploy". It
carries every commit on darpan `main` since `v3.6.4` and every darpan-ui commit since `v4.5.5`: an automation's runs
emailed to the people its tenant admin picks (DAR-BE-451), the run page as one check of its audit with records that
can be acknowledged (DAR-UI-172, DAR-BE-450), actions a role can't take shown disabled instead of hidden
(DAR-UI-173), query schedules that run after a run automation or an audit from the Queries page (DAR-BE-452), the
send preview's first rows (DRP-188) and the audit page's finding groups following its date (DAR-UI-171).

Deferred: the DAR-BE-418 stale switch (`KeepArtifacts.ACCEPT_UNIDENTIFIED = false`): flipping it fails 22 tests in 7
classes whose fixtures write a Keep summary with no extract identity, so it needs its own change before a cut.

## Repo targets

- Backend repo: `drpn-ai/darpan` `main`, tag `v3.6.5`.
- UI repo: `drpn-ai/darpan-ui` `main`, tag `v4.5.6`.
- Not re-cut: `darpan-hotwax` (`v1.5.3`), `shopify-darpan` (`v0.13.4`), `netsuite-darpan` (`v0.9.2`), `darpan-agent`
  (`v0.5.5`), `moqui-gql` (`v1.1.4`), `moqui-jexl` (`v0.2.2`): no commits since their tags. `database-darpan`
  (`v0.4.3`) and `moqui-rules` (`v0.2.2`): one commit each since the tag, the Apache-2.0 licence file only.
  Framework `master` and moqui-runtime unchanged since 3.6.4.
- `drpn-ai/darpan-docker-config` `v3.6.5`: `docker/prod/Dockerfile` moves `DARPAN_REF` to `v3.6.5`.
- darpan-cli: the bundled method list is synced from the 3.6.5 allowlist (183 methods); it ships with the next CLI
  publish, after the roll.

## User-visible changes

- An automation's page has a Run email: a tenant admin picks who gets each finished run by email, in the words its chat
  card carries. A quiet day sends its one line. A run played by hand emails nobody. An automation an audit's checks run
  through shows "Set by audit X": its audit sends one email per audit run, never one per check.
- The run page reads as one check of its audit: the run's records in groups, each record with its evidence, and
  open / acknowledged / all. Acknowledging a record (with a note and a remind day) keeps it acknowledged on the saved
  run's next runs until its remind day.
- An action your role can't take is shown disabled, with what it needs, instead of disappearing.
- A query's schedule can run daily at a time, after an audit, or after a run automation (once each time its run ends
  complete; a run that found no data counts). Saving a schedule without changing when it runs keeps its trigger.
- A schedule's Preview send shows each file's header and first five rows.
- The audit page's finding groups follow the page's date, so a past day's groups add up to its header.

## Operator-visible changes

- New table `RunRecordAcknowledgement` (tenant-scoped, EntityFilter `DARPAN_SCOPE_RUN_RECORD_ACK`, artifact group
  `DARPAN_APP`) and new nullable columns `ReconciliationAutomation.runEmailAddresses` and
  `UserScriptDeployment.afterAutomationId`. All are created by the first boot. No migration.
- New email template `DARPAN_RECON_RUN` with six copy blocks (editable on the admin Emails page).
- New methods: `acknowledge#RunRecord`, `delete#RunRecordAcknowledgement`, `set#AutomationRunEmail` (tenant admin;
  refused for an automation an audit's checks run through). `get#Automation` answers `runEmail {to, canEdit}`.
  `get#GeneratedOutputDifferences` takes `state` and answers `stateCounts`, `remindDays` and each row's
  acknowledgement. `save#TenantQuerySchedule` takes `afterAutomationId`; an update that sends no trigger keeps the
  stored one. A config transfer leaves `afterAutomationId` out.
- API contract stays at `7`: 352 methods, three new, fields added as above. All three are on the CLI allowlist.

## Rollback or fallback notes

- Redeploy the `v3.6.4` image (`darpan-docker-config` `v3.6.4`) and the app `v4.5.5`. No migration runs, so nothing
  to undo: the new table and columns stay and are ignored. On 3.6.4 no run email is sent, acknowledgements are not
  read, and an after-run query schedule never fires. App 4.5.6 on a 3.6.4 backend shows every record as open.

## Upgrade data

- Generated from the generic seed files against `v3.6.4`. Nothing hand-authored.
- Current upgrade file: `runtime/component/darpan/data/upgrade-data.xml`. It holds the `DARPAN_RECON_RUN` template and
  its six copy blocks, the `RunRecordAcknowledgement` artifact-group member and EntityFilter, and the mascot entries
  for the new controls (run email, the run page, the Queries page) with the regenerated seed marks of the other
  `AppContentEntry`/`AppRoute`/`AppRouteAnchor` rows.
- Release-pack mirror: `upgrade-data.xml`. Candidate review: `upgrade-data-review.md`.
- Previous current file: `data/releases/3.6.4/upgrade-data.xml`, byte-identical to the `v3.6.4` root, kept as is.
- Load path: the image's boot load of every darpan-seed file (`DARPAN_LOAD_UPGRADE_DATA=Y`, the prod default).

## Verification

- Release gate in an isolated clone at the release state: see `release-checklist.md` "Verification".
- `verify_release_pins.py --version 3.6.5` before the docker-config tag.
- After the deploy: the run email on a non-audit automation (recipients set, the next run's email arrives); a record
  acknowledged on a prod run stays acknowledged after a rerun; the Gorjana query 100051 schedule popup opens on
  "After an audit: Month close" and an email-only save keeps it; the run page and disabled actions as a view-only
  member.

## Deferred items

- DAR-BE-418 stale switch (see the scope note).
- The run page's conclusion question (Aditi 2026-12-03 "dont add the conclusion question to the page for now").
