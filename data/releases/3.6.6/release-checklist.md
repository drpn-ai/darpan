# Release Checklist For Darpan 3.6.6

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-BE-453, DAR-UI-174, DAR-REL-007 (next-release list).
- Open release issues: none.
- Scope changes recorded on the backlog items: DAR-BE-453 progress 2026-12-03.
- Deferred items named and marked on the backlog: DAR-BE-418 stale switch (unchanged).

## Release notes

- User-facing release notes drafted: yes, `release-notes.md`.
- Operator-visible changes reviewed: yes (HotWax read cost, kept copies, drafts).
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes.
- Compare URLs captured: ranges in `technical-changelog.md`.
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: none needed (no darpan seed changed).
- Candidate diff reviewed: yes, `upgrade-data-review.md` (no candidates).
- Final load path decided: boot load (`DARPAN_LOAD_UPGRADE_DATA=Y`); the hotwax definition rows come from its darpan-seed file.
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: `data/releases/3.6.5/upgrade-data.xml`, byte-identical to the `v3.6.5` root.

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes.
- `verify_release_docs.py` exit status (before tagging): see Verification.
- Docs repos pushed (Mintlify publishes from `main`): with the tags.
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes, after the prod roll.

## Verification

- Backend checks complete: release gate in the `cp -c` clone (26 darpan classes incl. contract snapshot, ratchets and
  guards; darpan-hotwax `darpan.hotwax.oms.*` + rolling-copy parity; shopify-darpan catalog, characterization and
  return refs; netsuite-darpan SuiteQL template and query facades).
- UI checks complete: `runRecordCard` spec, vue-tsc, eslint (27167c3).
- Live/deployed smoke coverage noted: UAT runs after the deploy (release notes, Verification).
- Unverified items called out: the NetSuite query columns are tenant data, applied after the deploy.

## Approval

- Release owner sign-off: Aditi 2026-12-03 17:06 "cut the release and deploy it", 17:07 "deploy prod once verified".
- Cut/tag blocked until this checklist is fully complete: yes.
