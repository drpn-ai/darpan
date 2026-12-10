# Release Checklist For Darpan 3.9.4

## Backlog prework

- Included items: DAR-BE-467 (`roadmap/BACKLOG.md`); Linear DRP-236
- Open release issues: 0
- Scope changes recorded on the backlog items: none
- Deferred items named and marked: UAT test of both items (UAT paused by its spend limit); prod
  `feedback.chat.webhookUrl` (DAR-BE-361, UAT first)

## Release notes

- User-facing release notes drafted: yes
- Operator-visible changes reviewed: yes
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes
- Compare URLs captured: yes (ranges in `technical-changelog.md`)
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes (`AuditSeedData.xml`)
- Candidate diff reviewed: yes (1 record: the `process_PendingFeedback_hourly` ServiceJob)
- Final load path decided: the boot's upgrade-data load; no migration
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: yes (`data/releases/3.9.3/upgrade-data.xml`, byte-identical)

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes
- `verify_release_docs.py --offline` exit status (before tagging): every content check passes; the two "published"
  checks pass once the docs commits are pushed with the tags. Mintlify `broken-links` and `validate` pass in both
  repos under Node 20.
- Docs repos pushed (Mintlify publishes from `main`): with the tags
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes

## Verification

- Backend checks complete (fresh result XML, `--rerun`, isolated clone of darpan-backend at origin/main + the release
  edits):

  | Suite | Result |
  | --- | --- |
  | AuditFindingsVerifyPlanTests | 7/7 |
  | FeedbackSupportTests | 16/16 |
  | FeedbackAdminServicesSmokeTests | 4/4 |
  | ApiContractGeneratorTests | 11/11 |
  | FacadeContractSnapshotTests | 1/1 |
  | XmlStaticReferenceGuardTest | 2/2 |
  | StaticSeamResetGuardTests | 5/5 |
  | DisableAuthzRatchetTest | 3/3 |
  | darpan-agent FeedbackTriageWriterTests | 9/9 |
  | darpan-agent AgentConfigAdminSmokeTests | 16/16 |

  - Full suites not run.
- UI checks: none (no app change).
- Live/deployed smoke coverage noted:
  - Gorjana R1 December "Re-check all": each run's NetSuite read finishes; open findings move to the 3-day causes.
  - A feedback note on an agent-on tenant gets the agent's read (`darpan-admin feedback`).
- Unverified items called out: no UAT step (UAT paused by the spend limit); the re-check batching is untested against
  live NetSuite until prod.

## Approval

- Release owner sign-off: Aditi 2026-12-10 ("cut a hot fix with everything else pushed recently and deploy to prod",
  then "yes" to cutting after the 3.9.3 roll with UAT skipped)
- Cut/tag blocked until this checklist is fully complete: yes
