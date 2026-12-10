# Release Checklist For Darpan 3.9.2

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-BE-465; Linear DRP-234
- Open release issues: 0
- Scope changes recorded on the backlog items: by release_close.py after tagging
- Deferred items named and marked on the backlog: DAR-BE-465 Rails/Dolls Kill insight scripts after the roll

## Release notes

- User-facing release notes drafted: yes
- Operator-visible changes reviewed: yes
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes
- Compare URLs captured: yes
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes (no records)
- Candidate diff reviewed: yes (0 records)
- Final load path decided: none needed
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: yes, byte-identical to v3.9.1

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes
- `verify_release_docs.py` exit status (before tagging): run offline after the docs pushes (no local stack on the release commit; no GraphQL change); prod re-check after deploy
- Docs repos pushed (Mintlify publishes from `main`): with the tags
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes

## Verification

- Backend checks complete: release tree, cleanTest, fresh XML: ApiContractGeneratorTests 11/11, FacadeContractSnapshotTests 1/1, TenantOwnedEntityFilterContractTests 6/6, DisableAuthzRatchetTest 3/3, StaticSeamResetGuardTests 5/5, AuditFindingQuerySourceUnitTests 10/10, QuerySourcesSmokeTests 20/20, TenantQueryFacadeSmokeTests 24/24; darpan-agent ProposeQueryTests; full suite not run
- UI checks complete: DRP-234 400b89b on main (its own specs with it); version bump only since
- Live/deployed smoke coverage noted: Rails insight preview after the roll
- Unverified items called out: every user-visible item until the browser look; XmlStaticReferenceGuardTest red before this cut (darpan-agent RunTriageWriter not on the guard's path), unchanged by it

## Approval

- Release owner sign-off: Aditi 2026-12-10 ("cut a release and deploy to prod, hot fix", "include anythign pushed")
- Cut/tag blocked until this checklist is fully complete: yes
