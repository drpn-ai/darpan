# Release Checklist For Darpan 3.6.4

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md` and Linear): DAR-BE-441, DAR-BE-442, DAR-BE-443, DAR-BE-444,
  DAR-BE-445, DAR-BE-446, DAR-BE-447, DAR-BE-449, DAR-ADMIN-019, DAR-DOCS-010 (seed text), DRP-182, DRP-187,
  DAR-REL-007.
- Open release issues: 0
- DAR-BE-443/444/445/447 are `active`/`backlog` for steps after the release (tenant config,
  first-morning checks, DAR-BE-447 (8)); their code is pushed and named for "the next release".
- Scope: darpan `main` at `ff981a4e` (DRP-187, added by Aditi 2026-12-03 "yes include it") + the release commit; darpan-hotwax `cb7121c` + 1.5.3; shopify-darpan `d961c96` +
  0.13.4; netsuite-darpan `bcd7865` + 0.9.2; darpan-agent `76cbc4b` + 0.5.5; darpan-docker-config `ab85e53` +
  `d921ac1` (DAR-OPS-027 UAT AllowOrigins, applied on UAT 2026-12-02) + the 3.6.4 pins. Aditi 2026-12-02: "go to prod
  with the release now", "Full release from main".
- Deferred items named on the backlog: DRP-186, DAR-BE-447 (8), DAR-BE-443's UAT R9 play-then-re-check.

## Release notes

- User-facing release notes drafted: `release-notes.md` "User-visible changes"; the public entry folds into the 3.6
  section of darpan-docs `releases/updates.mdx` (relabelled `v3.6.4`).
- Operator-visible changes reviewed: `release-notes.md` "Operator-visible changes"; darpan-developers
  `self-host/upgrade-notes.mdx` "v3.6.4".
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes, `technical-changelog.md`.
- Compare URLs captured: darpan `v3.6.3...v3.6.4`, darpan-hotwax `v1.5.2...v1.5.3`, shopify-darpan
  `v0.13.3...v0.13.4`, netsuite-darpan `v0.9.1...v0.9.2`, darpan-agent `v0.5.4...v0.5.5`, darpan-docker-config
  `v3.6.3...v3.6.4`.
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes; generated from `data/*.xml` against `v3.6.3`
  in a worktree (gotcha 3b), nothing hand-authored.
- Candidate diff reviewed: SecuritySeedData (EntityFilter `DARPAN_SCOPE_AUD_HAND_OFF`), SourceSystemConnectorSeedData
  (`SHOPIFY_RETURN_REFS`), SourceSystemConnectorSeedDataFields (5 `OMS_RETURNS_GQL` fields), AppContentSeedData (one
  text edit, `graphqlApiKeyExpireDays`; the rest seed marks). No migration. `AuditHandOff` and the new columns are
  created by the first boot.
- Main's root `data/upgrade-data.xml` carried DAR-BE-445/446 rows appended by hand after `v3.6.3`; the generated file
  carries them from their seed file, and replaces it.
- Final load path decided: the image's boot load of every darpan-seed file (`DARPAN_LOAD_UPGRADE_DATA=Y`, prod default).
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: `data/releases/3.6.3/upgrade-data.xml`, byte-identical to the
  `v3.6.3` root (cmp before generate; generate refused to overwrite it).

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes (darpan-docs 203a059 on bba8c58, darpan-developers
  a6ccc9e on 639bd85; `mint broken-links` and `mint validate` pass in both under Node 20).
- `verify_release_docs.py --version 3.6.4 --offline` (before tagging): release notes, GraphQL changelog, service catalog
  349/349, public OpenAPI 3.6.4, runtime stack and docs impact (16 references) pass; "published" passes once both docs
  repos are pushed after the tags.
- Docs repos pushed (Mintlify publishes from `main`): after the code tags.
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/rest/s1/graphql/sdl`) owed: yes. The SDL is
  unchanged at the cut (moqui-gql unchanged; prod SDL matches the snapshot, 2026-12-02 20:1x IST).

## Verification

- Backend checks complete: in the isolated `cp -c` clone `backend-worktrees/rel-3.6.4` at the release state, sibling
  jars rebuilt (darpan-hotwax, shopify-darpan, netsuite-darpan, darpan-agent, database-darpan), `generateApiContract`
  (version plus the DAR-BE-444/449 fields main had not regenerated), then `test --rerun` over the gate and every class
  touched since the tags, results dated after the run began (20:08:33-20:26:22 IST): darpan 73 classes, 1,226 tests, 1
  failure (FacadeContractSnapshotTests: `notChecked` and `afterAuditId` missing from the snapshot, added with
  `CONTRACT_SNAPSHOT_UPDATE=true`, diff two lines; re-run 20:26:59 with ApiContractGeneratorTests: 12 tests, 0
  failures); shopify-darpan 4 classes, 111 tests; netsuite-darpan 2 classes, 63 tests; darpan-hotwax 5 classes, 96
  tests; 0 failures, 0 errors, 0 skipped. `release_preflight.py validate` exit 0. DRP-187 (`ff981a4e`) fast-forwarded
  into the clone 2026-12-03 under the release changes (Groovy and tests only: no seed, contract or upgrade-data
  change), then `test --rerun` 10:40:46-10:41:56 IST: TenantQueryFacadeSmokeTests 15, QuerySourcesSmokeTests 19,
  FacadeContractSnapshotTests 1, ApiContractGeneratorTests 11, StaticSeamResetGuardTests 5, XmlStaticReferenceGuardTest
  2, DisableAuthzRatchetTest 3; 56 tests, 0 failures.
- `verify_release_pins.py --version 3.6.4 --offline` exit 0 before the tags; the online run after the tags are pushed.
- UI checks complete: not part of this release.
- Unverified items called out: DAR-BE-443's UAT R9 play-then-re-check; DRP-187 is proven by tests inside an open
  transaction, not yet on a runtime with upstream `rpc.xml` (prod is the first): the Gorjana query's preview on prod
  checks it.

## Approval

- Release owner sign-off: Aditi 2026-12-02 ("go to prod with the release now", "Full release from main").
- Cut/tag blocked until this checklist is fully complete: yes.
