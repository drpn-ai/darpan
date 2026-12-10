# Technical Changelog For Darpan 3.9.0

This file is the engineer-facing companion to the user release notes. Keep it curated and diffable.

## Versioning decision

- Minor (Aditi 2026-12-10, "because of the amount of changes"). One contract break: `deny#CliLogin` removed (DAR-UI-185), so the facade contract version moves 7 -> 8; app 4.8.0 never calls it and ships with this backend. Additive columns on SourceSystemConnector (queryTemplateFieldsJson, lifecycleVocabularyJson, connectionFieldsServiceName); new Shopify product variants read; Insight/Routine rename.

## Source ranges

- Backend: `v3.8.0..HEAD`
- UI: `v4.7.0..HEAD`

## Backend

### Added
- f44968ee DAR-BE-177 slice A: core boots without the system components; the tenant config ECAs and EntityFilter rows on Shopify/HotWax tables move to their repos
- c53fd9b2 DAR-BE-311: what every lifecycle record shows is data on the connector row (lifecycleVocabularyJson), not LifecycleSupport.COLUMNS
- 7e6fb9df DAR-BE-311: a SuiteQL template's added fields are data on the connector row, not a copy kept in core
- a1a04622 DAR-BE-312: the run chat message's 14 voice pools are data, editable in production
- 5b0a36df DAR-UI-185: mascot seed regenerated: Use authenticator; the Deny hint, code-time hints and their anchors retired
- 42286930 DAR-UI-185: deny#CliLogin goes; the CLI approve step's retired hints are listed for RETIRED_SEED_ROWS
- 94d442e6 DAR-BE-461: the reset email centres its code and its fallback wink holds on any day
- 6c7dfec5 DAR-BE-461: the new-device and CLI sign-in notices use the welcome's hairline facts table
- 84771a58 DAR-BE-461: the tenant welcome shows its sign-in facts in a hairline table
- 091116a7 DAR-BE-035: authz ratchet 35 -> 36 for the connection-fields service call
- e81d97fa DAR-BE-462: a brain cause's tree outcome (EXPECTED, HIDE, owner) decides, as a tree rule's does
- 2994d0a8 DAR-UI-184: review fixes: insight preview and fallback name say insight; error digest links routines-and-alerts; SFTP message gets its article

### Changed
- DAR-UI-184: emails, chat cards, messages and mascot seed say Insight and Routine.
- DAR-BE-461: welcome, new-device and CLI sign-in emails use a facts table; reset email centres its code.
- DAR-BE-462: a brain cause's tree outcome decides as a tree rule's does.
- DAR-BE-311: NetSuite template fields and lifecycle columns are connector data (netsuite-darpan seed), not core constants.
- DAR-BE-312: the run chat message's 14 voice pools are EmailCopyBlock data under DARPAN_RUN_VOICE.
- DAR-BE-177 slice A: core boots without the system components; Shopify/HotWax filter rows and config ECAs move to their components (same ids).
- DAR-BE-035: connectionFieldsServiceName lets a data-defined read sign with fresh connection fields; Shopify product variants endpoint (shopify-darpan).

### Fixed
- DRP-231: AutomationScheduler reads the submitting user from the context (a swallowed Throwable went).
- DRP-230, DAR-REL-007, DAR-OPS-029: test and Security Gate fixes on main.
- darpan-hotwax: HotWaxOmsRestSourceConfigFacadeSmokeTests' fake GraphQL server honours the assoc filter (red since DAR-BE-181).
- Release commit: facade snapshot regenerated for the deny#CliLogin removal (main had been red on it since 42286930).

### Security
- DRP-222: the admin SQL window refuses KNOWN_DEVICE and RUN_TRIAGE. DAR-BE-035: authz ratchet 35 -> 36 for the connection-fields service call (reviewed). DAR-UI-185: deny#CliLogin removed.

## UI

### Added
- e62f041 DAR-UI-182: main CI green — the tricolour cheeks, their hairline and a confetti scrap's 1px corner carry a reasoned strict-value disable, the fireworks keyframe names 17% once; .gitleaksignore lists the New Year seen-flag name in preferenceFacade.spec.ts (not a key)
- 98c04c8 DAR-UI-186: every findings row is the order name alone (Aditi: 'make it uniform ... only order name'); a finding about no order keeps its headline's subject
- 200ba20 DAR-UI-186: an audit finding names its order by the Shopify order name its records carry, not the HotWax id (list row, detail eyebrow, colon-less lead); returns, invoices, ids and links unchanged
- 3198450 DAR-UI-185: the CLI approve step says how long it stays signed in; no code times, Back or Deny
- 6696006 DAR-UI-184: config history counts say NetSuite query, so it never reads as an insight
- 86310a3 DAR-UI-184: New insight in sentence case, like New routine
- 8979103 DAR-UI-184: playbook: feature names are locked (Routine, Insight); code ids keep automation/query
- ded25bd DAR-UI-184: leftover names: Insight page files, Create Sync Run and Start a Run in Cmd+K, Insight script term
- 0b0c4ca DAR-UI-184: mascot words and Cmd+K say Insight and Routine; old words still find them; the feature-name guard is green
- 8e74870 DAR-UI-184: routine error lines keep their joke
- 074fd79 DAR-UI-184: Automations are Routines: /routines with redirects from every old address, labels and copy
- a30f110 DAR-UI-184: Queries are Insights: /insights with redirects from /queries, labels and copy

### Changed
- DAR-UI-184: /insights and /routines with redirects from every old address; labels, Cmd+K and copy renamed; feature-name guard.
- DAR-UI-186: a findings row is the order name alone; the finding header names the order once.
- DAR-UI-185: the CLI approve step says how long it stays signed in; no code times, Back or Deny.

### Fixed
- DAR-UI-182: main CI green (stylelint strict-value disables with reasons, duplicate keyframe merged, .gitleaksignore for a test preference key).

### Security
- The CLI approve page no longer offers Deny (an unapproved code expires).


## Data and configuration

- Generic source data files under `runtime/component/darpan/data/*.xml` are the source of truth for seeded data.
- Candidate upgrade records are generated from generic source data diffs into `upgrade-data-review.md` and the current load target `runtime/component/darpan/data/upgrade-data.xml`.
- Three nullable SourceSystemConnector columns, added on boot.
- Upgrade data: 2,702 records loaded on boot; migration RETIRED_WELCOME_BLOCKS (seq 310, enabled N).
- After the roll: RETIRED_WELCOME_BLOCKS and RETIRED_SEED_ROWS --force, each dry run first, on Aditi's go.

## Validation and rollout notes

- Backend and app 4.8.0 deploy together (contract 8). An app 4.7.0 tab calling Deny gets method-not-found. Roll when no runs are live.
- https://github.com/drpn-ai/darpan/compare/v3.8.0...v3.9.0
- https://github.com/drpn-ai/darpan-ui/compare/v4.7.0...v4.8.0
- darpan-hotwax v1.7.0...v1.8.0, shopify-darpan v0.15.0...v0.16.0, netsuite-darpan v0.11.0...v0.12.0, darpan-agent v0.7.0...v0.8.0

## References

- Keep a Changelog: https://keepachangelog.com/en/1.1.0/
- GitHub generated release notes: https://docs.github.com/en/repositories/releasing-projects-on-github/automatically-generated-release-notes
- Semantic Versioning: https://semver.org/
