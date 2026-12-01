# Release Checklist For Darpan 3.6.3

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md` and Linear): DAR-BE-430, DAR-BE-435, DAR-BE-438, DAR-BE-439, DAR-BE-440,
  DAR-BE-161, DAR-DOCS-009, DAR-DOCS-010, DRP-173, DRP-174, DAR-REL-007.
- Open release issues: 0
- Two red tests on `main` found at the cut and fixed in the release: RpcMethodFenceTests canary
  (83531c75, DAR-BE-435 follow-up) and CliMethodAllowlist placement of `publish#ProductKnowledge` (6cac4f38, DAR-BE-161
  follow-up).
- Scope: darpan `main` at `94bcf512` + 83531c75 + 6cac4f38 + the release commit; shopify-darpan `23d4163` + 0.13.3;
  darpan-agent `9daf4e9` + 0.5.4; moqui-gql `b48da46` + 1.1.4; darpan-docker-config `f914033` + the 3.6.3 pins. Aditi
  2026-12-01: "Release 3.6.3", "Ship everything on main", "Check for a window and deploy".
- Deferred items named on the backlog: darpan-ui API keys section and its docs (DAR-DOCS-010 UI, Documentation session
  after the deploy); GORJANA q100307 read by change re-enable (DAR-BE-430); DRP-179.

## Release notes

- User-facing release notes drafted: `release-notes.md` "User-visible changes"; the public entry folds into the 3.6
  section of darpan-docs `releases/updates.mdx` (relabelled `v3.6.3`).
- Operator-visible changes reviewed: `release-notes.md` "Operator-visible changes"; darpan-developers
  `self-host/upgrade-notes.mdx` "To 3.6.3".
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes, `technical-changelog.md`.
- Compare URLs captured: darpan `v3.6.2...v3.6.3`, shopify-darpan `v0.13.2...v0.13.3`, darpan-agent `v0.5.3...v0.5.4`,
  moqui-gql `v1.1.3...v1.1.4`, darpan-docker-config `v3.6.2...v3.6.3`.
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes; generated from `data/*.xml` against `v3.6.2`,
  nothing hand-authored.
- Candidate diff reviewed: 1 file (AppContentSeedData), 2,469 `AppContentEntry` rows; the content change is 36 lines (the
  API key mascot entries, the audit-finding-passes-when anchor, `api-key-copy` on the Copy entry); the rest is the seed
  mark. No migration. KnowledgeEntry.audience (nullable) and ProductKnowledgeEntry are created by the first boot.
- Final load path decided: the image's boot load of every darpan-seed file (`DARPAN_LOAD_UPGRADE_DATA=Y`, prod default).
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: `data/releases/3.6.2/upgrade-data.xml`, byte-identical to the
  `v3.6.2` root (cmp before generate).

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes.
- `verify_release_docs.py --version 3.6.3` exit status (before tagging): every content check passes (release notes,
  GraphQL pages against the local stack, GraphQL changelog, service catalog 349/349, public OpenAPI 3.6.3, runtime stack,
  docs impact 16 references); "published" passes once darpan-docs 5fcac34 and darpan-developers 570db0d are pushed after
  the tags.
- Docs repos pushed (Mintlify publishes from `main`): after the code tags.
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/rest/s1/graphql/sdl`) owed: yes, after the
  roll (the Documentation session also runs `generate_graphql_reference.py --check`).

## Verification

- Backend checks complete: in an isolated `cp -c` clone at the release state, the sibling jars rebuilt
  (shopify-darpan, moqui-gql, darpan-agent), `generateApiContract` (differs from `94bcf512` only in `info.version`), then
  `test --rerun` over the gate classes, every result file dated after the run started (17:30:53-17:38:19 IST):
  darpan 44 classes, 648 tests, 0 failures, 0 errors, 0 skipped (contract and snapshot, CLI allowlist, RPC fence,
  tenant filter, disable-authz and other ratchets, AppContent rules, migration registry, XmlStaticReferenceGuardTest on a
  fresh shopify-darpan jar, DuplicateKeySum/Split, AuditDefaultMorning, AuditAutomation, AuditRunUpdate, AuditMornings,
  AuditSharedReadSupport, AuditReportAssembler, AutomationExecutionSupport, AutomationExecutionService,
  GqlApiKeyManagement, Knowledge*, AgentReadFacade, RecordConditions, Peak*); shopify-darpan 4 classes, 75 tests
  (ShopifyIdChunkSearchCap, ShopifyExtractScriptCharacterization, ShopifyProtectedFieldGuard,
  ShopifySourceCatalogAndQueryBuilder), 0 failures.
- `verify_release_pins.py --version 3.6.3 --offline` exit 0 before the tags; the online run after the tags are pushed.
- UI checks complete: not part of this release.
- Unverified items called out: the image build on CodeBuild compiles the 4.0.1 framework (GitHub CI ran out of memory
  there; CodeBuild is ARM LARGE); live proof is the first morning after the roll.

## Approval

- Release owner sign-off: Aditi 2026-12-01 ("Release 3.6.3", "Ship everything on main", "Check for a window and deploy").
- Cut/tag blocked until this checklist is fully complete: yes.
