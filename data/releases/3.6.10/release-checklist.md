# Release Checklist For Darpan 3.6.10

## Backlog prework

- Included items: 3.6.9 whole plus the DAR-BE-454 drift-check fix (3607bcb8); DAR-BE-443, DAR-BE-454 (roadmap/BACKLOG.md); Linear DRP-179, DRP-191, DRP-192, DRP-193; DRP-190
  (framework heap, docker-config patch b6af62e).
- Open release issues: 0
- Deferred: DAR-UI-176 to 3.6.10 (Coordinator 16:40 IST); ff's DRP-194 fork commit waits for the 3.6.10 prod image.

## Release notes

- `release-notes.md`: user-visible and operator-visible changes, upgrade data, verification, rollback, deferred items.

## Technical changelog

- `technical-changelog.md`: curated from `v3.6.8...v3.6.10` (darpan), `v1.5.4...v1.5.5` (darpan-hotwax),
  `v0.13.5...v0.13.6` (shopify-darpan) and the docker-config range; compare URLs under References.

## Upgrade data

- One record (STRAY_PERIOD_FINDINGS registry row, `enabled="N"`), present in `data/MigrationRegistrySeedData.xml`;
  `data/upgrade-data.xml` equals this folder's `upgrade-data.xml`. Generated against v3.6.8 (3.6.9 never
  deployed); 3.6.9's archive is unchanged from its tag. darpan-hotwax's definition rows load through the boot's darpan-seed load.

## Documentation

- `docs-impact.md` names a page or `none: <reason>` for every item. darpan-docs `releases/updates.mdx` and
  `releases/roadmap.mdx`; darpan-developers `self-host/upgrade-notes.mdx` and `api-reference/openapi.json`.
- Post-deploy SDL re-check against https://api.drpn.ai/rest/s1/graphql/sdl owed until it passes.

## Verification

- `--rerun` gates and fix suites on the release tree, darpan-hotwax and shopify-darpan suites (see `release-notes.md`),
  `verify_release_pins.py --version 3.6.10`. UAT healthy on main 16:58 IST; 94611d8b and 3607bcb8 are the two commits
  UAT did not boot.

## Approval

- Aditi 16:36 IST "cut 3.6.9 after UAT is healthy" and 16:37 "roll 3.6.9 to prod once cut" (via the Coordinator
  session); 17:16 "fix now, roll out 10 directly"; the prod roll and the migration run take her yes in the cutting session.
