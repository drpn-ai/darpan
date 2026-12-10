# Technical Changelog For Darpan 3.9.1

This file is the engineer-facing companion to the user release notes. Keep it curated and diffable.

## Versioning decision

- Patch (hotfix on 3.9.0, Aditi 2026-12-10). One additive input (`afterRunDay`) and one nullable column; contract stays 8.

## Source ranges

- Backend: `v3.9.0..HEAD`
- UI: `v4.8.0..HEAD`

## Backend

### Added
- 3bec83d3 DAR-BE-463: an after-run schedule holds to several weekdays (afterRunDay MON,SAT in week order; all seven = every run); chat routes name the days, for after-run triggers and weekly crons ('Mondays, Wednesdays and Fridays 09:00')
- f76d4e67 DAR-BE-463: an after-run insight schedule can be held to one weekday (afterRunDay MON..SUN, in the schedule's zone; another day's run is skipped unclaimed); facade snapshot also drops deny#CliLogin, removed by DAR-BE-461

### Changed
- DAR-BE-463: an after-run insight schedule holds to some weekdays (afterRunDay, read in the schedule's zone by QueryAfterRun.onRunDay); chat routes name the days for after-run triggers and weekly crons.

### Fixed
- None.

### Security
- None.

## UI

### Added
- 93c03f9 DAR-BE-463: schedule Day is generic and takes several days — When is At a time | After an audit | After a routine; Day (none = every day) holds any trigger to some weekdays: a time's go in its cron (0 0 9 ? * MON,SAT), an after-run's in afterRunDay; facts read 'Mondays and Saturdays after Month close'; contract synced from backend main (3.9.0, contract 8)
- 327442f DRP-233: sign-in takes nothing while Darpan does not answer, and opens itself when it does
- 5558982 DRP-232: picking a record on a run keeps the page: the list stays on its page of records and its scroll
- 889b235 DAR-BE-463: the insight schedule popup holds an after-audit or after-routine schedule to one weekday (Day: Every run | Monday..Sunday); the fact reads 'Saturdays after Month close'; contract synced from backend main

### Changed
- DAR-BE-463: schedule When (At a time, After an audit, After a routine) and Day (none = every day); facts name the days.

### Fixed
- DRP-232: picking a record on a run keeps the list's page and scroll. DRP-233: sign-in waits for Darpan to answer, then opens itself.

### Security
- None (DRP-233 only changes when the sign-in form accepts input).


## Data and configuration

- Generic source data files under `runtime/component/darpan/data/*.xml` are the source of truth for seeded data.
- Candidate upgrade records are generated from generic source data diffs into `upgrade-data-review.md` and the current load target `runtime/component/darpan/data/upgrade-data.xml`.
- One nullable column for afterRunDay, added on boot. No seed, job or config change.

## Validation and rollout notes

- Backend and app 4.8.1 together; an older app never sends afterRunDay, so either order is safe for a few minutes.
- https://github.com/drpn-ai/darpan/compare/v3.9.0...v3.9.1
- https://github.com/drpn-ai/darpan-ui/compare/v4.8.0...v4.8.1

## References

- Keep a Changelog: https://keepachangelog.com/en/1.1.0/
- GitHub generated release notes: https://docs.github.com/en/repositories/releasing-projects-on-github/automatically-generated-release-notes
- Semantic Versioning: https://semver.org/
