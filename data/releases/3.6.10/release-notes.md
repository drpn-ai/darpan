# Darpan 3.6.10 Release Notes

Release date: `2026-12-04`

## Scope note

Release `3.6.10` is 3.6.9 plus one fix, backend only (no app tag; the app stays `4.5.14`). Aditi 2026-12-04 16:36 IST,
relayed by the Coordinator session: "cut 3.6.9 after UAT is healthy"; DAR-BE-454 added to it the same afternoon. 17:16 IST:
"fix now, roll out 10 directly": 3.6.10 adds DAR-BE-454's drift-check fix (3607bcb8) on the 3.6.9 commit, and 3.6.9 is never
deployed on its own: prod moves 3.6.8 to 3.6.10 in one step, so this pack carries 3.6.9's notes whole. It
carries the fixes from Malbon's and RAILS' November re-checks (DRP-191, DRP-192, DRP-179), a quieter error email
(DRP-193), each order line's item type (DAR-BE-454) and a one-off cleanup of stray later-period audit findings
(DAR-BE-443). DAR-UI-176 (darpan + darpan-agent) is deferred to 3.6.10.

## Repo targets

- Backend repo: `drpn-ai/darpan` `main`, tag `v3.6.10` (on `v3.6.9` `a0d31b37`, which stays as published).
- `darpan-hotwax` `v1.5.5` (DAR-BE-454) and `shopify-darpan` `v0.13.6` (DRP-191, DAR-BE-454).
- Unchanged from 3.6.8: `netsuite-darpan` `v0.9.3`, `database-darpan` `v0.4.3`, `moqui-gql` `v1.1.4`,
  `darpan-agent` `v0.5.5`, `moqui-rules` `v0.2.2`, `moqui-jexl` `v0.2.2` (database-darpan and moqui-rules gained only a
  licence file since their tags).
- `drpn-ai/darpan-docker-config` `v3.6.10`: `docker/prod/Dockerfile` moves `DARPAN_REF` to `v3.6.10`; `v3.6.9` already moved
  `DARPAN_HOTWAX_REF` and `SHOPIFY_DARPAN_REF`; framework stays on the fork's master, now `22d07c4c` (DRP-190: Groovy compiler worker heap 2 GB,
  build only), with `docker/buildGradle.patch` regenerated for it (b6af62e).

## User-visible changes

- An automation whose run has an extract option (lines, exchange orders) no longer reads out of date right after a sync,
  and the agent can apply changes on its run again (DAR-BE-454 follow-up, 3607bcb8; Malbon automation 100459).
- An audit finding's order lines say what each item is: Digital good or Finished good from HotWax's product type, Gift
  card, Digital good or Physical good from Shopify's line flags (DAR-BE-454).
- An audit's Re-check all re-checks Shopify store-exchange findings by their order ids instead of failing with "cannot
  read by key" (DRP-191, Malbon R7).
- A run that adds up repeated keys no longer fails when its read by key finds nothing on one side (DRP-192, Malbon
  RS_100511's November re-check).
- A two-sided run whose filters kept nothing on either side is a quiet day, not a "partly ran" alert (DRP-179, RAILS R7
  Loop exchanges).

## Operator-visible changes

- The error email leaves out the "Duplicate entry" line of a refused login-history write (DRP-193); a duplicate of any
  other shape still shows. Catalog default only: a prod settings row, if any, overrides it.
- New migration `STRAY_PERIOD_FINDINGS` (seq 280, DAR-BE-443), shipped disabled: it deletes the later-period copy a
  past-period re-check wrote on 3.6.3 or older (gorjana R13 F-217112, November's F-130294 re-checked 2026-12-02), which
  could never close and raised FINDINGS_CANNOT_CLOSE each morning. Enable, dry run, check the list, run, disable again.
- The HotWax order, order-item and returns data definitions ask each product's `productTypeId` (reservation 350 to 450);
  the boot's darpan-seed load rewrites those rows.

## Upgrade data

- `data/upgrade-data.xml`: one record, the `STRAY_PERIOD_FINDINGS` registry row (`enabled="N"`). The boot's
  `loadDarpanUpgradeData` (types=darpan-seed, every component) loads it and darpan-hotwax's changed definitions.
- After the deploy: `darpan-admin migrations enable STRAY_PERIOD_FINDINGS`, `--dry-run migrations run
  STRAY_PERIOD_FINDINGS`, real run only on Aditi's go, then `migrations disable STRAY_PERIOD_FINDINGS`.

## Verification

- `--rerun` gates on the release tree: contract tripwires, authz and constant ratchets, tenant filter contract, XML static
  references, ServiceJob scan, migration suites with StrayPeriodFindings, and the fix suites (OrderLinesRecordFacts,
  DuplicateKeySum, AutomationExecutionSupport, ErrorDigestSupport, AutomationSyncSupport, AuditChangeApplySmoke); darpan-hotwax OmsGql order suites; shopify-darpan
  completed-returns, extract characterization and order-lines suites; `verify_release_pins.py`.
- UAT booted main (docker-config dd321a9, darpan 128ae03a) healthy at 16:58 IST: boot data loaded with no skipped file,
  signed-in call OK. 94611d8b (DAR-BE-443) and 3607bcb8 (the drift-check fix) are the two 3.6.10 commits UAT did not boot.

## Rollback or fallback notes

- Previous image tag for 3.6.8 (3.6.9 has no image); the registry row and definitions are harmless on 3.6.8 (an unknown service is never
  called while the row is disabled; the extra `productTypeId` field is ignored by 3.6.8's readers). Rows the migration
  deleted are not restored by a rollback.

## Deferred items

- DAR-UI-176 (darpan + darpan-agent + app), to 3.6.10.
- ff's DRP-194 moqui-framework fork commit, held until the 3.6.10 prod image is built.
