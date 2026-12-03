# Release Checklist For Darpan 3.6.5

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md` and Linear): DAR-BE-450, DAR-BE-451, DAR-BE-452, DAR-UI-171,
  DAR-UI-172, DAR-UI-173, DRP-188, DAR-REL-007.
- Open release issues: 0
- Scope: darpan `main` at `a7e3e1c0` + the release commit; darpan-ui `main` at `b1fb029` + 4.5.6; darpan-docker-config
  `76b3a4f` + the 3.6.5 pin. Aditi 2026-12-03 15:00 IST: "set up new release and deploy".
- Deferred items named on the backlog: the DAR-BE-418 stale switch (DAR-REL-007 box: the flip fails 22 tests in 7
  classes, so it needs its own change); the run page's conclusion question (DAR-UI-172).

## Release notes

- User-facing release notes drafted: `release-notes.md` "User-visible changes"; the public entry folds into the 3.6
  section of darpan-docs `releases/updates.mdx` (relabelled `v3.6.5`).
- Operator-visible changes reviewed: `release-notes.md` "Operator-visible changes"; darpan-developers
  `self-host/upgrade-notes.mdx` "v3.6.5".
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes, `technical-changelog.md`.
- Compare URLs captured: darpan `v3.6.4...v3.6.5`, darpan-ui `v4.5.5...v4.5.6`, darpan-docker-config
  `v3.6.4...v3.6.5`.
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes; generated from `data/*.xml` against `v3.6.4`
  in the isolated clone, nothing hand-authored.
- Candidate diff reviewed: RunEmailSeedData (`DARPAN_RECON_RUN` template, six `EmailCopyBlock` rows), SecuritySeedData
  (`RunRecordAcknowledgement` artifact-group member, EntityFilter `DARPAN_SCOPE_RUN_RECORD_ACK`), AppContentSeedData
  (run email, run page and Queries page entries; the rest seed marks). No migration. The new table and columns are
  created by the first boot. The seed is byte-identical to what darpan-ui 4.5.6 generates.
- Final load path decided: the image's boot load of every darpan-seed file (`DARPAN_LOAD_UPGRADE_DATA=Y`, prod default).
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: `data/releases/3.6.4/upgrade-data.xml`, byte-identical to the
  `v3.6.4` root (cmp before generate; untouched by generate).

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes (see that file; darpan-docs and darpan-developers
  commits named in the DAR-REL-007 note).
- `verify_release_docs.py --version 3.6.5`: run before tagging; "published" passes once both docs repos are pushed.
- Docs repos pushed (Mintlify publishes from `main`): with the code tags.
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/rest/s1/graphql/sdl`) owed: yes.

## Verification

- Backend checks complete: in the isolated `cp -c` clone `backend-worktrees/rel-3.6.5` at the release state
  (components at `origin/main`, `generateApiContract` at 3.6.5, the pack regenerated), `test --rerun` over 38 classes
  (the 3.6.4 gate's ratchets, contract and data-file scan tests, plus every class touched since `v3.6.4`), results
  dated after the run began (15:02-15:11 IST): 772 tests, 1 failure (TenantOwnedEntityFilterContractTests:
  `DARPAN_SCOPE_RUN_RECORD_ACK` shipped, so it leaves `PENDING_NEXT_PACK`, the test's own release step); re-run
  15:12: 6 tests, 0 failures. FacadeContractSnapshotTests and ApiContractGeneratorTests green with no snapshot change.
- `verify_release_pins.py --version 3.6.5 --offline` exit 0 before the tags; the online run after the tags are pushed.
- UI checks complete: darpan-ui 4.5.6 worktree: `vue-tsc` clean, `eslint . --max-warnings=0` clean, contract specs
  4 files / 39 tests, mascot seed spec 22 tests and seed byte-identical to the backend's. Full `npm run check` not run
  (focused-tests rule).
- darpan-cli: bundled method list synced by `agent/scripts/sync-allowlist.ts` (183 methods); agent tests 134/134.
- Live/deployed smoke coverage noted: `release-notes.md` "Verification".
- Unverified items called out: the full darpan suite and full UI check were not run; the run email's real delivery is
  first seen on prod.

## Approval

- Release owner sign-off: Aditi 2026-12-03 15:00 IST ("set up new release and deploy").
- Cut/tag blocked until this checklist is fully complete: yes.
