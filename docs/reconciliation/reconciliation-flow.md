# Reconciliation Flow: Ingestion to Alert

This page describes the real end-to-end pipeline as implemented in this component (on `main`): how source
data gets in, how the Spark diff runs, where Drools rule evaluation happens, how a completed run
turns into a tenant notification, and how the automation layer schedules and supervises all of
it. Every service named here exists in `service/**` and every class in `src/main/groovy/**`.

```text
ingest (file upload | API window | SFTP poll)                      RESOLVE, EXTRACT_FILE1/2
  -> stage artifacts under runtime://datamanager/reconciliation-runs/{runId}/{timestamp}/
  -> Spark base compare (missing-object Diffs + matched pairs)       COMPARE
  -> Drools RuleSet execution on matched pairs (rule failures -> Diff rows)
  -> verification passes (missing recheck, exchanges, returns)       VERIFY_MISSING/_EXCHANGE/_RETURNS
  -> conclusion rules name each verified finding                     CONCLUDE
  -> persist result JSON + ReconciliationRunResult manifest          WRITE_OUTPUT
  -> run-completed notification to Google Chat or Slack spaces       NOTIFY
```

## 1. Ingestion

Three entry paths feed the same compare pipeline:

| Path | Entry services | Notes |
| --- | --- | --- |
| File upload (UI) | `facade.ReconciliationFacadeServices.run#SavedRunDiff` | JSON-RPC friendly: accepts `file1Name`/`file1Text` and `file2Name`/`file2Text` instead of multipart uploads. Payload-shape mismatches (JSON into a CSV run, schema documents as record data) are rejected before Spark staging. |
| API window extraction | `run#SavedRunDiff` (manual, with `windowStartDate`/`windowEndDate`) and `reconciliation.ReconciliationAutomationServices.execute#Automation` (scheduled) | API-backed compare sources use `sourceTypeEnumId=AUT_SRC_API`. Dispatch is data-driven through the `darpan.reconciliation.SourceSystemConnector` registry (`data/SourceSystemConnectorSeedData.xml`): each row names the extract service, its config type, and optional lookup services used by verification. Seeded connectors cover HotWax OMS (GraphQL only: orders, products, order items, returns), Shopify (orders, order-line units, return refs), NetSuite (`NETSUITE_SUITEQL` → `reconciliation.NetSuiteOrderExtractionServices.extract#NetSuiteOrders` in `netsuite-darpan`, driven by a tenant `NsSuiteQlSourceQuery`; the older `NETSUITE` RESTlet row has no extract service) and `DATABASE` (`database-darpan`). Window normalization lives in `darpan/facade/reconciliation/ReconciliationApiWindowSupport.groovy`; Shopify extraction runs a single Bulk Operations `created_at` query (shopify-darpan `extractShopifyOrders.groovy` + `ShopifyBulkOperationClient`) with no client-side window splitting. The requested period is always the active tenant time zone; source-system time zones only affect API parameter representation. |
| SFTP polling | `reconciliation.ReconciliationAutomationServices.poll#SftpAndReconcile` | Checks configured `SftpServer` locations (via the `moqui-sftp` component), stages the newest matching files, archives consumed files, and routes into the compare pipeline. Support classes: `darpan/reconciliation/automation/SftpAutomationSupport.groovy`, `pollSftpAndRunReconciliation.groovy`. |

All paths stage source files into the run artifact folder
`runtime://datamanager/reconciliation-runs/{runId}/{timestamp}/` and create a
`darpan.reconciliation.ReconciliationRunResult` manifest with status `AUT_STAT_RUNNING` **before**
long-running compare work starts (the create-before-poll contract that run-history surfaces
depend on).

## 2. Source extraction contract

Object identity and per-file primary-ID extraction come from RuleSet compare scopes:

- `darpan.rule.RuleSetCompareScope` defines the compared object for a `RuleSet`.
- `darpan.rule.RuleSetCompareSource` defines one row per file side (`FILE_1`, `FILE_2`) with
  system, source type (file upload or API), file type, optional JSON schema, record-root and
  primary-ID expressions, and an optional ID normalizer.
- `reconciliation.ReconciliationCoreServices.prepare#RuleSetCompareScope` resolves and validates
  that configuration; the adapter logic is in
  `darpan/reconciliation/core/RuleSetCompareScopeAdapter.groovy`.
- Legacy mappings (`darpan.mapping.ReconciliationMapping` + `ReconciliationMappingMember`)
  still execute through `reconciliation.ReconciliationCoreServices.reconcile#FilesByMapping`
  as a bridge for SFTP automations and generic compares that name one. Mapping saved runs are
  retired: `run#SavedRunDiff` answers a mapping id as a saved run that was not found, and
  `list#SavedRuns` lists no mapping rows (DAR-OPS-029 OC21a/OC21b). See
  [domain README](../domains/reconciliation/README.md) for current cutover status.

## 3. Spark base compare

`reconciliation.ReconciliationCoreServices` runs the diff on Apache Spark 4.2.1 (local master,
in-process; JVM module flags documented in [runtime-baseline](../runtime-baseline.md)):

- `reconcile#IdDataFrames` / `reconcile#UnifiedFiles` — core anti-join comparison primitives.
- `reconcile#RuleSetCompareScopeBaseDiff` — extracts per-side primary IDs and emits the
  missing-object Diffs before any rule runs:
  - `MISSING_IN_FILE_1`: primary ID exists in file 2 but not file 1.
  - `MISSING_IN_FILE_2`: primary ID exists in file 1 but not file 2.
- `reconcile#RuleSetCompareScope` — orchestrates base compare plus rule execution for one
  compare scope.

CSV compare-scope extraction validates the configured primary-ID column before Spark projection,
so header/file-type mismatches fail with a contract error listing available columns instead of a
raw `UNRESOLVED_COLUMN` stack fragment.

**Duplicate keys (DAR-BE-063).** `RuleSetCompareSource.duplicateKeyHandling` decides what a key
on more than one record of a side does. Blank (the default): a ruled run fails, and a base-diff run
collapses the key to one record. `FINDING`: every record under the repeated key becomes a
`DUPLICATE_IN_FILE_n` finding and the key is left out of the compare on both sides, so the other
side's record is not reported missing.

**Source filters.** Per-side filters (`RuleSetCompareSourceFilter`, and
`ReconciliationAutomationSourceFilter` for automations) exclude matching records before compare;
an `INCLUDE_IN` filter instead keeps only records whose value is listed. The run reports how many
each filter removed. Support: `darpan/reconciliation/source/SourceFilterSupport.groovy`.

## 4. Drools rule evaluation

Rule storage and execution live in `reconciliation.ReconciliationRuleEngineServices`
(documented contract-by-contract in [rule-engine-services](rule-engine-services.md)):

- `save#Rule`, `delete#Rule`, `delete#RuleSet` — tenant rule authoring CRUD (rule sets are created by
  the saved-run facade, `create#RuleSetRun`/`save#RuleSetRun`).
- `compile#RuleSet` — compiles the active `darpan.rule.Rule` rows of a RuleSet into a Drools
  KieBase (DRL), cached until a rule change invalidates it.
- `execute#RuleSetMatchedPairs` / `execute#RuleSet` — runs the compiled rules.

Key behavioral contract: **DRL rules receive only matched object pairs** (primary ID present in
both files). Missing-object Diffs are already emitted by the base compare stage, so rules can
assume the compared object exists on both sides. When a rule's condition fails for a pair, the
engine emits a field/business-rule Diff row (for example SKU or price mismatch) with the rule's
severity — this is the "rule failure raises a flag" core of the product.

Support classes: `darpan/reconciliation/rule/RuleEngineSupport.groovy` (compilation/execution),
`RuleConditionParser.groovy` (structured rule-expression parsing, including per-field
`preActions` such as `STRING_TO_INT`), and `RuleDiffSupport.groovy` (Diff row shaping).

Runtime stack note: Drools 8.44.0.Final (`drools-engine`, `drools-mvel`, `drools-xml-support`,
`kie-api`); MVEL comes in transitively (see [runtime-baseline](../runtime-baseline.md)).

## 4a. Verification passes

A missing-object diff can be wrong when one side's window or API view is incomplete. After
compare, up to three passes recheck findings against the live source systems, each recorded as its
own `ReconciliationRunStep`:

| Stage | Support class | What it does |
| --- | --- | --- |
| `VERIFY_MISSING` | `MissingDiffVerificationSupport` | Point-looks-up each missing-in-side ID through the connector's `lookupServiceName`; IDs found are removed from the missing counts. |
| `VERIFY_EXCHANGE` | `ExchangePairVerificationSupport` | Sweeps one system's exchanges and pair-looks-up the other (`exchangeSweepServiceName`, `pairLookupServiceName`). |
| `VERIFY_RETURNS` | `ReturnPresenceVerificationSupport` | Grades return presence in both missing directions (window edges, cancelled-order refunds). |

`RunVerificationSupport` holds the shared decision logic, and both the manual path
(`runSavedRunDiff.groovy`) and the scheduled path (`AutomationExecutionSupport`) call it, so a
manual and a scheduled run of the same window publish the same counts. A pass that declines records
why (switched off, no config, nothing to check) instead of leaving no step row. Rows written before
the split carry the retired single `VERIFY` stage code.

## 4b. Conclusions

When a compare scope has conclusion rules (`darpan.rule.RuleSetConclusionRule` +
`RuleSetConclusionCondition`), the `CONCLUDE` stage names every verified finding. Rules are tried
in `sequenceNum` order and the first whose conditions all hold wins; rules can nest up to three
levels through `parentSequenceNum`; a finding no rule matches is `UNEXPLAINED`. A rule may carry
an open question (`questionText`) shown under "Needs a decision". Code:
`darpan/reconciliation/conclusion/` (`ConclusionTreeEngine`, `RunConclusionSupport`) and
`darpan/facade/reconciliation/RunConclusionStep.groovy`, the seam both run paths call.

## 4c. Stage timeline

Every run writes one `darpan.reconciliation.ReconciliationRunStep` row per stage
(`RESOLVE`, `EXTRACT_FILE1`, `EXTRACT_FILE2`, `COMPARE`, `VERIFY_*`, `CONCLUDE`, `WRITE_OUTPUT`,
`NOTIFY`), with status, timings, heartbeat, record count, sanitized error detail and
non-secret metrics. The stage sequence lives in
`darpan/facade/reconciliation/RunObservability.groovy` (`STAGE_SEQUENCE`); the UI's stage list
mirrors those positions, so change both together.

Since 2.0.0 the sequence is `RESOLVE` 1, `EXTRACT_FILE1` 2, `EXTRACT_FILE2` 3, `COMPARE` 4,
`VERIFY_MISSING` 5, `VERIFY_EXCHANGE` 6, `VERIFY_RETURNS` 7, `CONCLUDE` 8, `WRITE_OUTPUT` 9,
`NOTIFY` 10. Before it, `VERIFY` was 5, `WRITE_OUTPUT` 6 and `NOTIFY` 7. Old rows keep their codes
(`VERIFY` still sorts at 5); a consumer reading `stageCode` or `stageSequence` must expect both.

## 5. Result persistence

- Result JSON is written into the same run artifact folder as the staged source files.
- The `ReconciliationRunResult` row is updated to `AUT_STAT_SUCCESS` (or `AUT_STAT_FAILED`) with
  `file1DataManagerPath`, `file2DataManagerPath`, `resultDataManagerPath`, and difference counts
  (`differenceCount`, `onlyInFile1Count`, `onlyInFile2Count`).
- The UI reads results through `facade.ReconciliationFacadeServices.list#GeneratedOutputs`,
  `get#GeneratedOutput` (JSON or on-demand CSV, plus source-artifact downloads limited to the
  manifest's `sourceDetails.files` paths), and `delete#GeneratedOutput`. All are scoped to the
  active tenant.

## 6. Alert / notification path

Every run that reaches a terminal state — `AUT_STAT_SUCCESS` (including success with rule
processing warnings), `AUT_STAT_FAILED`, or a reaper-killed stale run — can notify the owning
tenant. The silent no-op statuses `AUT_STAT_NO_DATA` and `AUT_STAT_SKIP_DUP` never trigger
notification. A retry-exhausted automation execution (`AUT_STAT_DEAD_LETTER`) sends a
best-effort failure alert ("gave up after N retries") through the same path.

1. Four terminal-state call sites invoke
   `darpan.reconciliation.notification.TenantNotificationSupport.notifyRunCompleted(...)`:
   - `darpan/facade/reconciliation/runSavedRunDiff.groovy` — manual saved-run executions
     (success and failure)
   - `darpan/reconciliation/automation/AutomationExecutionSupport.groovy` — scheduled API-window
     automations (success and failure)
   - `darpan/reconciliation/automation/SftpAutomationSupport.groovy` — SFTP automations
     (best-effort: wrapped so a notify failure never fails the run)
   - `darpan/reconciliation/automation/StuckRunReaper.groovy` — stale `RUNNING`/`PENDING` runs the
     reaper flips to `AUT_STAT_FAILED`; the payload gets an extra watchdog `terminationReason` line
2. `notifyRunCompleted` re-reads the trusted `ReconciliationRunResult` row (not caller input) to
   re-check the tenant and dedupe, then resolves fan-out destinations in
   `resolveDestinationChatSpaces`: the union of the run's automation-linked
   `darpan.reconciliation.TenantChatSpace` (via `ReconciliationAutomation.chatSpaceId`, when set)
   and every `darpan.reconciliation.ReconciliationRunNotifySubscription` row for that run — one
   per user who opted in with "notify me," each snapshotting that user's default chat space at
   subscribe time. The reaper call site has no automation context to read a `chatSpaceId` from, so
   a reaper-killed run only reaches subscriber destinations, never the automation's linked space.
   Destinations are deduplicated by chat-space ID and re-pinned to the run's tenant; retired
   (`isActive='N'`) or webhook-less registry rows are dropped from the fan-out. No destinations
   means no delivery attempt (`NO_DESTINATIONS`).
3. Delivery is dedupe-guarded by an atomic claim-then-deliver compare-and-swap on `notifiedDate`:
   a conditional `updateAll` (`WHERE reconciliationRunResultId = ? AND notifiedDate IS NULL`) is
   the race guard, so only one concurrent caller can claim a given run result; the loser reports
   `ALREADY_NOTIFIED` without delivering. A failed delivery still consumes the claim — there are no
   automatic retries. Other skip reasons: `NO_TENANT`, `NO_RESULT_ID`, `RESULT_NOT_FOUND`,
   `TENANT_MISMATCH`.
4. `reconciliation.ReconciliationNotificationServices.build#RunCompletedPayload` builds the
   text payload: run name, tenant label, result ID, a deep link to the run result
   (base URL from the `DARPAN_APP_BASE_URL` env var, the `darpan.app.baseUrl` property, or the
   first allowed web origin), the three difference counts, and — for failed or reaper-killed runs
   — a status/termination-reason warning line.
5. `TenantNotificationSupport.deliverToDestination` picks the transport per destination:
   - Google Chat webhook (`deliverGoogleChat`). URLs are validated to be HTTPS
     `chat.googleapis.com` space-message endpoints with key/token parameters.
   - Slack incoming webhook (`deliverSlack`); success is HTTP 200 with the body `ok`.
   - Slack bot delivery through a connected workspace (`SlackApiClient.postMessage` to the space's
     `slackChannelId`, using the `SlackWorkspaceInstall` bot token).

Webhook URLs are stored in clear text on `TenantChatSpace.webhookUrl`, the only webhook column (the
pre-Slack `googleChatWebhookUrl` was removed in DAR-BE-479). `list#TenantChatSpaces` returns a space's
`webhookUrl` only to callers with edit access (tenant admin, editor, super admin); everyone else
gets it null, with `webhookConfigured` saying whether one is set.

Tenants connect Slack through `facade.SlackFacadeServices` (`begin#SlackInstall`,
`save#SlackBotToken`, `list#SlackChannels`, `disconnect#SlackWorkspace`) and manage the named
chat-space registry through
`facade.SettingsFacadeServices.list#TenantChatSpaces` / `save#TenantChatSpace` /
`delete#TenantChatSpace` (tenant write access required; a space still referenced by an automation
or a subscription must be deactivated, not deleted). Each user's personal default chat space is
`get#UserNotificationDefault` / `save#UserNotificationDefault` — a personal preference, so no
tenant write access is required. Per-run opt-in notifications use
`facade.ReconciliationFacadeServices.subscribe#RunNotification` /
`unsubscribe#RunNotification`, callable only while the run is `AUT_STAT_PENDING` or
`AUT_STAT_RUNNING`; `get#ReconciliationRunStatus` reports the caller's `mySubscription` /
`mySubscriptionSpaceName` for that run. The one-webhook-per-tenant
`darpan.reconciliation.TenantNotificationSetting` entity and its `get#TenantNotificationSettings`
/ `save#TenantNotificationSettings` facade services are retired; existing tenant webhooks migrate
to the registry through the one-time `migrate#TenantNotificationSettings` service (invocation
mechanics: [code-map.md](../code-map.md#shared-resources)).

## 7. Automation: scheduling and supervision

The automation layer is documented in detail in
[order-reconciliation-automation](automation/order-reconciliation-automation.md) and
[sftp-reconciliation](automation/sftp-reconciliation.md). The moving parts:

- Tenant-owned config: `ReconciliationAutomation` (input mode `AUT_IN_API_RANGE` or
  `AUT_IN_SFTP_FILES`, Quartz-style `scheduleExpr`, window settings) plus exactly two
  `ReconciliationAutomationSource` rows, managed through the
  `facade.ReconciliationFacadeServices` automation services
  (`list/get/save/delete/pause/resume/archive/restore/sync#Automation`, `run#AutomationNow`,
  `list#AutomationExecutions`, `reprocess#AutomationExecution`, `list#AutomationSourceOptions`).
- Execution: `execute#Automation` resolves the scheduled date window, creates idempotent child
  execution rows (`ReconciliationAutomationExecution`), extracts sources, and runs the RuleSet
  compare-scope pipeline. Support classes: `AutomationExecutionSupport.groovy`,
  `AutomationRuntimeSupport.groovy`.
- Scheduled jobs (seeded in `data/ReconciliationJobSeedData.xml`):

| Moqui ServiceJob | Cron | Service | Purpose |
| --- | --- | --- | --- |
| `scan_ReconciliationAutomations_5m` | every 5 min | `scan#DueAutomations` | Find active automations with `nextScheduledFireTime` due, **submit** `execute#Automation` fire-and-forget onto the async worker pool, and advance the fire time from `scheduleExpr` **at submission**. The scan never waits for an execution, so a long reconciliation cannot hold the tick open; each run reports itself through its own `ReconciliationAutomationExecution`/`ReconciliationRunResult` rows. Submissions per tick are capped at `darpan.reconciliation.automation.maxConcurrentExecutions` minus the executions already `AUT_STAT_RUNNING`; the remainder is deferred to the next tick with its schedule untouched (`deferredCount`). |
| `sweep_StuckReconciliationRuns_10m` | every 10 min | `sweep#StuckReconciliationRuns` | Reaper (`darpan/reconciliation/automation/StuckRunReaper.groovy`): flips `ReconciliationRunResult` and `ReconciliationAutomationExecution` rows stale in `AUT_STAT_RUNNING`/`AUT_STAT_PENDING` for more than the `darpan.reconciliation.runHealth.reaperStaleMinutes` setting (admin app Settings) to `AUT_STAT_FAILED`, so the UI stops blocking re-triggers and the scanner stops skipping those windows. |
| `purge_ReconciliationGeneratedFiles_daily` | 02:00 daily | `reconciliation.ReconciliationGenericServices.purge#GeneratedOutputFiles` | Deletes generated outputs older than the retention window (default 15 days). |

## 8. Lifecycle (flowchart) runs

A second run shape sits beside the two-sided compare. A `darpan.reconciliation.Reconciliation` is a
tenant-owned chart of yes/no questions (`darpan.reconciliation.ReconciliationRun` rows, each
pointing at a RuleSet and optionally at a parent question and branch). A lifecycle is a chart
built by the lifecycle builder from a start record and its stages; the place a record stops at is
the finding.

- Services: `reconciliation.ReconciliationFlowchartServices.run#Reconciliation` walks the chart
  for one window and `run#FlowchartQuestion` runs one question (both `allow-remote="false"`); the
  UI reaches them through `facade.ReconciliationFacadeServices` (`list/get/save/run#Reconciliation`,
  `save#Lifecycle*`, `*#LifecycleRule`, `*#LifecycleStageException`, `*#LifecycleFinding`,
  `import#NetSuiteChecksAsRuns`).
- Code: `darpan/reconciliation/flowchart/` (`RunFlowchartTree`, `RunFlowchartWalker`,
  `LifecycleSupport`, `LifecycleStageCompiler`, `NetSuiteCheckImportSupport`).

These services are new in 2.0.0. A flowchart question under one that did not finish ends `AUT_STAT_NOT_RUN`,
a status the 2.0.0 upgrade data seeds.
