# Darpan 3.9.2 Release Notes

Release date: `2026-12-10`

## Scope note

Release `3.9.2` is a hotfix on 3.9.1, cut from `main` the same day (Aditi 2026-12-10, "cut a release and deploy to
prod, hot fix", "include anything pushed"). It carries everything pushed to `main` after the 3.9.1 cut: DAR-BE-465 (an
insight reads every finding whole: its codes, every record with all its data, and its finding document) and DRP-234
(switching tenant drops the link's old tenant from the address). No UAT step; the cut rests on focused tests.

## Repo targets

- `drpn-ai/darpan` `v3.9.2` (main `7ed4ea79` + the release commit); `drpn-ai/darpan-agent` `v0.8.1` (main `54e120a` +
  the version commit); `drpn-ai/darpan-ui` `v4.8.2` (main `400b89b` + the version commit).
- Not re-cut (no code since their tags): darpan-hotwax `v1.8.0`, shopify-darpan `v0.16.0`, netsuite-darpan `v0.12.0`,
  database-darpan `v0.4.4`, moqui-gql `v1.2.0`, moqui-rules `v0.2.2` (licence file only since), moqui-jexl `v0.2.2`,
  moqui-sftp `v1.0.3`.
- `drpn-ai/darpan-docker-config` `v3.9.2`: `docker/prod/Dockerfile` moves `DARPAN_REF` and `DARPAN_AGENT_REF`.

## User-visible changes

- An insight reads everything an audit keeps about a finding: its codes (statement, check, category, conclusion), its
  diagnosis, every record with all of its fields (`records`), and the finding page's document (`finding`: fix, evidence,
  history). A tenant's own field names reach a script with no Darpan change (DAR-BE-465).
- Switching tenant from a link no longer switches back on the next click or a reload (DRP-234).

## Operator-visible changes

- The `auditFindings` read source adds fields `findingId`, `statementCode`, `checkCode`, `category`, `conclusionCode`,
  `diagnosis`, `records`, `finding`; `get#TenantQueryCatalog` lists them. Contract stays `8` (no method or parameter
  change). The insight agent's prompt names them (darpan-agent `v0.8.1`).
- Deploy app `v4.8.2` with the backend (DRP-234 is app-only; either order is safe).

## Upgrade data

- None: no seed file changed since `v3.9.1` (0 records). Previous current file archived at
  `data/releases/3.9.1/upgrade-data.xml`, byte-identical to the `v3.9.1` root.
- No migration.

## Verification

- Release tree, `cleanTest`, fresh result XML: contract, snapshot, tenant filter, ratchet and static-seam gates, plus
  AuditFindingQuerySourceUnitTests, QuerySourcesSmokeTests, TenantQueryFacadeSmokeTests and darpan-agent
  ProposeQueryTests (counts in the checklist).
- API contract regenerated: only the version line moved (358 methods).
- Not run: full suites; no UAT or browser smoke before prod.

## Deferred items

- After the roll: the Rails (100104) and Dolls Kill (100102) "Backordered SKUs by location" insights take the
  records-based script (data edit, darpan-config-gorjana pack `2026-12-02-backordered-sku-query`).

## Rollback or fallback notes

- Redeploy the `v3.9.1` image (`prod-v3.9.1-202612101104-2b0c084`) with app `v4.8.1`. An insight saved against the new
  fields then reads `READ_ERROR` (not a finding field) until 3.9.2 is back.
