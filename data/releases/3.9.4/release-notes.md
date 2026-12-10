# Darpan 3.9.4 Release Notes

Release date: `2026-12-10`

## Scope note

Release `3.9.4` is a hotfix on 3.9.3, cut from `main` the same day. Aditi 2026-12-10 19:05 IST: "cut a hot fix with
everything else pushed recently and deploy to prod", then "yes" to cutting after the 3.9.3 roll with UAT skipped (UAT is
paused by its AWS spend limit). It carries everything pushed to `main` after the 3.9.3 cut:

- DRP-236: "Re-check all" splits a statement's open findings into runs of at most 100 orders.
- DAR-BE-467: a feedback note sent from a finding is read by the feedback agent.

## Repo targets

- `drpn-ai/darpan` `v3.9.4`: main `1d3b4ab3` plus the release commit.
- `drpn-ai/darpan-agent` `v0.8.2`: main `6cc4468` plus the version commit (DAR-BE-467 FeedbackTriageWriter; `c0b3a9f`
  test fixtures).
- Not re-cut:
  - moqui-rules stays `v0.2.2`. Its only commit since, `b4949a8`, adds the licence file.
  - No code since their tags: darpan-ui `v4.8.5`, darpan-hotwax `v1.8.0`, shopify-darpan `v0.16.0`, netsuite-darpan
    `v0.12.0`, database-darpan `v0.4.4`, moqui-gql `v1.2.0`, moqui-jexl `v0.2.3`, moqui-sftp `v1.0.3`.
- `drpn-ai/darpan-docker-config` `v3.9.4`: `docker/prod/Dockerfile` moves `DARPAN_REF` and `DARPAN_AGENT_REF`.

## User-visible changes

- **Re-check all finishes on big statements.** "Re-check all" now sends at most 100 orders a run. A statement with
  hundreds of open findings is re-checked in several short runs instead of one NetSuite query that timed out
  (gorjana R1 December, ~490 orders) (DRP-236).
- **Feedback is read.** A note sent from a finding's feedback bubble goes to the feedback agent when the tenant has the
  agent switched on. The agent sorts it, names the cause it points at, summarises it and drafts an answer for staff. A
  note that asks for a change becomes one brain change ticket. It never answers the sender and never applies a change
  (DAR-BE-467).

## Operator-visible changes

- New hourly job `process_PendingFeedback_hourly` (minute 7) re-hands recent unread notes of agent-on tenants: 5 a
  tenant, 25 a run. It ships unpaused in the upgrade data.
- `AuditFindingFeedback` gains the agent's read (sort, cause, summary, draft, ticket); Moqui's add-missing creates the
  columns at boot. `darpan-admin feedback` lists them.
- darpan-agent `0.8.2`: role `FEEDBACK_TRIAGE`, prompt `feedback-triage`, service `triage#Feedback`; its worst case is
  reserved on the tenant's daily budget.
- The agent's card goes to the feedback chat space; prod's `feedback.chat.webhookUrl` is still unset, so cards reach no
  one until it is set (DAR-BE-361).

## Upgrade data

- `data/upgrade-data.xml`: one record, the `process_PendingFeedback_hourly` ServiceJob (from `AuditSeedData.xml`).
  Loaded by the boot's upgrade-data load; no migration.

## Verification

- Focused backend and darpan-agent suites green in an isolated clone (`release-checklist.md`). No UAT step.

## Deferred items

- UAT test of both items (UAT paused by the spend limit).
- `feedback.chat.webhookUrl` on prod (UAT first, DAR-BE-361).

## Rollback or fallback notes

- Deploy `prod-v3.9.3` again with `deploy.sh prod --tag <3.9.3 image tag>`. The new columns and the job stay; with
  darpan 3.9.3 the job's service does not exist, so pause `process_PendingFeedback_hourly` first.
