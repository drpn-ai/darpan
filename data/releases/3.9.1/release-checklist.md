# Release Checklist For Darpan 3.9.1

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-BE-463; Linear DRP-232, DRP-233
- Open release issues: 0
- Scope changes recorded on the backlog items: by release_close.py after tagging
- Deferred items named and marked on the backlog: DAR-BE-463 Gorjana schedule on Aditi's yes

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
- Previous upgrade data archived under prior tag folder: yes, byte-identical to v3.9.0

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes
- `verify_release_docs.py` exit status (before tagging): run before the docs pushes; prod re-check after deploy
- Docs repos pushed (Mintlify publishes from `main`): with the tags
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes

## Verification

- Backend checks complete: focused gates on the release tree; full suite not run
- UI checks complete: main CI green on 93c03f9; version bump only since
- Live/deployed smoke coverage noted: browser look after the roll
- Unverified items called out: every user-visible item until the browser look

## Approval

- Release owner sign-off: Aditi 2026-12-10 ("cut a hotfix and push it to prod")
- Cut/tag blocked until this checklist is fully complete: yes
