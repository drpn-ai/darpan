# Technical Changelog For Darpan 3.6.4

Release date: `2026-12-02`

## Versioning decision

- Patch on 3.6: no method added, removed or changed in shape (349 methods, contract stays `7`); output fields added
  (`notChecked`, `afterAuditId`); no migration. The framework and moqui-runtime are unchanged since 3.6.3.

## Source ranges

- darpan `v3.6.3...v3.6.4` (`ff981a4e` + the release commit)
- darpan-hotwax `v1.5.2...v1.5.3` (`cb7121c` + 1.5.3)
- shopify-darpan `v0.13.3...v0.13.4` (`d961c96` + 0.13.4)
- netsuite-darpan `v0.9.1...v0.9.2` (`bcd7865` + 0.9.2)
- darpan-agent `v0.5.4...v0.5.5` (`76cbc4b` + 0.5.5)
- darpan-docker-config `v3.6.3...v3.6.4`
- UI: not included.

## Backend

### Queries (DAR-BE-449, DRP-187)

- darpan 5de0beaa: `AuditFindingQuerySource` reads a finding's stored records lazily (`FindingRow`), once per row and
  only when a record field is asked for: `orderName`, `sku`, `location`, `locationName`, `backorderedItems` (bounded
  decimals, blank SKUs dropped). `QueryAfterAudit` (new): `UserScriptDeployment.afterAuditId` schedules store
  `NEVER_CRON`; `AuditRunUpdateSupport.send` calls `fire` when the audit is idle, which locks each schedule row in its
  own transaction and stamps `lastAuditRunStamp` (morning|period), so a run fires it once. moqui-jexl's scheduler runs
  it with its usual owner, lane and busy checks. Config transfer carries `afterAuditId` (`TransferSpecs`,
  `TenantConfigChangeTracker`).
- DRP-187 (ff981a4e): `TenantQuerySupport` runs `run#UserScript` and `run#UserScriptDeployment` through
  `TransactionDetachSupport.runDetachedFromCallerTransaction`. moqui-runtime's `rpc.xml` `json` transition has no
  `begin-transaction="false"`, so every `/rpc/json` call ran inside a transaction that `transaction="ignore"` does not
  leave, and moqui-jexl's script lane refused it with `IN_TRANSACTION` (app **Run**, CLI, run a schedule now).
  Scheduled fires were not affected. Two tests in `TenantQueryFacadeSmokeTests` call both paths inside an open
  transaction.
- darpan-agent 76cbc4b: the query author prompt names the finding record fields and filters on a finding's own fields
  first.

### Audits and re-checks (DAR-BE-442, 443, 444, 447, DRP-182)

- DAR-BE-442 (4aedc095): `AuditReportGraph.latestMorning` opens a blank date on the later of today's default morning
  and the period's latest report day. `get#AuditFindingsByOrder` takes an optional date (`findingsAsOf`).
- DAR-BE-443: a read's step keeps its request timing (eda8ae68). One-sided checks share a whole-window read on any
  morning (fa8dc399). A verify by key never takes a shared read (2c504281), reads and records its findings' period
  (af6f5c8a), and reports on its own day (3b0b2a3f). netsuite-darpan b597cca/08d12f8/bcd7865: a live NetSuite read
  walks id ranges, with overflow-safe range math and a hard cap on requests.
- DAR-BE-444: automation sync compares extract options (e1b402cf). A "not mine" conclusion node and its rows name the
  check that reports them (`ownerCheckCode`, 89e0302d, 5989be90); `findingsFrom` keeps each handed-off row
  (17b1879f); hand-offs are stored in `AuditHandOff` and only the final check speaks (c525a9a0). Re-check all runs
  every batch (f0476769, DRP-182). A verify records under the day its findings were last recorded (9cda1fe4);
  re-check progress answers `notChecked` (f6d73835). A check that can never close some findings says so
  (`unclosableCount`, 9bbc3a44). A side file filled past its cap no longer hides presence (35df0ab8). Sibling runs
  are the same systems and subject (8cb05641); one order cause listed twice warns (c19b1050).
- DAR-BE-447: return presence looks up every candidate order (46c33e3c). A failed verify lookup is retried once and
  a side still unchecked reads partial (9e9ee580). The set-aside side file keeps every record (50760ecf). A rule that
  cannot run fails the compile (90b63d76). A guard lists every message that leaves records unjudged
  (`NothingLeftUncheckedGuardTests`, ac3eeebe). A record with no key is ignored, not counted (ee468d94).
  shopify-darpan 2de0122/38a4701/d961c96: the exchange sweep and an order's own lists read every page; the monthly
  returns read judges each order on its whole refunds, returns, refund lines and fulfillments.

### Returns and connectors (DAR-BE-441, 445, 446)

- DAR-BE-441: shopify-darpan bea0baa `completedReturns` `exchangedEach` writes one row per completed exchange return;
  darpan 6584ea72 names it in the `SHOPIFY_RETURN_REFS` label.
- DAR-BE-445: darpan-hotwax 2617565/7a69a5e/7578dde/142e63d give each return its HotWax total (cancelled items and
  `SHPFI_REFUND_DISC*` bookkeeping left out), gift-card refund, memo total and refund discrepancy; adjustments page at
  moqui-gql's 100. darpan 6df90d00/67d9d60b/cb0acf18/51b08f42 add the `OMS_RETURNS_GQL` field rows.
- DAR-BE-446: darpan-hotwax cb7121c carries the origin order's sales channel (and who a return is from with no
  origin order); darpan 6ceba3e1 fills a return finding's Sales channel and Channel from it.

### Admin and content

- DAR-ADMIN-019 (45ba4646): the config transfer plan blocks a value too long for its column (`VALUE_TOO_LONG`).
- DAR-DOCS-010 (33ba8b08): mascot "Expires in" says rotating keeps the same end date.

## Data and configuration

- API contract 7, 349 methods. Regenerated at the cut: version, `notChecked`, `owner`, `afterAuditId` and the
  `save#TenantQuerySchedule` description (main had not regenerated them).
- Entities: `AuditHandOff` (new), `AuditCheckRun.unclosableCount`, `RuleSetConclusionRule.ownerCheckCode`,
  `UserScriptDeployment.afterAuditId`/`lastAuditRunStamp`. GraphQL SDL unchanged.
- Upgrade data generated against `v3.6.3` (`upgrade-data-review.md`): the `AuditHandOff` EntityFilter, the
  `SHOPIFY_RETURN_REFS` connector row, five `OMS_RETURNS_GQL` fields, one mascot text edit, regenerated seed marks.

## UI

- Not included (the prod app stays on its current tag; DRP-186 is the Queries page follow-up).

## Validation and rollout notes

- Release gate in an isolated clone (`release-checklist.md` "Verification"); `verify_release_pins.py` offline before the
  tags, online after; `verify_release_docs.py` content checks pass, "published" after the docs push.
- Rollout: prod roll in a window with no run in flight (darpan-prod-deployer, `--ref v3.6.4`), then the tenant config
  steps in `release-notes.md` "After the deploy", each on Aditi's yes.

## References

- `release-notes.md`, `upgrade-data-review.md`, `docs-impact.md`, `release-checklist.md`; backlog DAR-REL-007.

## Not in this release

- DRP-186, DAR-BE-447 (8), the DAR-BE-418 `ACCEPT_UNIDENTIFIED = false` switch (owed since 3.6.2, a behaviour change).
