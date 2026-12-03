# Technical Changelog For Darpan 3.6.7

## Versioning decision

- Patch on 3.6.6 (a fix, no contract change; contract stays `7`).

## Source ranges

- darpan `v3.6.6...v3.6.7`. Every other repo unchanged from 3.6.6.

## Backend

### Fixed
- `ReconciliationSavedRunSupport.conclusionReadFieldsForSide` skips the names its scope's conclusion lookups attach under
  (`conclusionLookupNames`, from `RuleSetCompareScope.conclusionLookupsJson`; none when it does not parse, as the
  conclusion step refuses it in words). Both `resolveExtractKeepFields` (keep fields) and `extractReadFields` read it.
  Before, `soByShopifyId.tranId` put `soByShopifyId` into the HotWax side's keepRecordFields, and
  `OmsGqlQueries.orderGrainPagePlan` refused it; `OmsKeptFieldsProjection.servingProblem` filters to known fields, so a
  run served from a kept copy never showed it.

### Security
- None.
