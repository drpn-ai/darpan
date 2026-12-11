# Release Checklist For Darpan 3.9.5

## Backlog prework

- Included items: DAR-BE-476, DAR-BE-474 (`roadmap/BACKLOG.md`); for DAR-CLIENT-017 (Malbon outstanding list)
- Open release issues: 0
- Scope changes recorded on the backlog items: DAR-BE-476 adds the facade contract snapshot line it missed (CI red on
  e0399850 otherwise)
- Deferred items named and marked: UAT test (UAT backend answers 502); an app control for the setting; MALBON
  `recheckEndedPeriods` on after deploy

## Release notes

- User-facing release notes drafted: yes
- Operator-visible changes reviewed: yes
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes
- Compare URLs captured: yes (ranges in `technical-changelog.md`)
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: n/a, no records
- Candidate diff reviewed: yes (no added or modified seed records in `v3.9.4..HEAD`)
- Final load path decided: none; the boot's add-missing creates the two `Audit` columns; no migration
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml` (empty)
- Previous upgrade data archived under prior tag folder: yes (`data/releases/3.9.4/upgrade-data.xml`, byte-identical)

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes
- `verify_release_docs.py --offline` exit status (before tagging): see the release's backlog note; the "published"
  checks pass once the docs commits are pushed with the tags. Mintlify `broken-links` and `validate` pass in both
  repos under Node 20. `check_service_catalog.py`: 358 of 358.
- Docs repos pushed (Mintlify publishes from `main`): with the tags
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes

## Verification

- Backend checks complete (fresh result XML, `--rerun`, isolated clone backend-worktrees/be-476 at origin/main
  e0399850 + the snapshot fix + the release edits):

  | Suite | Result |
  | --- | --- |
  | AuditEndedPeriodRecheckTests | 8/8 |
  | AuditSettingsSmokeTests | 25/25 |
  | AuditAutomationSmokeTests | 59/59 |
  | AuditFixActionTests | 5/5 |
  | ApiContractGeneratorTests | 11/11 |
  | FacadeContractSnapshotTests | 1/1 (after the snapshot fix; 0/1 before) |
  | XmlStaticReferenceGuardTest | 2/2 |
  | 20 guard, ratchet and contract suites (DisableAuthzRatchetTest, StaticSeamResetGuardTests, AutomationSilentCatchRatchetTests, CliMethodAllowlistTests, ...) | 77/77 |

  - `check_contract_compat.py` v3.9.4 → 3.9.5: compatible, 358 methods, contract 8.
  - `verify_release_pins.py --version 3.9.5 --offline`: exit 0.
  - Full suites not run. Main CI also fails the job-count tests (`ScheduleAdminServicesSmokeTests`), test-only and
    unpushed in another session (be-jobcount 08bc8fe7); not in this cut.
    Superseded (2026-12-11, 3.10.0 cut): darpan `fa5d113d` carries the job-count fix (and the changeMark one); do not
    push be-jobcount 08bc8fe7.
- UI checks: none (no app change).
- Live/deployed smoke coverage noted: after deploy, `get#AuditSettings` on MALBON month-close returns
  `recheckEndedPeriods`; the next morning's Month close run shows the ended-period windows.
- Unverified items called out: no UAT run; the re-check has not run against live NetSuite/HotWax.

## Approval

- Release owner sign-off: Aditi 2026-12-11 11:22 IST "release and deploy as a hotfix"
- Cut/tag blocked until this checklist is fully complete: yes
