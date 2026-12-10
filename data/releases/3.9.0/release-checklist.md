# Release Checklist For Darpan 3.9.0

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-UI-184, 185, 186, 182; DAR-BE-035, 177, 311, 312, 461, 462; DAR-REL-007; DAR-OPS-029; DRP-222, 230, 231
- Open release issues: 0
- Scope changes recorded on the backlog items: by release_close.py after tagging
- Deferred items named and marked on the backlog: DAR-BE-311 slices 2/4/5, DAR-BE-312 slices 2-4, DAR-BE-308 T2-T4, DAR-BE-177 later slices; CLI release for e065a4f0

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
- Candidate diff reviewed: yes (2,702 records by entity; 1 migration row enabled N)
- Final load path decided: loaded on boot (darpan-seed upgrade file)
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: yes, byte-identical to v3.8.0

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes
- `verify_release_docs.py` exit status (before tagging): run offline against the docs commits before the pushes (SDL from printSdl, identical); prod re-check after deploy
- Docs repos pushed (Mintlify publishes from `main`): with the tags (Aditi 2026-12-10 "cut and push to prod directly")
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes

## Verification

- Backend checks complete: focused gates on the release tree (see release-notes Verification); full suite not run
- UI checks complete: main CI green on e62f041; version bump only since
- Live/deployed smoke coverage noted: none before prod (UAT DB stopped; Aditi: straight to prod)
- Unverified items called out: every user-visible item is unverified live; browser look after the roll

## Approval

- Release owner sign-off: Aditi 2026-12-10 ("cut and push to prod directly"; minor per her 15:44 message)
- Cut/tag blocked until this checklist is fully complete: yes
