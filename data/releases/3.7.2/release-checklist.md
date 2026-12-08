# Release Checklist For Darpan 3.7.2

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-BE-460, DAR-REL-007 (next-release list).
- Open release issues: none.
- Scope changes recorded on the backlog items: DAR-BE-460 progress 2026-12-08.
- Deferred items named and marked on the backlog: DAR-BE-418 stale switch (unchanged).

## Release notes

- User-facing release notes drafted: yes, `release-notes.md`.
- Operator-visible changes reviewed: yes (one peak-period read per empty-morning request).
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes.
- Compare URLs captured: ranges in `technical-changelog.md`.
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: none needed (no darpan seed changed).
- Candidate diff reviewed: yes, `upgrade-data-review.md` (no candidates).
- Final load path decided: nothing to load.
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: `data/releases/3.7.1/upgrade-data.xml`, byte-identical to the `v3.7.1` root.

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes.
- `verify_release_docs.py` exit status (before tagging): see Verification.
- Docs repos pushed (Mintlify publishes from `main`): with the tags.
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes, after the prod roll.

## Verification

- Backend checks complete: focused tests (`AuditHeldMorningTests`, `AuditDefaultMorningTests`, `AuditMorningsSmokeTests`,
  `StaticSeamResetGuardTests`), all passed.
- UI checks complete: not applicable (no UI change).
- Live/deployed smoke coverage noted: UAT `uat-main-202612081124-e864bca` healthy, no regression; prod read after the roll.
- Unverified items called out: the held case on a live server (UAT has no held audit); proven on prod after the roll.

## Approval

- Release owner sign-off: Aditi 2026-12-08 17:43 IST "yes" (cut 3.7.2 and deploy to prod).
- Cut/tag blocked until this checklist is fully complete: yes.
