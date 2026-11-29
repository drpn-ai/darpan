# Release Checklist For Darpan 3.6.0

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-OPS-029 (the sweep), DAR-BE-424, DAR-ADMIN-017, DAR-BE-408, DAR-REL-007.
- Open release issues: 0
- The sweep is green (Coordinator, 2026-11-29 12:20 IST); runbook C11 (ae544047) and C12 (47787cf, 73df8a1, edd1d77) met.
  The pack is regenerated on the cut commit.
- Scope changes recorded on the backlog items: D38 (versions, deploy order, RETIRED_SEED_ROWS) in `_coordinator.md`.
- Deferred items named and marked on the backlog: DAR-BE-422 (OC154), DAR-UI-168 (D34).

## Release notes

- User-facing release notes drafted: `release-notes.md` "User-visible changes"; the public entry is darpan-docs
  `releases/updates.mdx` (patch in the scratchpad).
- Operator-visible changes reviewed: `release-notes.md` "Operator-visible changes" (Darpan team only; no cost or call counts in
  client text, D21).
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes, `technical-changelog.md`.
- Compare URLs captured: darpan `v3.5.9...v3.6.0`, darpan-ui `v4.4.20...v4.5.0`.
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes; the pack is generated from `data/*.xml`, nothing
  hand-authored.
- Candidate diff reviewed: 7 darpan-seed files with added or changed rows; 4 more (AuditSeedData, AutomationSeedData,
  JudgeSeedData, OpsNoticeSeedData) lost rows or comments only, which a seed load cannot express (RETIRED_SEED_ROWS).
- Final load path decided: the image's boot load of every darpan-seed file (entrypoint `DARPAN_LOAD_UPGRADE_DATA` default Y).
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: `data/releases/3.5.9/upgrade-data.xml`, byte-identical to the `v3.5.9`
  root (checked with cmp at draft).

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes, per area (the sweep is too large for one row per OC).
- `verify_release_docs.py` exit status (before tagging): every check passes against the release commit's local SDL (57 GraphQL
  pages current, snapshot unchanged, catalog 338/338, public OpenAPI 3.6.0, docs impact 12 pages) except "published", which
  passes once the two docs commits are pushed.
- Docs repos pushed (Mintlify publishes from `main`): at the final GO (darpan-docs 3a00f937, darpan-developers 63bdb03c).
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/rest/s1/graphql/sdl`) owed: yes, after the prod roll.

## Verification

- Backend checks complete: runbook C13 in an isolated clone at the release commit, `--rerun`, tasks executed: 15 classes, 71 tests
  green (ApiContractGeneratorTests after `generateApiContract`, whose output differs from 485e7dc9 only in the version line;
  FacadeContractSnapshotTests unchanged; CliMethodAllowlistTests; TenantOwnedEntityFilterContractTests after RecordIdIndexDrop
  left PENDING_NEXT_PACK; DisableAuthzRatchetTest, SourceSystemConstantDuplicationRatchetTest, TenantPinBesidePrimaryKeyGuardTest;
  AppContentRulesTests; MigrationRegistry/Prereq/Supervisor/Status; AutomationEntityContractTests and the two automation ratchets).
  darpan-hotwax suite separately at its release commit: 49 classes, 509 tests green.
- UI checks complete: runbook C14, `npm run check` at the 4.5.0 commit in a clean detached worktree: lint, type-check, 245 files,
  2,997 tests passed (1 skipped: mascotSeedFresh's no-checkout twin); `mascotSeedFresh` in the shared checkout passed.
- Live/deployed smoke coverage noted: runbook §6 browser checks on UAT, then each target.
- Unverified items called out: the NetSuite guide was written from the 4.5.0 Vue templates, not seen in a browser; the product
  pages listed as owed in `docs-impact.md` follow the cut; `verify_release_pins.py` passed offline, its remote checks run once
  the tags are pushed.

## Approval

- Release owner sign-off: Aditi, D38 (2026-11-29 09:58 IST): versions, UAT then prod when green, SM after one clean prod morning.
- Cut/tag blocked until this checklist is fully complete: yes; `verify_release_pins.py --version 3.6.0` must exit 0 before the
  docker-config tag.
