# Upgrade Data Review For Darpan 3.6.2

## Scope

- Backend compare range: `v3.6.1..HEAD`
- Data directory reviewed: `data`
- Generic source data files are the source of truth for release upgrade data.
- This report lists candidate seed/config records that were added or modified in generic source data files between the compared refs.
- Do not author records directly in `upgrade-data.xml`; add or update the appropriate `runtime/component/darpan/data/*.xml` file and regenerate.

## Candidate records

### Added in `data/MigrationRegistrySeedData.xml`

- Record: `darpan.migration.DarpanMigration|migrationId=CHAT_WEBHOOK_URLS`
- Element: `darpan.migration.DarpanMigration`

```xml
<darpan.migration.DarpanMigration migrationId="CHAT_WEBHOOK_URLS" componentName="darpan" serviceName="reconciliation.ReconciliationNotificationServices.migrate#ChatSpaceWebhookUrls" sequenceNum="178" supportsDryRun="Y" enabled="N" description="Copy each chat space's webhook from the old googleChatWebhookUrl column into webhookUrl and stamp it                 CHAT_PROV_GOOGLE (DRP-161: the 1.5.0 copy was never registered). Only spaces whose webhook is in the old column                 alone; a space with webhookUrl is left as it is. Sequenced before ORPHAN_SCHEMA_DROPS (180), whose drop of                 TENANT_CHAT_SPACE.GOOGLE_CHAT_WEBHOOK_URL waits while any space's only webhook is still there: where that has                 already run, run it again with --force after this. The dry run counts the spaces per tenant (never a URL) and                 changes nothing. Idempotent. Ships disabled (a seed load keeps it so): enable, dry run, run."/>
```

### Added in `data/MigrationRegistrySeedData.xml`

- Record: `darpan.migration.DarpanMigration|migrationId=PULSE_STALE_EPISODES`
- Element: `darpan.migration.DarpanMigration`

```xml
<darpan.migration.DarpanMigration migrationId="PULSE_STALE_EPISODES" componentName="darpan" serviceName="pulse.SyncPulseServices.migrate#StaleEpisodes" sequenceNum="270" supportsDryRun="Y" enabled="N" description="End each sync pair's chat episode left open from an earlier pulse day (DAR-BE-429; MALBON 100159 on                 2026-11-30 kept Black Friday's episode, so an order past since Cyber Monday's first pulse was never posted).                 For a pair whose episode began on an earlier pulse day than its last pulse (a whole tenant-local day with no                 pulse between, DAR-BE-426's rule): lastPostedPastCount 0, episodeStartStamp null, and only the open orders                 that first went past on that earlier day close as DROPPED at their last check. Orders past in the current                 stretch stay open, so the next pulse posts the past card naming the oldest. Nothing is posted by the run. The                 dry run lists, per tenant and pair, what it would end and close (order names only) and changes nothing.                 Idempotent. Ships disabled (a seed load keeps it so): dry-run it, then enable and run it on Aditi's go."/>
```

## Recommended operator review

- Confirm every candidate record truly needs to be loaded for the target environment.
- Keep final upgrade records reflected in the appropriate generic source data file, such as a type, security, mapping, job, or system-message seed file.
- Prefer keeping changes in the existing domain seed file unless the release needs a distinct generic setup bundle.
- State the final operator action in `release-notes.md` and `release-checklist.md`.
