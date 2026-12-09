# Technical Changelog For Darpan 3.8.0

This file is the engineer-facing companion to the user release notes. Keep it curated and diffable.

## Versioning decision

- Minor. Four new API methods (issue#LoopKey, set#ConclusionKind, get#MyPreference, store#MyPreference) and four new tables (AdmissionTicket, ShopifyApiVersionOverride, RunTriage, TenantConclusionKind); contract stays 7 (additive, check_contract_compat: 355 base methods preserved). Aditi asked for a hotfix if possible and chose 3.8.0.

## Source ranges

- Backend: `v3.7.2..08f4cbc2`
- UI: `v4.6.4..ef9fbc0`

## Backend

### Added
- 08f4cbc2 DAR-BE-418: a Keep summary with no extract identity is stale; writeSummary stamps the identity itself (DAR-REL-007 box, 3.8.0)
- 0ed6d9b7 DAR-BE-314: regenerate openapi.json (audit settings categories, DAR-CLI-008 proposal text); main's ApiContractGeneratorTests was red since c971a180
- 0a6ddcb4 DAR-BE-421: MAPPING_TO_RULESET moves one tenant a day (Q5, Aditi 2026-12-09)
- 1a5df8b0 DAR-BE-421: MAPPING_TO_RULESET proves JSON parity and pauses a mapping it cannot translate
- c5dbefe6 DAR-BE-421: MAPPING_TO_RULESET moves mapping automations onto rule sets (ships disabled)
- eca292b2 DRP-228: a finding on a composite key closes when the record is examined clean (guard test; no gap)
- 4527e5c2 DAR-BE-401: review fixes: a throwing outcome write reads as not run; a partial owner settles no hand-off; stray verdicts refused
- 69ed0158 DAR-BE-401: one record#CheckOutcome, so the audit ledger closes only what the judge says is clean
- c971a180 DAR-BE-314: an audit's settings carry the audit categories from data (AuditCategory rows)
- de65eb0c DAR-OPS-034: with DAR-BE-415's runs reaching NOTIFY again, the API-run test asserts the in-run triage hand-off (4 calls; a skipped duplicate adds none)
- baf19cbf DAR-OPS-034 (found in DAR-OPS-037): the triage reads a row's bucket as the conclude step does (diffType and the document's labels; FINDING on a one-system run); result rows carry no bucket, so every row reached the model, and every fold node, with none
- 94aaed4e DAR-OPS-034: on main's DAR-BE-427 hide predicate, the backtest's repeat check takes a closure (a borrowed repeat still never hides); the fold refusal no longer reads as records left unchecked (DAR-BE-447 guard)

### Changed
- Curated per item in `release-notes.md` (User-visible and Operator-visible changes); the commit list above is the diffable record.

### Fixed
- DAR-BE-416 exact decimal SUM and plain mismatch values; DAR-BE-181 exchange completion; DAR-BE-381 reaping fails the run result; DAR-BE-039 one-sided point-check report; DAR-BE-365 (a) flowchart walk failures post the FAILED card; DRP-227 no emails to disabled accounts; DAR-BE-418 legacy Keep summaries stale.

### Security
- DAR-BE-083 (a): an SFTP host is vetted bare and again at every connection. DAR-OPS-034: a LOOP-scope CLI key is held to the loop method allowlist; admin issue#LoopKey. DAR-BE-349: a hint's and a path's filter values need provenance (security review). DAR-BE-416: BoundedDecimal.exact bounds a huge-scale zero (security review).

## UI

### Added
- ef9fbc0 DAR-UI-172: NetSuiteAuthWorkflowPage spec stops matching the run page's removed diff-bucket boxes (main red)
- 3bc049d DAR-BE-314: system names come from the server's DarpanSystemSource rows, not a literal
- 4ebeb8a DAR-BE-314: an audit's new-statement categories come from the backend's AuditCategory rows, not the page
- d57ab16 DAR-BE-415: a run or step that left records unchecked (AUT_STAT_PARTIAL) reads Partial, never Done
- be0fdf7 DAR-BE-427: expected rows never count
- ba5e07d DAR-UI-174: spec a NetSuite order read whose total is amount: the card's Order total, never a Line total
- 457327c DRP: darpan-ui contract copy catches up (309, 349, 448)
- 895096f DAR-BE-421: the automation wizard never offers a mapping run to a new automation
- df24de1 DAR-BE-349: a finding's hints on its detail, each yes, no or unknown
- dbb1f17 DAR-UI-182 review: contract synced — the seen-flag key is darpan.seen.newYear<year>
- 97fdf92 DAR-UI-182 review: a kite play chunk that fails to load draws no kites and raises no error
- 1a4980e DAR-UI-182 review: the kite data carries its generator's sha256, and a spec checks the stamp and the timeline's shape — a changed generator or a hand edit fails

### Changed
- DAR-BE-415 Partial status; DAR-BE-421 wizard offers rule-set runs only; DAR-BE-427 expected rows never count; DAR-BE-349 finding hints; DAR-BE-314 categories and system names from data; DAR-UI-182 festive moments; DAR-UI-179 winter village dates.

### Fixed
- DAR-UI-179 stylelint pill token; NetSuiteAuthWorkflowPage spec (main red, ef9fbc0).

### Security
- None.


## Data and configuration

- Generic source data files under `runtime/component/darpan/data/*.xml` are the source of truth for seeded data.
- Candidate upgrade records are generated from generic source data diffs into `upgrade-data-review.md` and the current load target `runtime/component/darpan/data/upgrade-data.xml`.
- New tables AdmissionTicket, ShopifyApiVersionOverride, RunTriage, TenantConclusionKind; new fields incl. AuditStatement.hintsJson and the run result removed-file date. Migration rows MAPPING_TO_RULESET (290) and RUN_RESULT_REMOVED_FILES (300), both enabled N. Settings darpan.loop.apply.* (apply off by default). 2,665 upgrade records.

## Validation and rollout notes

- An older CLI exits 5 on AUT_STAT_PARTIAL: publish CLI v0.8.0 first, then app v4.7.0, then the backend (between them the Audit settings new-statement form shows no categories). shopify-darpan 3a7f8de must ship with darpan 6787b570 (DAR-BE-447); netsuite-darpan ships with darpan (DAR-BE-431); darpan-hotwax carries df252ef (DAR-BE-154).
- https://github.com/drpn-ai/darpan/compare/v3.7.2...v3.8.0 · https://github.com/drpn-ai/darpan-ui/compare/v4.6.4...v4.7.0 · darpan-agent[bot] PRs #15, #17, #18 on drpn-ai/darpan.

## References

- Keep a Changelog: https://keepachangelog.com/en/1.1.0/
- GitHub generated release notes: https://docs.github.com/en/repositories/releasing-projects-on-github/automatically-generated-release-notes
- Semantic Versioning: https://semver.org/
