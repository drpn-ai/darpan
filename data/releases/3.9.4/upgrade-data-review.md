# Upgrade Data Review For Darpan 3.9.4

## Scope

- Backend compare range: `v3.9.3..HEAD`
- Data directory reviewed: `data`
- Generic source data files are the source of truth for release upgrade data.
- This report lists candidate seed/config records that were added or modified in generic source data files between the compared refs.
- Do not author records directly in `upgrade-data.xml`; add or update the appropriate `runtime/component/darpan/data/*.xml` file and regenerate.

## Candidate records

### Added in `data/AuditSeedData.xml`

- Record: `moqui.service.job.ServiceJob|jobName=process_PendingFeedback_hourly`
- Element: `moqui.service.job.ServiceJob`

```xml
<moqui.service.job.ServiceJob jobName="process_PendingFeedback_hourly" expireLockTime="30"
        description="Hand recent feedback notes the agent has not read to the feedback agent."
        serviceName="audit.FeedbackAgentServices.process#PendingFeedback"
        defaultCronExpression="0 7 * * * ?" defaultPaused="N" minIntervalMinutes="30"/>
```

## Recommended operator review

- Confirm every candidate record truly needs to be loaded for the target environment.
- Keep final upgrade records reflected in the appropriate generic source data file, such as a type, security, mapping, job, or system-message seed file.
- Prefer keeping changes in the existing domain seed file unless the release needs a distinct generic setup bundle.
- State the final operator action in `release-notes.md` and `release-checklist.md`.
