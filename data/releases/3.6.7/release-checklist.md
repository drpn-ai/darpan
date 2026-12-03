# Release Checklist For Darpan 3.6.7

- Backlog: DAR-BE-453 (18:16 IST note: the UAT finding and the fix).
- Release notes, changelog, docs impact: this folder.
- Upgrade data: none (generated against v3.6.6, empty); 3.6.6 archive byte-identical to its tag.
- Docs: darpan-docs updates + roadmap, darpan-developers upgrade notes + public OpenAPI; `verify_release_docs.py` before the tag; post-deploy SDL re-check owed.
- Verification: red-green test above; guards XmlStaticReferenceGuardTest, DisableAuthzRatchetTest, StaticSeamResetGuardTests,
  TenantOwnedEntityFilterContractTests, AutomationSilentCatchRatchetTests, NothingLeftUncheckedGuardTests,
  RunConclusionSupportTests, FacadeContractSnapshotTests, SavedRunsFacadeSmokeTests, RunSideOptionsSmokeTests.
  `verify_release_pins.py --version 3.6.7`. UAT: RS_100562 for Dec 2 to a result.
- Sign-off: Aditi 18:17 IST "go ahead with 3.6.7"; prod on "deploy prod once verified" (17:07).
