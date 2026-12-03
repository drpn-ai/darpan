# Release Checklist For Darpan 3.6.8

- Backlog: DAR-BE-453 and DAR-UI-172 (19:11 IST notes); DAR-BE-447 (9) from session darpan-master-8b.
- Release notes, changelog, docs impact: this folder.
- Upgrade data: none (generated against v3.6.7, empty); 3.6.7 archive byte-identical to its tag.
- Docs: darpan-docs updates + roadmap, darpan-developers upgrade notes + public OpenAPI; `verify_release_docs.py` before the tag; post-deploy SDL re-check owed.
- Verification: red-green tests above; facts suites (OrderBasicFacts, OrderLinesRecordFacts, PaymentStatusRecordFacts,
  ShopifyReturnRecordFacts, OmsReturnSourceRecordFacts); `verify_release_pins.py --version 3.6.8`. No UAT step (Aditi
  19:21 "roll direct to prod when done"): browser look on prod at a run page and at Play. DAR-BE-447 (9) tests above.
- Sign-off: Aditi 19:12 IST "yes" (cut 4.5.11 and 3.6.8); 19:21 "roll direct to prod when done".
