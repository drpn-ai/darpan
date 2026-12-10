# Release Checklist For Darpan 3.9.3

## Backlog prework

- Included backlog item IDs (`roadmap/BACKLOG.md`): DAR-BE-466, DAR-UI-188; Linear DRP-235
- Open release issues: 0
- Scope changes recorded on the backlog items: yes (no second migration; the file is written after the row's store)
- Deferred items named and marked on the backlog: the UAT dry run and the MySQL test (UAT stopped by the spend limit);
  Gorjana's HotWax report save after the migration

## Release notes

- User-facing release notes drafted: yes
- Operator-visible changes reviewed: yes
- Release notes link or path: `release-notes.md`

## Technical changelog

- Technical changelog curated from compare ranges, not copied from raw commit log: yes
- Compare URLs captured: yes
- Technical changelog link or path: `technical-changelog.md`

## Upgrade data

- Generic source data file updated for every release upgrade record: yes (`MigrationRegistrySeedData.xml`)
- Candidate diff reviewed: yes (1 record: SCRIPT_BODY_NULLABLE, ships disabled)
- Final load path decided: the boot's upgrade-data load, then `darpan-admin migrations` dry run, enable, run
- Current upgrade data file link or path: `runtime/component/darpan/data/upgrade-data.xml`
- Previous upgrade data archived under prior tag folder: yes (`data/releases/3.9.2/upgrade-data.xml`)

## Documentation

- Every shipped item has a docs decision in `docs-impact.md`: yes
- `verify_release_docs.py` exit status (before tagging): run offline after the docs pushes (no GraphQL change); prod
  re-check after deploy
- Docs repos pushed (Mintlify publishes from `main`): with the tags
- Post-deploy GraphQL re-check against prod (`--sdl-url https://api.drpn.ai/...`) owed: yes

## Verification

- Backend checks complete (fresh result XML; release tree: ApiContractGeneratorTests 11/11, FacadeContractSnapshotTests 1/1):
  - moqui-jexl on a standalone host with a fresh database: 72/72 touched specs.
  - darpan:

    | Suite | Result |
    | --- | --- |
    | TenantQueryFacadeSmokeTests | 26/26 |
    | ConfigTransferSmokeTests | 84/84 |
    | TenantConfigRestoreSmokeTests | 9/9 |
    | QueryMigrationSmokeTests | 6/6 |
    | AcknowledgementNoteMigrationTests | 2/2 |
    | XmlStaticReferenceGuardTest | 2/2 |
    | DisableAuthzRatchetTest | 3/3 |
    | StaticSeamResetGuardTests | 5/5 |
    | MigrationRegistrySmokeTests | 4/4 |

  - darpan-agent: ProposeQueryTests 9/9, AgentOrchestratorTests 60/60.
  - Full suites not run.
- UI checks complete: csv.spec 26/26, InsightPage.spec 48/48, `src/__tests__` guards, type-check, eslint, stylelint.
- Live/deployed smoke coverage noted:
  - Prod migration dry run prints the MySQL statement before anything runs.
  - Then save the 5,897-character Gorjana report.
  - Then play an insight and download its CSV.
- Unverified items called out: ScriptBodyNullableMoquiMysqlTests (no local MySQL); no UAT step (RDS stopped by the
  spend limit); no browser look before prod.

## Approval

- Release owner sign-off: Aditi 2026-12-10 ("yes, build both", "skip and cut")
- Cut/tag blocked until this checklist is fully complete: yes
