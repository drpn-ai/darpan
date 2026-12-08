# Release Checklist For Darpan 3.7.1

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-BE-458, DAR-BE-459, DAR-UI-181, DAR-BE-457, DAR-BE-444 (a), DAR-UI-179, DAR-UI-180; Linear DRP-202 to DRP-205 (test-only) and DRP-208
- Open release issues: 0
- Scope changes recorded on the backlog items: yes, DAR-BE-458's progress notes (built, pushed, CI green, UAT smoke)
- Deferred items named and marked on the backlog: DAR-OPS-034 (six darpan commits and darpan-admin-ui 4d570d2, held by Aditi), the windy snowman (darpan-ui e0ef404, local only, held by Aditi), DAR-BE-418's stale switch (`KeepArtifacts.ACCEPT_UNIDENTIFIED = false`, owed since 3.6.2; a code change UAT has not run, so the next release)

## Release notes

- User-facing release notes drafted: yes
- Operator-visible changes reviewed: yes
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes
- Compare URLs captured: yes (darpan v3.7.0...v3.7.1, darpan-hotwax v1.6.0...v1.6.1, shopify-darpan v0.14.0...v0.14.1, darpan-agent v0.6.0...v0.6.1, darpan-ui v4.6.1...v4.6.2)
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes (EmailCopySeedData, TwoFactorSeedData, QuerySeedData, SourceSystemConnectorSeedDataFields)
- Candidate diff reviewed: yes, 27 of 27 kept (`upgrade-data-review.md`)
- Final load path decided: loaded on boot (`data/upgrade-data.xml`); darpan-hotwax's destination row by the same boot's seed load
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: yes, `data/releases/3.7.0/upgrade-data.xml` unchanged

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes
- `verify_release_docs.py` exit status (before tagging): 0 against UAT's SDL (uat-aws runs the release commits)
- Docs repos pushed (Mintlify publishes from `main`): committed (darpan-docs 51ad1c2, darpan-developers 40ca27b); push on Aditi's go
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes, after the prod deploy

## Verification

- Backend checks complete: darpan release gate 39 classes, 489 tests, 0 failures (--rerun); darpan-hotwax 9 classes / 125 tests, shopify-darpan 5 / 66, darpan-agent 1 / 7, all 0 failures
- UI checks complete: darpan-ui 35ec28f is the commit app-uat runs; the 4.6.2 commit changes only the two version keys
- Live/deployed smoke coverage noted: UAT backend uat-main-202612081004-d018c04 (deploy.sh exit 0, healthy, no skipped boot files); app-uat 35ec28f; auditReport + gorjana report query previewed on UAT (1,298 findings, 8 statements, 589k units, under 1 s)
- Unverified items called out: the webhook POST to HotWax's OMS was not sent from UAT (live write to a client system); the new-device email not triggered on UAT; app-uat not looked at in a browser this cut

## Approval

- Release owner sign-off: owed (Aditi)
- Cut/tag blocked until this checklist is fully complete: yes
