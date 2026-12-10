package darpan.query

import darpan.audit.AuditDigestSupport
import darpan.common.TransactionDetachSupport
import darpan.facade.common.SharedConfigAccessSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.notification.TenantNotificationSupport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.moqui.jexl.script.ReadSpec
import org.moqui.jexl.script.ScriptBodyStore

import java.sql.Timestamp

/**
 * DAR-BE-334. The facade behind facade.TenantScriptFacadeServices: the active tenant's queries (a read over kept data
 * plus a JEXL script, profile QUERY) and their schedules (moqui-jexl deployments with email and chat deliveries). Every
 * read and write names the active tenant; writing and running need tenant edit access, scheduling needs tenant admin
 * (it sends the tenant's data out by email). moqui-jexl stores and runs; Darpan scopes.
 */
class TenantQuerySupport {
    /** What Preview send says when the insight's script returns nothing (shown as is on the Insight page). */
    static final String NOTHING_TO_SEND = "Nothing to send: the insight returned nothing."
    static final String PROFILE = "QUERY"
    static final String JEXL = "moqui.jexl.ScriptServices"
    /** Email addresses one schedule may send to (to + cc). */
    static final int MAX_RECIPIENTS = 50

    /** Every read here names the active tenant, or a schedule or query already checked as the tenant's (deliveries carry
     *  no tenant), or reads the owner's own membership rows. */
    private static def unscoped(def ec, String entityName) {
        return TenantScopedFinder.findGlobalUnscoped(ec, entityName,
                "DAR-BE-334 queries: conditioned on the active tenant, a row already checked as the tenant's, or the owner's membership")
    }

    // ---- queries

    private static Map toQueryMap(def ec, def row) {
        return [tenantQueryId: row.userScriptId, queryName: row.scriptName, description: row.description, readSpecJson: row.readSpecJson,
                scriptBody: scriptText(ec, row), isActive: row.isActive, ownerUserId: row.ownerUserId, readText: readText(row.readSpecJson as String),
                lastUpdatedStamp: row.lastUpdatedStamp]
    }

    /** DAR-BE-466: the script's text from its file; one unreadable file shows that insight empty (and is logged), not the whole list gone. */
    private static String scriptText(def ec, def row) {
        try {
            return ScriptBodyStore.read(ec, (Map) row)
        } catch (IllegalStateException e) {
            ec.logger.error("Insight ${row.userScriptId}: ${e.message}".toString())
            return null
        }
    }

    static List<Map> listQueries(def ec, String tenantId) {
        return unscoped(ec, "jexl.script.UserScript").condition("companyUserGroupId", tenantId).orderBy("scriptName")
                .useCache(false).list().collect { toQueryMap(ec, it) }
    }

    /** The tenant's query row, or null (another tenant's reads as not found). */
    private static def ownQuery(def ec, String tenantId, String tenantQueryId) {
        if (!tenantQueryId) return null
        def row = unscoped(ec, "jexl.script.UserScript").condition("userScriptId", tenantQueryId).useCache(false).one()
        return row?.companyUserGroupId == tenantId ? row : null
    }

    /** A query a schedule runs sends what it computes to the schedule's addresses: changing or deleting it needs tenant admin. */
    private static boolean scheduledNeedsAdmin(def ec, String tenantId, String tenantQueryId) {
        if (!tenantQueryId) return false
        boolean scheduled = unscoped(ec, "jexl.script.UserScriptDeployment").condition("userScriptId", tenantQueryId)
                .condition("companyUserGroupId", tenantId).useCache(false).count() > 0
        if (scheduled && !TenantAccessSupport.isTenantAdminLive(ec, tenantId)) {
            ec.message.addError("This insight has a schedule that sends its answer out, so changing or deleting it needs tenant-admin access.")
            return true
        }
        return false
    }

    static Map saveQuery(def ec, String tenantId, Map p) {
        String id = (p.tenantQueryId as String)?.trim() ?: null
        if (id && ownQuery(ec, tenantId, id) == null) { ec.message.addError("Insight '${id}' was not found."); return null }
        if (scheduledNeedsAdmin(ec, tenantId, id)) return null
        String name = (p.queryName as String)?.trim()
        if (!name) { ec.message.addError("An insight needs a name."); return null }
        def clash = unscoped(ec, "jexl.script.UserScript").condition("companyUserGroupId", tenantId).useCache(false).list()
                .find { it.userScriptId != id && (it.scriptName as String)?.trim()?.equalsIgnoreCase(name) }
        if (clash != null) { ec.message.addError("An insight named '${name}' already exists."); return null }
        Map out = ec.service.sync().name("${JEXL}.store#UserScript").parameters([userScriptId: id, scriptName: name, description: p.description,
                scriptProfile: PROFILE, scriptBody: p.scriptBody, readSpecJson: p.readSpecJson ?: null, sampleInputJson: p.sampleInputJson,
                isActive: p.isActive == false ? "N" : "Y", ownerFields: [companyUserGroupId: tenantId]]).call()
        if (ec.message.hasError()) return null
        return [query: toQueryMap(ec, ownQuery(ec, tenantId, out.userScriptId as String)), notes: out.notes]
    }

    /**
     * DRP-187: a moqui-jexl service that starts a script, called outside the caller's transaction. Moqui's /rpc/json
     * transition (moqui-runtime webroot rpc.xml) begins one around every call, and moqui-jexl refuses to start a script
     * inside an open transaction; the caller's is resumed for the reply.
     */
    private static Map runScript(def ec, String verbNoun, Map params) {
        return (Map) TransactionDetachSupport.runDetachedFromCallerTransaction(ec) { ->
            ec.service.sync().name("${JEXL}.${verbNoun}").parameters(params).call()
        }
    }

    static Map runQuery(def ec, String tenantId, Map p) {
        String id = (p.tenantQueryId as String)?.trim() ?: null
        if (id && ownQuery(ec, tenantId, id) == null) { ec.message.addError("Insight '${id}' was not found."); return null }
        Map params = [scriptProfile: PROFILE, ownerKey: tenantId]
        // NOTE: given a userScriptId, moqui-jexl runs the SAVED body; a draft (a body given) runs as itself, scoped by ownerKey
        if (id && p.scriptBody == null) params.userScriptId = id
        if (p.scriptBody != null) params.scriptBody = p.scriptBody
        if (p.readSpecJson != null) params.readSpecJson = p.readSpecJson
        if (!id && p.scriptBody == null) { ec.message.addError("Write a script, or choose a saved insight."); return null }
        Map out = runScript(ec, "run#UserScript", params)
        if (ec.message.hasError()) return null
        Map normalized = (Map) out.normalizedResult ?: [:]
        // DAR-UI-188: a play gives the entire result, every row of every file (the sandbox's limits already bound it)
        List files = ((List<Map>) (normalized.files ?: [])).collect { Map f ->
            [name: f.name, columns: f.columns, rowCount: ((List) f.rows)?.size() ?: 0, rows: (List) f.rows ?: []]
        }
        return [ok: out.ok, summary: normalized.summary, files: files, data: normalized.data, nothing: normalized.nothing == true,
                invalid: normalized.invalid == true ? normalized.message : null, readCounts: out.readCounts, units: out.units,
                elapsedMs: out.elapsedMs, logs: out.logs, error: out.error,
                readText: readText((p.readSpecJson ?: (id ? ownQuery(ec, tenantId, id)?.readSpecJson : null)) as String)]
    }

    static void deleteQuery(def ec, String tenantId, String tenantQueryId) {
        def row = ownQuery(ec, tenantId, tenantQueryId)
        if (row == null) { ec.message.addError("Insight '${tenantQueryId}' was not found."); return }
        if (scheduledNeedsAdmin(ec, tenantId, tenantQueryId)) return
        unscoped(ec, "jexl.script.UserScriptDeployment").condition("userScriptId", tenantQueryId).useCache(false).list().each { d ->
            unscoped(ec, "jexl.script.UserScriptDeploymentDelivery").condition("scriptDeploymentId", d.scriptDeploymentId).deleteAll()
            d.delete()
        }
        row.delete()
        ScriptBodyStore.delete(ec, (Map) row)
    }

    // ---- schedules

    private static def ownSchedule(def ec, String tenantId, String scheduleId) {
        if (!scheduleId) return null
        def row = unscoped(ec, "jexl.script.UserScriptDeployment").condition("scriptDeploymentId", scheduleId).useCache(false).one()
        return row?.companyUserGroupId == tenantId ? row : null
    }

    /** The tenant's audit, or null (another tenant's reads as not found). */
    private static def ownAudit(def ec, String tenantId, String auditId) {
        if (!auditId || !tenantId) return null
        return TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.Audit", "auditId", auditId, tenantId,
                "DAR-BE-449: the audit a query schedule runs after, compared to the active tenant")
    }

    /** The tenant's automation, or null (another tenant's reads as not found). */
    private static def ownAutomation(def ec, String tenantId, String automationId) {
        if (!automationId || !tenantId) return null
        return TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.reconciliation.ReconciliationAutomation", "automationId", automationId,
                tenantId, "DAR-BE-452: the automation a query schedule runs after, compared to the active tenant")
    }

    private static Map toScheduleMap(def ec, def row) {
        List deliveries = unscoped(ec, "jexl.script.UserScriptDeploymentDelivery").condition("scriptDeploymentId", row.scriptDeploymentId)
                .orderBy("deliverySeqId").useCache(false).list()
        Map email = null, chat = null, webhook = null
        List outcomes = []
        deliveries.each { d ->
            Map params = d.parametersJson ? (Map) new JsonSlurper().parseText(d.parametersJson as String) : [:]
            if (d.deliveryServiceName == QueryDelivery.EMAIL_SERVICE) email = [to: params.toAddresses, cc: params.ccAddresses]
            if (d.deliveryServiceName == QueryDelivery.CHAT_SERVICE) chat = [chatSpaceId: params.chatSpaceId]
            // DAR-BE-458: ids and the stamp only; the connection's sign-in stays on the connection
            if (d.deliveryServiceName == QueryDelivery.WEBHOOK_SERVICE) webhook = params
            String kind = d.deliveryServiceName == QueryDelivery.EMAIL_SERVICE ? "email" : d.deliveryServiceName == QueryDelivery.WEBHOOK_SERVICE ? "webhook" : "chat"
            outcomes << [kind: kind, lastOutcome: d.lastOutcome, lastMessage: d.lastMessage]
        }
        def owner = row.ownerUserId ? unscoped(ec, "moqui.security.UserAccount").condition("userId", row.ownerUserId).useCache(true).one() : null
        // DAR-BE-449/452: an after-run schedule shows its audit or automation, not the cron that never comes due
        String tenantId = row.companyUserGroupId as String
        String afterAuditId = row.afterAuditId as String
        String afterAutomationId = row.afterAutomationId as String
        boolean timed = !afterAuditId && !afterAutomationId && row.cronExpression != QueryAfterRun.NEVER_CRON
        return [scheduleId: row.scriptDeploymentId, tenantQueryId: row.userScriptId, cronExpression: timed ? row.cronExpression : null,
                afterAuditId: afterAuditId, afterAuditName: afterAuditId ? ownAudit(ec, tenantId, afterAuditId)?.auditName : null,
                afterAutomationId: afterAutomationId,
                afterAutomationName: afterAutomationId ? ownAutomation(ec, tenantId, afterAutomationId)?.automationName : null,
                afterRunDay: timed ? null : row.afterRunDay, timeZone: row.timeZone,
                isActive: row.isActive, ownerUserId: row.ownerUserId, ownerName: owner?.userFullName ?: owner?.username,
                emailTo: email?.to, emailCc: email?.cc, chatSpaceId: chat?.chatSpaceId, webhook: webhook,
                recipientCount: QueryDelivery.emailRecipients(ec, row.scriptDeploymentId as String).size(),
                nextRunDate: row.nextRunDate, lastRunDate: row.lastRunDate, lastRunStatus: row.lastRunStatus, lastRunMessage: row.lastRunMessage,
                deliveries: outcomes]
    }

    static List<Map> listSchedules(def ec, String tenantId, String tenantQueryId) {
        def find = unscoped(ec, "jexl.script.UserScriptDeployment").condition("companyUserGroupId", tenantId).useCache(false)
        if (tenantQueryId) find.condition("userScriptId", tenantQueryId)
        return find.list().collect { toScheduleMap(ec, it) }
    }

    /**
     * When a schedule runs is one trigger: a time (dailyAt or cronExpression), afterAuditId (DAR-BE-449) or afterAutomationId
     * (DAR-BE-452). A save that sends one replaces the stored trigger (the other after-id and the time cleared); a save that
     * sends none keeps the stored one (DAR-BE-452: the schedule popup sends only where it goes and whether it is on).
     */
    static Map saveSchedule(def ec, String tenantId, Map p) {
        String scheduleId = (p.scheduleId as String)?.trim() ?: null
        def existing = scheduleId ? ownSchedule(ec, tenantId, scheduleId) : null
        if (scheduleId && existing == null) { ec.message.addError("Schedule '${scheduleId}' was not found."); return null }
        if (ownQuery(ec, tenantId, p.tenantQueryId as String) == null) { ec.message.addError("Insight '${p.tenantQueryId}' was not found."); return null }
        String cron = (p.cronExpression as String)?.trim() ?: null
        String dailyAt = (p.dailyAt as String)?.trim() ?: null
        String afterAuditId = (p.afterAuditId as String)?.trim() ?: null
        String afterAutomationId = (p.afterAutomationId as String)?.trim() ?: null
        if ([afterAuditId, afterAutomationId, cron ?: dailyAt].count { it } > 1) {
            ec.message.addError("Run it after an audit, after a routine or at a time: choose one."); return null
        }
        // DAR-BE-463: goes with the after-run trigger it is sent beside, and is kept with a kept one
        String afterRunDay = QueryAfterRun.runDays(p.afterRunDay as String)
        if (afterRunDay == "") {
            ec.message.addError("${p.afterRunDay} is not a day: name them from ${QueryAfterRun.DAYS.join(', ')}."); return null
        }
        boolean keep = existing != null && !(afterAuditId || afterAutomationId || cron || dailyAt)
        if (keep) {
            afterAuditId = existing.afterAuditId as String
            afterAutomationId = existing.afterAutomationId as String
            afterRunDay = existing.afterRunDay as String
            if (!afterAuditId && !afterAutomationId && existing.cronExpression != QueryAfterRun.NEVER_CRON) cron = existing.cronExpression as String
        } else if (afterAuditId && ownAudit(ec, tenantId, afterAuditId) == null) {
            ec.message.addError("Audit '${afterAuditId}' was not found."); return null
        } else if (afterAutomationId && ownAutomation(ec, tenantId, afterAutomationId) == null) {
            ec.message.addError("Routine '${afterAutomationId}' was not found."); return null
        }
        boolean afterRun = afterAuditId || afterAutomationId
        if (!afterRun) afterRunDay = null
        // an after-run schedule runs when its run is done; its stored cron never comes due
        if (afterRun) cron = QueryAfterRun.NEVER_CRON
        if (!cron && dailyAt) {
            def m = dailyAt =~ /^(\d{1,2}):(\d{2})$/
            if (!m.matches() || (m.group(1) as int) > 23 || (m.group(2) as int) > 59) { ec.message.addError("Daily time must be HH:mm."); return null }
            cron = "0 ${m.group(2) as int} ${m.group(1) as int} * * ?".toString()
        }
        if (!cron) { ec.message.addError("Choose when the schedule runs."); return null }
        // A run that already made a kept after-run trigger due still sends after this save.
        Timestamp pending = keep && afterRun && existing.nextRunDate != null &&
                ((Timestamp) existing.nextRunDate).before(Timestamp.valueOf("2098-01-01 00:00:00")) ? (Timestamp) existing.nextRunDate : null
        List deliveries = []
        if (p.emailTo) deliveries << [deliveryServiceName: QueryDelivery.EMAIL_SERVICE, parameters: [toAddresses: p.emailTo, ccAddresses: p.emailCc ?: null]]
        if (p.chatSpaceId) deliveries << [deliveryServiceName: QueryDelivery.CHAT_SERVICE, parameters: [chatSpaceId: p.chatSpaceId]]
        // DAR-BE-458: a save that does not name the webhook keeps the stored one (the app's schedule popup sends only email
        // and chat); an empty map removes it.
        Map webhook = p.webhook instanceof Map ? (Map) p.webhook : (p.webhook == null && existing != null ? storedWebhook(ec, scheduleId) : null)
        if (p.webhook != null && !(p.webhook instanceof Map)) {
            ec.message.addError("The webhook is a map: destinationId, the connection's id, and an optional stamp."); return null
        }
        if (webhook) {
            Map params = webhookParameters(webhook)
            String problem = QueryDelivery.stampProblem(params.stamp) ?: QueryDelivery.webhookTarget(ec, tenantId, params).error
            if (problem) { ec.message.addError(problem); return null }
            deliveries << [deliveryServiceName: QueryDelivery.WEBHOOK_SERVICE, parameters: params]
        }
        if (!deliveries) { ec.message.addError("Send it somewhere: an email address, a chat space or a webhook."); return null }
        if (p.chatSpaceId) {
            def space = ownChatSpace(ec, tenantId, p.chatSpaceId as String)
            if (space == null) { ec.message.addError("Chat space ${p.chatSpaceId} was not found."); return null }
            if (space.isActive == "N") { ec.message.addError("Chat space '${space.spaceName}' is switched off."); return null }
        }
        List<String> addresses = ((p.emailTo ?: "") + "," + (p.emailCc ?: "")).toString().split(/[\s,;]+/).findAll { it } as List<String>
        // DAR-UI-181: every address an address; the mail service only checked that To was not blank.
        String notAnAddress = addresses.find { !AuditDigestSupport.emailsOf(it) }
        if (notAnAddress) { ec.message.addError("${notAnAddress} is not an email address."); return null }
        if (addresses.size() > MAX_RECIPIENTS) {
            ec.message.addError("A schedule sends to at most ${MAX_RECIPIENTS} addresses; this one names ${addresses.size()}.".toString()); return null
        }
        Map out = ec.service.sync().name("${JEXL}.store#UserScriptDeployment").parameters([scriptDeploymentId: scheduleId,
                userScriptId: p.tenantQueryId, cronExpression: cron, timeZone: TenantNotificationSupport.resolveTenantZone(ec, tenantId).id,
                isActive: p.isActive == true || p.isActive == "Y" ? "Y" : "N", deliveries: deliveries,
                ownerFields: [companyUserGroupId: tenantId]]).call()
        if (ec.message.hasError()) return null
        // Not ownerFields: those never change once stored, and a schedule may switch between a time and a run.
        def stored = ownSchedule(ec, tenantId, out.scriptDeploymentId as String)
        if (afterRun || stored.afterAuditId || stored.afterAutomationId) {
            stored.set("afterAuditId", afterAuditId)
            stored.set("afterAutomationId", afterAutomationId)
            stored.set("afterRunDay", afterRunDay)
            if (afterRun) stored.set("nextRunDate", stored.isActive == "Y" ? pending : null)
            stored.update()
        }
        return [schedule: toScheduleMap(ec, stored)]
    }

    /** DAR-BE-458. A webhook's stored parameters, kept to what it uses: the destination, the one connection id key, the stamp. Pure. */
    static Map webhookParameters(Map webhook) {
        Set<String> keep = (["destinationId", "stamp"] + SharedConfigAccessSupport.CONFIG_TYPE_REGISTRY.values()*.pkField) as Set<String>
        return webhook.findAll { k, v -> k in keep && v != null && v != "" }.collectEntries { k, v -> [(k as String): v instanceof String ? v.trim() : v] }
    }

    private static Map storedWebhook(def ec, String scheduleId) {
        def row = unscoped(ec, "jexl.script.UserScriptDeploymentDelivery").condition("scriptDeploymentId", scheduleId)
                .condition("deliveryServiceName", QueryDelivery.WEBHOOK_SERVICE).useCache(false).list().find()
        return row?.parametersJson ? (Map) new JsonSlurper().parseText(row.parametersJson as String) : null
    }

    static Map runSchedule(def ec, String tenantId, String scheduleId, boolean send) {
        def row = ownSchedule(ec, tenantId, scheduleId)
        if (row == null) { ec.message.addError("Schedule '${scheduleId}' was not found."); return null }
        if (!send) {
            // A preview is any tenant admin's: the schedule's saved query runs as the caller and nothing is sent
            // (moqui-jexl's own preview is the owner's only).
            Map run = runQuery(ec, tenantId, [tenantQueryId: row.userScriptId])
            if (run == null) return null
            Map schedule = toScheduleMap(ec, row)
            String where = sendsToText(ec, tenantId, schedule)
            String status = run.error ? ((Map) run.error).kind as String : (run.nothing ? "NOTHING_TO_SEND" : "PREVIEW")
            String message = run.error ? ((Map) run.error).message as String
                    : (run.nothing ? NOTHING_TO_SEND : "Preview only: nothing was sent. It would go to ${where}.".toString())
            return [status: status, message: message, result: [summary: run.summary, files: run.files], readCounts: run.readCounts]
        }
        Map out = runScript(ec, "run#UserScriptDeployment", [scriptDeploymentId: scheduleId, deliver: send])
        if (ec.message.hasError()) return null
        return [status: out.status, message: out.message, result: out.normalizedResult, readCounts: out.readCounts, deliveries: out.deliveries]
    }

    /** The tenant's chat space, or null. By its key, the tenant compared here: Moqui drops a condition beside a full key. */
    private static def ownChatSpace(def ec, String tenantId, String chatSpaceId) {
        if (!chatSpaceId) return null
        def space = unscoped(ec, "darpan.reconciliation.TenantChatSpace").condition("chatSpaceId", chatSpaceId).useCache(false).one()
        return space?.companyUserGroupId == tenantId ? space : null
    }

    private static String sendsToText(def ec, String tenantId, Map schedule) {
        List<String> parts = []
        int count = (schedule.recipientCount ?: 0) as int
        if (count) parts << "${count} email address${count == 1 ? '' : 'es'}".toString()
        if (schedule.chatSpaceId) {
            def space = ownChatSpace(ec, tenantId, schedule.chatSpaceId as String)
            parts << "the chat space ${space?.spaceName ?: schedule.chatSpaceId}".toString()
        }
        if (schedule.webhook) parts << "the destination ${(schedule.webhook as Map).destinationId}".toString()
        return parts ? parts.join(" and ") : "nowhere"
    }

    static void deleteSchedule(def ec, String tenantId, String scheduleId) {
        def row = ownSchedule(ec, tenantId, scheduleId)
        if (row == null) { ec.message.addError("Schedule '${scheduleId}' was not found."); return }
        unscoped(ec, "jexl.script.UserScriptDeploymentDelivery").condition("scriptDeploymentId", scheduleId).deleteAll()
        row.delete()
    }

    // ---- notification routes (DAR-UI-123): a schedule's chat delivery is one route

    private static List chatDeliveries(def ec, String scheduleId) {
        return unscoped(ec, "jexl.script.UserScriptDeploymentDelivery").condition("scriptDeploymentId", scheduleId)
                .condition("deliveryServiceName", QueryDelivery.CHAT_SERVICE).useCache(false).list()
    }

    private static String spaceOf(def delivery) {
        return delivery?.parametersJson ? ((Map) new JsonSlurper().parseText(delivery.parametersJson as String)).chatSpaceId as String : null
    }

    /** One route per schedule that posts to chat: {sourceType: SCRIPT, sourceId, label, when, paused, chatSpaceId}. */
    static List<Map> chatRoutes(def ec, String tenantId) {
        List queries = unscoped(ec, "jexl.script.UserScript").condition("companyUserGroupId", tenantId).useCache(false).list()
        List<Map> out = []
        unscoped(ec, "jexl.script.UserScriptDeployment").condition("companyUserGroupId", tenantId).orderBy("scriptDeploymentId")
                .useCache(false).list().each { d ->
            def chat = chatDeliveries(ec, d.scriptDeploymentId as String)[0]
            if (chat == null) return
            String daily = darpan.audit.AuditSchedule.timeOf(d.cronExpression as String)
            // DAR-BE-449/452: "After <audit or automation name>"
            String afterRun = d.afterAuditId ? (ownAudit(ec, tenantId, d.afterAuditId as String)?.auditName ?: d.afterAuditId) :
                    d.afterAutomationId ? (ownAutomation(ec, tenantId, d.afterAutomationId as String)?.automationName ?: d.afterAutomationId) : null
            out << [sourceType: "SCRIPT", sourceId: d.scriptDeploymentId, label: queries.find { it.userScriptId == d.userScriptId }?.scriptName ?: d.userScriptId,
                    when: whenWords(d.cronExpression as String, daily, afterRun, d.afterRunDay as String), paused: d.isActive != "Y", chatSpaceId: spaceOf(chat)]
        }
        return out
    }

    /**
     * "Daily 09:00", "Saturdays 09:00", "After Month close", "Mondays and Saturdays after Month close" (DAR-BE-463); null
     * for a cron the app does not write. Pure.
     */
    static String whenWords(String cron, String daily, String afterRun, String afterRunDays) {
        if (afterRun) return afterRunDays ? "${daysWords(afterRunDays)} after ${afterRun}".toString() : "After ${afterRun}".toString()
        if (daily) return "Daily ${daily}".toString()
        def weekly = (cron ?: "") =~ /^0 (\d{1,2}) (\d{1,2}) \? \* ([A-Z,]+)$/
        String days = weekly.matches() ? QueryAfterRun.runDays(weekly.group(3)) : null
        return days ? "${daysWords(days)} ${String.format('%02d:%02d', weekly.group(2) as int, weekly.group(1) as int)}".toString() : null
    }

    /** "MON,WED,FRI" -> "Mondays, Wednesdays and Fridays". */
    private static String daysWords(String days) {
        List<String> names = days.split(",").collect {
            java.time.DayOfWeek.of(QueryAfterRun.DAYS.indexOf(it) + 1).getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH) + "s"
        }
        return names.size() == 1 ? names[0] : names[0..-2].join(", ") + " and " + names[-1]
    }

    /** How many of the tenant's schedules post to this chat space. */
    static int chatScheduleCount(def ec, String tenantId, String chatSpaceId) {
        return chatRoutes(ec, tenantId).count { it.chatSpaceId == chatSpaceId } as int
    }

    /** Moves a schedule's chat delivery to another space. A schedule that only posts to chat must post somewhere. */
    static void moveChatRoute(def ec, String tenantId, String scheduleId, String chatSpaceId) {
        if (ownSchedule(ec, tenantId, scheduleId) == null) { ec.message.addError("Schedule ${scheduleId} was not found."); return }
        def chat = chatDeliveries(ec, scheduleId)[0]
        if (chat == null) { ec.message.addError("Schedule ${scheduleId} does not post to chat."); return }
        if (!chatSpaceId) { ec.message.addError("An insight schedule needs a space. Switch it off instead."); return }
        Map params = chat.parametersJson ? new LinkedHashMap((Map) new JsonSlurper().parseText(chat.parametersJson as String)) : [:]
        params.chatSpaceId = chatSpaceId
        chat.set("parametersJson", JsonOutput.toJson(params))
        chat.update()
    }

    // ---- moqui-jexl owner check (jexl_owner_check_service)

    /** Why this owner may no longer run a tenant's schedule (not an active member, or no longer its admin), or null. */
    static String ownerProblem(def ec, String userId, String tenantId) {
        if (!userId || !tenantId) return "The schedule has no owner or tenant."
        Timestamp now = ec.user.nowTimestamp
        Closure<Boolean> current = { def m -> (m.fromDate == null || !((Timestamp) m.fromDate).after(now)) && (m.thruDate == null || ((Timestamp) m.thruDate).after(now)) }
        // The one admin-flag source (DAR-BE-417). Every Darpan admin group passes, Moqui ADMIN included: the set isTenantAdmin
        // lets save a schedule, so a schedule an admin may save is not switched off at its first run (OC-417b, Aditi 2026-11-29).
        if (TenantAccessSupport.adminFlagsFor(ec, userId).darpanAdmin == true) return null
        boolean member = unscoped(ec, "moqui.security.UserGroupMember").condition([userId: userId, userGroupId: tenantId])
                .useCache(false).list().any(current)
        if (!member) return "The owner is no longer a member of ${tenantId}."
        boolean admin = unscoped(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME)
                .condition([tenantUserGroupId: tenantId, userId: userId, permissionUserGroupId: TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID])
                .useCache(false).list().any(current)
        return admin ? null : "The owner is no longer an admin of ${tenantId}, so they can no longer send its data out."
    }

    // ---- the read in words

    static String readText(String readSpecJson) {
        if (!readSpecJson) return null
        ReadSpec spec
        try { spec = ReadSpec.parse(readSpecJson) } catch (ReadSpec.Invalid ignored) { return null }
        return spec.inputs.collect { ReadSpec.Input i ->
            List<String> parts = []
            String what = i.source == "dataset" ? "dataset ${i.raw.datasetId}" : i.source == "runResult" ? "the newest result of saved run ${i.raw.savedRunId}" :
                    i.source == "auditFindings" ? "the findings of audit ${i.raw.auditId}" :
                    i.source == "auditReport" ? "the ${i.raw.part} of audit ${i.raw.auditId}'s latest morning" : i.source
            parts << "Reads ${what}".toString()
            if (i.window) parts << "last ${i.window.lastDays} days".toString()
            if (i.where) parts << whereText(i.where)
            if (i.groupBy) parts << "by ${i.groupBy.join(', ')}".toString()
            int n = i.fields.size() + i.measures.size()
            parts << "${n} field${n == 1 ? '' : 's'}".toString()
            return parts.join(", ")
        }.join("; ")
    }

    private static String whereText(Map where) {
        if (where.containsKey("and")) return ((List<Map>) where.and).collect { whereText(it) }.join(" and ")
        if (where.containsKey("or")) return "(" + ((List<Map>) where.or).collect { whereText(it) }.join(" or ") + ")"
        Map words = ["equals": "=", "not-equals": "≠", "less": "<", "greater": ">", "less-equals": "≤", "greater-equals": "≥", "in": "in",
                     "not-in": "not in", "between": "between", "like": "like", "not-like": "not like", "is-null": "is empty", "is-not-null": "is set"]
        String op = words[where.op] ?: where.op
        if (where.op in ["is-null", "is-not-null"]) return "${where.field} ${op}".toString()
        Object v = where.value instanceof List ? ((List) where.value).join(", ") : where.value
        return "${where.field} ${op} ${v}".toString()
    }
}
