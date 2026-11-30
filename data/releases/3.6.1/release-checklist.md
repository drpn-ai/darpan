# Release Checklist For Darpan 3.6.1

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-BE-399, DAR-BE-400, DAR-BE-402, DAR-BE-404, DAR-BE-409, DAR-BE-413,
  DAR-BE-414 (414a), DAR-BE-417, DAR-BE-418, DAR-BE-419, DAR-BE-420, DAR-UI-165, DAR-UI-166, DAR-UI-167, DAR-OPS-030,
  DAR-REL-007.
- Open release issues: 0
- Scope: everything on `main` since 3.6.0 at the floors (Coordinator 10:36, Aditi 10:27). PR #14 / DRP-150 stays out.
- Deferred items named on the backlog: the DAR-BE-418 stale switch (release after 3.6.1, DAR-REL-007 box); DAR-BE-419's
  DataSourceDefinition contract decision.

## Release notes

- User-facing release notes drafted: `release-notes.md` "User-visible changes", from the unticked release-note boxes on
  DAR-REL-007; the public entry folds into the 3.6 section of darpan-docs `releases/updates.mdx` (Session 025).
- Operator-visible changes reviewed: `release-notes.md` "Operator-visible changes" (Darpan team only; no cost, read counts
  or alerts-room changes in client text, D21).
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes, `technical-changelog.md`.
- Compare URLs captured: darpan `v3.6.0...v3.6.1`, darpan-ui `v4.5.0...v4.5.1`.
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes; generated from `data/*.xml`, nothing hand-authored.
- Candidate diff reviewed: 2 darpan-seed files (AppContentSeedData, MigrationRegistrySeedData); 2,438 records; FK order by hand.
- Final load path decided: the image's boot load of every darpan-seed file (entrypoint `DARPAN_LOAD_UPGRADE_DATA` default Y).
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: `data/releases/3.6.0/upgrade-data.xml`, byte-identical to the `v3.6.0`
  root (cmp before generate).

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes, one row per shipped item (Session 025).
- `verify_release_docs.py --version 3.6.1` exit status (before tagging): 7 of 9 checks pass against Session 026's 3.6.1
  floor stack (SDL identical to the release commit's: it touches no entity, service or GraphQL file); the two "published"
  checks pass once Session 025's docs commits are pushed (Coordinator's GO).
- Docs repos pushed (Mintlify publishes from `main`): Session 025, after the code tags.
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/rest/s1/graphql/sdl`) owed: yes, after the prod roll.

## Verification

- Backend checks complete: in an isolated `cp -c` clone at the release state, `generateApiContract` (output differs from
  `e7066dcf` only in `info.version`), then `--rerun`, tasks executed, result files dated after the run started: 20 classes,
  87 tests green: ApiContractGeneratorTests 11, FacadeContractSnapshotTests 1, CliMethodAllowlistTests 8,
  TenantOwnedEntityFilterContractTests 6, DisableAuthzRatchetTest 3, SourceSystemConstantDuplicationRatchetTest 1,
  TenantPinBesidePrimaryKeyGuardTest 3, AppContentRulesTests 11, MigrationRegistry/Prereq/Supervisor/Status 4/4/4/2,
  AutomationEntityContractTests 10, AutomationSilentCatchRatchetTests 1, LegacyCanReadOrdersRatchetTest 2,
  ScheduleJobDefaultsSmokeTests 7 (data-file scan on the regenerated pack, gotcha 17), XmlStaticReferenceGuardTest 2 (after
  compiling the five sibling components; the clone's stale shopify 0.12.0 jar had failed it), StaticSeamResetGuardTests 5,
  MoquiJexl/MoquiRules seed mirrors 1/1.
- CI green at every release head: darpan e7066dcf (Darpan Backend CI, Security Gate); darpan-hotwax, database-darpan,
  netsuite-darpan, shopify-darpan, darpan-agent, moqui-gql, moqui-rules (Component tests, Secret scan).
- UI checks complete: darpan-ui CI and Security Gate green at `54df695`; the 4.5.1 commit changes only the version keys.
  Full `npm run check` not run (focused-tests rule).
- Component suites not re-run: their release commits change one `component.xml` line; CI ran each suite at its head.
- Live/deployed smoke coverage noted: Session 026's browser pass on the floor stack; prod-owed browser checks on the items.
- Unverified items called out: `verify_release_pins.py` passed offline; its remote checks run in `push-and-tag.sh` after the
  tags are pushed.

## Approval

- Release owner sign-off: Aditi 2026-11-30 10:27 IST ("release last night's work on a hotfix"; name 3.6.1).
- Cut/tag blocked until this checklist is fully complete: yes; `verify_release_pins.py --version 3.6.1` must exit 0 before the
  docker-config tag.
