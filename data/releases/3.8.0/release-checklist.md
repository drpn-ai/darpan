# Release Checklist For Darpan 3.8.0

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-BE-039, 083, 154, 181, 308, 309, 314, 349, 365, 381, 385, 401, 410, 415, 416, 418, 421, 427, 431, 447, 448; DAR-UI-174, 179, 182; DAR-OPS-022, 027, 034; DRP-177, 227, 228
- Open release issues: 0
- Scope changes recorded on the backlog items: by release_close.py after tagging (coordinator records the rest)
- Deferred items named and marked on the backlog: DAR-REL-007 SM-only and tenant-config boxes, unchanged

## Release notes

- User-facing release notes drafted: yes
- Operator-visible changes reviewed: yes
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes (commit list kept as the diffable record)
- Compare URLs captured: yes
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes (generated from data/*.xml)
- Candidate diff reviewed: yes (2,665 records by entity; 2 migration rows enabled N)
- Final load path decided: loaded on boot (darpan-seed upgrade file)
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: yes, byte-identical to v3.7.2

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes
- `verify_release_docs.py` exit status (before tagging): run --offline after the docs pushes (SDL comparison skipped: UAT DB stopped by the spend limit); SDL owed against prod
- Docs repos pushed (Mintlify publishes from `main`): on Aditi's yes, with the tags
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes, plus regenerating the GraphQL reference (Finding.hints)

## Verification

- Backend checks complete: focused (see release-notes Verification); full suite not run
- UI checks complete: helper runs before push (NetSuiteAuthWorkflowPage 11/11); web-deploy type-check + build green for app-uat
- Live/deployed smoke coverage noted: none (UAT DB stopped by the spend limit; Aditi chose to cut without the UAT look)
- Unverified items called out: every user-visible item is unverified live; prod checks after the roll

## Approval

- Release owner sign-off: Aditi (tag gate, in the release helper window)
- Cut/tag blocked until this checklist is fully complete: yes
