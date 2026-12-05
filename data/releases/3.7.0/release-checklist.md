# Release Checklist For Darpan 3.7.0

## Backlog prework

- Included items: DAR-BE-455, DAR-BE-456, DAR-ADMIN-020, DAR-UI-176, DAR-UI-174, DAR-BE-454 (58589e41, darpan-hotwax f3a79ce)
  (roadmap/BACKLOG.md; DAR-REL-007 boxes); Linear DRP-148, 149, 151, 152, 154, 155, 156, 157, 159, 160, 169, 171, 176,
  181, 183, 184, 185, 194, 195, 196, 197, 198, 199, 200.
- Open release issues: 0
- Deferred: DAR-BE-418 stale switch; ORPHAN_SCHEMA_DROPS --force on prod (DRP-161); DAR-BE-454 sideRecords follow-up.
  DRP-161's CHAT_WEBHOOK_URLS row, DRP-173 (darpan-agent 338caf8) and DRP-174 (darpan d30b7b50) already shipped in 3.6.x.

## Release notes

- `release-notes.md`: user-visible and operator-visible changes, upgrade data, verification, rollback, deferred items.

## Technical changelog

- `technical-changelog.md`: curated from the darpan, darpan-hotwax, shopify-darpan, netsuite-darpan, darpan-agent,
  darpan-ui, framework and docker-config ranges; compare URLs under References.

## Upgrade data

- 2,652 records, each present in a generic seed file; `data/upgrade-data.xml` equals this folder's `upgrade-data.xml`.
  Generated against v3.6.10; 3.6.10's archive equals its tag. Boot load (darpan-seed); see `upgrade-data-review.md`.

## Documentation

- `docs-impact.md` names a page or `none: <reason>` for every item. Post-deploy SDL re-check against
  https://api.drpn.ai/rest/s1/graphql/sdl owed until it passes.

## Verification

- `--rerun` gate on the release tree and the component suites, counts in the DAR-REL-007 progress note;
  `release_preflight.py validate`; `verify_release_pins.py --version 3.7.0`. UAT ran these component commits
  (uat-main-202612050821-6f553c0) and was tested before the cut.

## Approval

- Aditi 2026-12-05 13:51 IST "test on uat then take it to prod all of it" (via the coordinating session); the prod roll
  and the migration run take her yes in the rolling session.
