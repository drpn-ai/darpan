package darpan.reconciliation.notification

import darpan.common.DarpanEntityConstants
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.facade.reconciliation.ExchangePairVerificationSupport
import darpan.facade.reconciliation.MissingDiffVerificationSupport
import darpan.facade.reconciliation.RebuiltReturnPairingSupport
import darpan.facade.reconciliation.ReturnPresenceVerificationSupport
import darpan.facade.reconciliation.RunObservability
import darpan.ops.ErrorChatSupport
import darpan.reconciliation.core.ReconciliationServices
import groovy.json.JsonOutput
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.net.URI
import java.time.ZoneId
import java.time.ZonedDateTime
import java.net.URLEncoder
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets

class TenantNotificationSupport {
    static final String GOOGLE_CHAT_HOST = "chat.googleapis.com"
    static final String SLACK_WEBHOOK_HOST = "hooks.slack.com"
    /**
     * DarpanChatProvider enum ids. A space with a null provider is Google Chat: every row written
     * before Slack support predates the column, and resolving null here rather than backfilling the
     * table is what lets the feature ship without a required data migration.
     */
    static final String PROVIDER_GOOGLE = "CHAT_PROV_GOOGLE"
    static final String PROVIDER_SLACK = "CHAT_PROV_SLACK"
    /** How a destination is actually reached — a Slack space can be either. */
    static final String DELIVERY_WEBHOOK = "WEBHOOK"
    static final String DELIVERY_SLACK_BOT = "SLACK_BOT"
    static final String APP_BASE_URL_ENV = "DARPAN_APP_BASE_URL"
    static final String APP_BASE_URL_PROPERTY = "darpan.app.baseUrl"
    // Audit H11.2 — DEFAULT_APP_BASE_URL was 'https://hotwax-darpan-dev.web.app', meaning every prod
    // deployment that forgot to set DARPAN_APP_BASE_URL / darpan.app.baseUrl silently routed Google
    // Chat notification deep-links to the DEV environment. There is no safe production default — we
    // now treat 'no resolved base URL' as a hard fail at link-build time (buildRunResultUrl returns
    // null and the caller suppresses the chat link rather than sending the wrong URL).
    static final String DEFAULT_APP_BASE_URL = null

    private static final Logger logger = LoggerFactory.getLogger(TenantNotificationSupport.class)
    private static Closure deliveryHook = null

    static void setDeliveryHook(Closure hook) {
        deliveryHook = hook
    }

    static void resetDeliveryHook() {
        deliveryHook = null
    }

    /** Restores every process-global seam to its default (DAR-OPS-026 shared-Moqui harness). */
    static void resetForTests() {
        resetDeliveryHook()
    }

    /**
     * Normalizes a stored provider id. Null/blank is Google Chat — see PROVIDER_GOOGLE. An
     * unrecognized value is returned as-is so validation and delivery can fail closed on it rather
     * than silently posting it somewhere.
     */
    static String resolveChatProvider(Object rawProvider) {
        return ((rawProvider)?.toString()?.trim()) ?: PROVIDER_GOOGLE
    }

    /**
     * The webhook URL for a chat-space row, whichever column currently holds it.
     *
     * <p>webhookUrl is the field going forward; googleChatWebhookUrl is the pre-Slack column kept one
     * release. Reading the new column first and falling back means a deployment whose
     * migrate#ChatSpaceWebhookUrls has not run yet keeps delivering normally instead of resolving
     * every space to "not configured" and going silent.</p>
     */
    static String resolveWebhookUrl(def spaceRow) {
        if (spaceRow == null) return null
        return ((spaceRow.webhookUrl)?.toString()?.trim()) ?:
                ((spaceRow.googleChatWebhookUrl)?.toString()?.trim())
    }

    /**
     * Validates a webhook URL against the pin for its provider. Blank returns null (no error), the
     * same contract the Google-only validator has always had — "required" is enforced by the caller.
     *
     * <p>An unknown provider is an error, not a pass-through: these host pins are the SSRF control
     * on a tenant-admin-supplied URL, so a provider with no pin must never reach delivery.</p>
     */
    static String validateWebhookUrl(Object rawProvider, Object rawWebhookUrl) {
        String provider = resolveChatProvider(rawProvider)
        if (provider == PROVIDER_SLACK) return validateSlackWebhookUrl(rawWebhookUrl)
        if (provider == PROVIDER_GOOGLE) return validateGoogleChatWebhookUrl(rawWebhookUrl)
        return "Unknown chat provider '${provider}'.".toString()
    }

    /**
     * The URI of a webhook URL that must parse, use https and sit on its provider's one host, or the sentence that says
     * which of those it fails ("<provider> webhook URL is invalid." / "… must use https." / "… must use <host>.").
     */
    private static Map<String, Object> pinnedHttpsUri(String webhookUrl, String provider, String host) {
        URI uri
        try {
            uri = URI.create(webhookUrl)
        } catch (Exception ignored) {
            return [error: "${provider} webhook URL is invalid.".toString()]
        }
        if (uri.scheme != "https") return [error: "${provider} webhook URL must use https.".toString()]
        if (uri.host != host) return [error: "${provider} webhook URL must use ${host}.".toString()]
        return [uri: uri]
    }

    static String validateSlackWebhookUrl(Object rawWebhookUrl) {
        String webhookUrl = ((rawWebhookUrl)?.toString()?.trim())
        if (!webhookUrl) return null

        Map<String, Object> pinned = pinnedHttpsUri(webhookUrl, "Slack", SLACK_WEBHOOK_HOST)
        if (pinned.error) return (String) pinned.error
        URI uri = (URI) pinned.uri
        if (!uri.path?.startsWith("/services/")) {
            return "Slack webhook URL must target a Slack incoming webhook endpoint."
        }
        // /services/T00000000/B00000000/<secret> — a URL truncated on paste still passes the prefix
        // check above and then fails only at delivery time, hours later, with nothing in the UI.
        List<String> pathSegments = uri.path.substring("/services/".length()).split("/").findAll { it } as List<String>
        if (pathSegments.size() < 3) {
            return "Slack webhook URL is incomplete. Copy the whole URL from the Slack app's Incoming Webhooks page."
        }
        return null
    }

    static String validateGoogleChatWebhookUrl(Object rawWebhookUrl) {
        String webhookUrl = ((rawWebhookUrl)?.toString()?.trim())
        if (!webhookUrl) return null

        Map<String, Object> pinned = pinnedHttpsUri(webhookUrl, "Google Chat", GOOGLE_CHAT_HOST)
        if (pinned.error) return (String) pinned.error
        URI uri = (URI) pinned.uri
        if (!uri.path?.startsWith("/v1/spaces/") || !uri.path?.endsWith("/messages")) {
            return "Google Chat webhook URL must target a Google Chat space messages endpoint."
        }
        String query = uri.rawQuery ?: ""
        if (!query.contains("key=") || !query.contains("token=")) {
            return "Google Chat webhook URL must include key and token query parameters."
        }
        return null
    }

    static Map<String, Object> notifyRunCompleted(def ec, Map<String, Object> runResult, boolean toClients = true) {
        Map<String, Object> context = new LinkedHashMap<String, Object>((runResult ?: [:]) as Map<String, Object>)
        String tenantId = ((context.companyUserGroupId)?.toString()?.trim())
        String resultId = ((context.reconciliationRunResultId)?.toString()?.trim())
        if (!tenantId) return [ok: true, attempted: false, skippedReason: "NO_TENANT"]
        if (!resultId) return [ok: true, attempted: false, skippedReason: "NO_RESULT_ID"]

        // Dedupe + tenant re-check read the trusted run-result row, not caller input.
        def resultRow = TenantScopedFinder.findGlobalUnscoped(ec,
                        DarpanEntityConstants.RECONCILIATION_RUN_RESULT,
                        "notify dedupe read keyed by run-result id — tenant re-checked against the row")
                ?.condition("reconciliationRunResultId", resultId)
                ?.useCache(false)?.one()
        if (resultRow == null) return [ok: true, attempted: false, skippedReason: "RESULT_NOT_FOUND"]
        if (((resultRow.companyUserGroupId)?.toString()?.trim()) != tenantId)
            return [ok: true, attempted: false, skippedReason: "TENANT_MISMATCH"]
        if (resultRow.notifiedDate != null) return [ok: true, attempted: false, skippedReason: "ALREADY_NOTIFIED"]

        Map<String, Object> resolution = resolveDestinationChatSpaces(
                ec, tenantId, ((context.chatSpaceId)?.toString()?.trim()), resultId)
        // DRP-196: an audit check's run (toClients false) tells no chat space and no subscriber; the audit's run update does (the
        // run email already skips an audit's automation). It still claims the run, drops its subscriptions and sends its
        // warnings to Darpan's alerts room.
        List<Map<String, Object>> destinations = toClients ? (List<Map<String, Object>>) resolution.destinations : []
        List subscriptionRows = (List) resolution.subscriptionRows
        // The card's words, built once whoever needs them first (a chat space, or the automation's run email).
        Map<String, Object> built = null
        Closure<Map<String, Object>> build = { ->
            if (built == null) {
                built = ((ec.service.sync()
                        .name("reconciliation.ReconciliationNotificationServices.build#RunCompletedPayload")
                        .parameters(context)
                        .disableAuthz()
                        .call()) ?: [:]) as Map<String, Object>
            }
            return built
        }
        if (!destinations) {
            boolean claimed = claimNotification(ec, resultId)
            // Terminal-state cleanup (review finding 1): the run is done either way once the claim is
            // won, so any subscription rows for it — even ones that resolved to nothing deliverable
            // (inactive/foreign space) — are stale and must not linger forever.
            if (claimed) {
                purgeRunSubscriptions(subscriptionRows, resultId)
                alertRunWarnings(ec, context, tenantId, resultId)
                emailRun(ec, context, tenantId, build)
            }
            return claimed ?
                    [ok: true, attempted: false, skippedReason: toClients ? "NO_DESTINATIONS" : "AUDIT_CHECK_RUN"] :
                    [ok: true, attempted: false, skippedReason: "ALREADY_NOTIFIED"]
        }
        // Atomic claim-then-deliver: the conditional update below (WHERE notifiedDate IS NULL) is the
        // race guard — two concurrent calls for the same run-result can both pass the read-only
        // ALREADY_NOTIFIED check above, but only one can win this claim. The loser reports
        // ALREADY_NOTIFIED without delivering. A failed delivery still consumes the claim (no
        // automatic retries) — same semantics as the prior post-delivery stamp.
        if (!claimNotification(ec, resultId)) return [ok: true, attempted: false, skippedReason: "ALREADY_NOTIFIED"]
        // Purge right after the claim is won — subscriptions are terminal-run scoped and every path
        // past this point (successful delivery or warn-only failure) equally means the run is done
        // being watched. Best-effort: never let a purge error take down a notification (or the run).
        purgeRunSubscriptions(subscriptionRows, resultId)

        Map<String, Object> payload = ((build.call().payload) ?: [:]) as Map<String, Object>

        int deliveredCount = 0
        int failedCount = 0
        for (Map<String, Object> destination : destinations) {
            String destinationProvider = resolveChatProvider(destination.chatProviderEnumId)
            try {
                // DAR-BE-108: one badge GIF per space per day; a later badge that day keeps its line.
                boolean badgeGif = StreakCelebrationSupport.isBadgeGif(payload) &&
                        !badgeGifSentToday(ec, tenantId, (String) destination.chatSpaceId)
                Map<String, Object> destinationPayload = StreakCelebrationSupport.isBadgeGif(payload) && !badgeGif ?
                        StreakCelebrationSupport.stripped(payload) : payload
                Map<String, Object> delivery = deliverToDestination(destination, destinationPayload)
                if (delivery.ok == true) {
                    deliveredCount++
                    if (badgeGif) stampBadgeGif(ec, tenantId, (String) destination.chatSpaceId)
                } else {
                    failedCount++
                    // providerMessage carries Slack's plain-text reason ("invalid_token",
                    // "no_service"), which is the only signal on that provider — it answers a dead
                    // webhook with HTTP 200 and reports the failure in the body.
                    logger.warn("{} run notification returned status {}{} for tenant {} result {} space {}",
                            destinationProvider, delivery.statusCode,
                            delivery.providerMessage ? " (${delivery.providerMessage})" : "",
                            tenantId, resultId, destination.spaceName)
                }
            } catch (Throwable t) {
                failedCount++
                logger.warn("{} run notification failed for tenant {} result {} space {}: {}",
                        destinationProvider, tenantId, resultId, destination.spaceName, t.message)
            }
        }
        // OC48: the client message counts the run's warnings and never quotes them. Their words go to Darpan's alerts room,
        // once per run (this call won the claim), so a warning still reaches someone who can act on it.
        alertRunWarnings(ec, context, tenantId, resultId)
        emailRun(ec, context, tenantId, build)
        return [ok: failedCount == 0, attempted: true, deliveredCount: deliveredCount, failedCount: failedCount]
    }

    /**
     * DAR-BE-451. An automation's run is emailed to the automation's recipients, once (the caller won the run's claim), with
     * the card's words (the voice lines and the warning count, never the chat-only Tenant and link lines) and the run's link.
     * A saved run played by hand carries no automationId, so it sends none. Best effort: RunEmailSupport never throws.
     */
    private static void emailRun(def ec, Map<String, Object> context, String tenantId, Closure<Map<String, Object>> build) {
        String automationId = ((context.automationId)?.toString()?.trim())
        if (!automationId) return
        RunEmailSupport.sendRun(ec, tenantId, automationId, false) { ->
            Map<String, Object> words = build.call()
            return [lines: words.emailLines, runUrl: words.resultUrl]
        }
    }

    /** The most warnings an alert quotes, and the most of each one (its first line) it carries. */
    private static final int ALERT_MAX_WARNINGS = 10
    private static final int ALERT_MAX_WARNING_CHARS = 300

    /**
     * OC48 (DAR-BE-378). A completed run's processing warnings, in their own words, to Darpan's alerts room
     * (errors.chat.webhookUrl, ErrorChatSupport.postAlertText): the tenant and the run, each warning's first line, and the
     * run's link. Never to a client room. The always-emitted audit notes are not warnings (partitionAuditNotes). The caller
     * has won the run's notification claim, so a run alerts once. Best effort: a failed alert is logged and never touches
     * the run's own notification.
     */
    private static void alertRunWarnings(def ec, Map<String, Object> context, String tenantId, String resultId) {
        try {
            List<String> warnings = partitionAuditNotes(context.processingWarnings).warnings
            // DAR-BE-415 (Aditi 2026-12-09: "unchecked records is a error and should be reported"): a PARTIAL run leads its alert
            // with one error line naming the run, the tenant and why (how many records, which lookup)
            List<String> unchecked = context.statusEnumId == RunObservability.STATUS_PARTIAL ?
                    ((context.uncheckedReasons ?: []) as List).collect { it?.toString() }.findAll { it } as List<String> : []
            if (context.statusEnumId == RunObservability.STATUS_PARTIAL && !unchecked) unchecked = ["The run left records unchecked."]
            if (!warnings && !unchecked) return
            String tenantLabel = ((context.companyLabel)?.toString()?.trim()) ?:
                    TenantAccessSupport.resolveTenantLabelForUserGroupId(ec, tenantId) ?: tenantId
            String runName = ((context.runName)?.toString()?.trim()) ?: ((context.savedRunId)?.toString()?.trim()) ?: resultId
            String partialLine = darpan.facade.reconciliation.PartialRunSupport.alertLine(tenantLabel, runName, unchecked)
            if (!warnings) {
                String url = buildRunResultUrl(ec, context)
                ErrorChatSupport.postAlertText(ec, ([partialLine] + (url ? [url] : [])).join("\n"))
                return
            }
            List<String> lines = ([partialLine].findAll { it } as List<String>) +
                    ["${tenantLabel} · ${runName}".toString(), "Warnings (${warnings.size()})".toString()]
            warnings.take(ALERT_MAX_WARNINGS).each { String warning ->
                String first = warning.readLines().find { it.trim() }?.trim() ?: warning
                lines << (first.length() > ALERT_MAX_WARNING_CHARS ? first.substring(0, ALERT_MAX_WARNING_CHARS) + "…" : first)
            }
            if (warnings.size() > ALERT_MAX_WARNINGS) {
                lines << "+${warnings.size() - ALERT_MAX_WARNINGS} more on the run result".toString()
            }
            String url = buildRunResultUrl(ec, context)
            if (url) lines << url
            ErrorChatSupport.postAlertText(ec, lines.join("\n"))
        } catch (Throwable t) {
            logger.warn("Warnings alert for tenant {} result {} failed: {}", tenantId, resultId, t.getClass().name)
        }
    }

    /**
     * DAR-BE-015. Sends one plain line (a run that did not run) to the run's client destinations: every notify-me subscriber's
     * space, plus automationChatSpaceId when the caller passes one (null leaves the automation's space out), resolved as
     * notifyRunCompleted resolves them. The run-result row is claimed first, so a run is told once, and its subscriptions go
     * once the claim is won. Never the run's payload, counts or error.
     */
    static Map<String, Object> notifyRunLine(def ec, String tenantId, String automationChatSpaceId, String resultId, String text) {
        if (!tenantId) {
            purgeSubscriptionsForUnnotifiedRun(ec, resultId)
            return [ok: true, attempted: false, skippedReason: "NO_TENANT"]
        }
        if (!text?.trim()) {
            // No words to send (the copy could not be read): nothing will notify this run, so its subscriptions still go.
            logger.warn("Run line for tenant {} result {} has no text; nothing sent", tenantId, resultId)
            purgeSubscriptionsForUnnotifiedRun(ec, resultId)
            return [ok: true, attempted: false, skippedReason: "NO_TEXT"]
        }
        Map<String, Object> resolution = resolveDestinationChatSpaces(ec, tenantId, automationChatSpaceId, resultId)
        if (resultId && !claimNotification(ec, resultId)) return [ok: true, attempted: false, skippedReason: "ALREADY_NOTIFIED"]
        purgeRunSubscriptions((List) resolution.subscriptionRows, resultId)
        int deliveredCount = 0
        int failedCount = 0
        for (Map<String, Object> destination : (List<Map<String, Object>>) resolution.destinations) {
            try {
                Map<String, Object> delivery = deliverToDestination(destination, [text: text.trim()] as Map<String, Object>)
                if (delivery?.ok == true) {
                    deliveredCount++
                } else {
                    failedCount++
                    logger.warn("Run line returned status {} for tenant {} result {} space {}", delivery?.statusCode, tenantId, resultId, destination.spaceName)
                }
            } catch (Throwable t) {
                failedCount++
                logger.warn("Run line failed for tenant {} result {} space {}: {}", tenantId, resultId, destination.spaceName, t.getClass().name)
            }
        }
        return [ok: failedCount == 0, attempted: deliveredCount + failedCount > 0, deliveredCount: deliveredCount, failedCount: failedCount]
    }

    /**
     * DAR-BE-108. Posts one message to one of the tenant's chat spaces, outside any run (a side quest every automation
     * earned together goes to the tenant's streaks space). Null when the space cannot deliver.
     */
    static Map<String, Object> postToChatSpace(def ec, String tenantId, String chatSpaceId, Map<String, Object> payload) {
        def spaceRow = TenantScopedFinder.findOneOwnedByTenant(ec, DarpanEntityConstants.TENANT_CHAT_SPACE,
                "chatSpaceId", chatSpaceId, tenantId, "streaks space post — owner re-checked against the tenant")
        Map<String, Object> destination = describeDestination(ec, tenantId, chatSpaceId, spaceRow)
        return destination == null ? null : deliverToDestination(destination, payload)
    }

    private static boolean badgeGifSentToday(def ec, String tenantId, String chatSpaceId) {
        def spaceRow = TenantScopedFinder.findOneOwnedByTenant(ec, DarpanEntityConstants.TENANT_CHAT_SPACE,
                "chatSpaceId", chatSpaceId, tenantId, "badge GIF daily cap — owner re-checked against the run tenant")
        java.sql.Timestamp last = spaceRow?.lastBadgeGifDate as java.sql.Timestamp
        if (last == null) return false
        ZoneId zone = resolveTenantZone(ec, tenantId)
        return last.toInstant().atZone(zone).toLocalDate() == ZonedDateTime.now(zone).toLocalDate()
    }

    private static void stampBadgeGif(def ec, String tenantId, String chatSpaceId) {
        try {
            def spaceRow = TenantScopedFinder.findOneOwnedByTenant(ec, DarpanEntityConstants.TENANT_CHAT_SPACE,
                    "chatSpaceId", chatSpaceId, tenantId, "badge GIF daily cap stamp — owner re-checked against the run tenant")
            spaceRow?.set("lastBadgeGifDate", new java.sql.Timestamp(System.currentTimeMillis()))
            spaceRow?.update()
        } catch (Throwable t) {
            logger.warn("Badge GIF stamp failed for space {}: {}", chatSpaceId, t.message)
        }
    }

    /**
     * Turns a chat-space row into a deliverable destination, or null when it cannot deliver.
     *
     * <p>A Slack space resolves two ways. If it names a workspace install, delivery goes through
     * {@code chat.postMessage} with that install's bot token. If it has only a webhook URL, it falls back to incoming-webhook delivery, which is
     * what keeps Darpan usable in a workspace whose admins do not permit app installation. The bot
     * path wins when a space somehow has both, because it is strictly more capable.</p>
     */
    static Map<String, Object> describeDestination(def ec, String tenantId, String chatSpaceId, def spaceRow) {
        if (spaceRow == null) return null
        if (((spaceRow.isActive)?.toString()?.trim()) == "N") return null

        String provider = resolveChatProvider(spaceRow.chatProviderEnumId)
        Map<String, Object> base = [chatSpaceId: chatSpaceId, spaceName: spaceRow.spaceName,
                                    chatProviderEnumId: provider]

        if (provider == PROVIDER_SLACK) {
            String installId = ((spaceRow.slackInstallId)?.toString()?.trim())
            String channelId = ((spaceRow.slackChannelId)?.toString()?.trim())
            if (installId && channelId) {
                String botToken = SlackOAuthSupport.resolveBotToken(ec, tenantId, installId)
                if (botToken) {
                    return base + [deliveryMode: DELIVERY_SLACK_BOT, slackInstallId: installId,
                                   slackChannelId: channelId, botToken: botToken]
                }
                // An install that has been disconnected leaves its spaces pointing at nothing. Falling
                // through to the webhook branch is deliberate: a space that ALSO has a webhook keeps
                // working, and one that does not is reported as unusable rather than silently dropped.
            }
        }

        String webhookUrl = resolveWebhookUrl(spaceRow)
        if (!webhookUrl) return null
        return base + [deliveryMode: DELIVERY_WEBHOOK, webhookUrl: webhookUrl]
    }

    /** Operator-facing reason a space could not be used, for the automation-linked warn. */
    private static String describeUnusableSpace(def ec, String tenantId, def spaceRow) {
        if (spaceRow == null) return "space not found for this tenant"
        if (((spaceRow.isActive)?.toString()?.trim()) == "N") return "space is deactivated"
        if (resolveChatProvider(spaceRow.chatProviderEnumId) == PROVIDER_SLACK
                && ((spaceRow.slackInstallId)?.toString()?.trim())
                && !SlackOAuthSupport.resolveBotToken(ec, tenantId, spaceRow.slackInstallId)) {
            return "the Slack workspace it posts through has been disconnected"
        }
        return "space has no webhook or Slack channel configured"
    }

    /**
     * Resolves every chat space this run's completion should notify: the automation's own linked
     * space plus one per distinct notify-me subscriber space, deduped and filtered to
     * active/webhook-configured spaces in the run's own tenant.
     *
     * @return a Map with {@code destinations} (List of {@code [chatSpaceId, spaceName, webhookUrl]})
     *         and {@code subscriptionRows} (the raw, already-loaded subscription rows for
     *         {@code resultId} — callers use these to purge terminal-run subscriptions without a
     *         second query; review finding 1).
     */
    static Map<String, Object> resolveDestinationChatSpaces(def ec, String tenantId,
                                                              String automationChatSpaceId, String resultId) {
        Set<String> chatSpaceIds = new LinkedHashSet<String>()
        if (automationChatSpaceId) chatSpaceIds.add(automationChatSpaceId)
        def subscriptionRows = TenantScopedFinder.findGlobalUnscoped(ec,
                        DarpanEntityConstants.RUN_NOTIFY_SUBSCRIPTION,
                        "subscription rows keyed by run-result id — space rows re-pinned to run tenant below")
                ?.condition("reconciliationRunResultId", resultId)
                ?.useCache(false)?.list() ?: []
        for (def subscriptionRow : subscriptionRows) {
            String chatSpaceId = ((subscriptionRow.chatSpaceId)?.toString()?.trim())
            if (chatSpaceId) chatSpaceIds.add(chatSpaceId)
        }
        List<Map<String, Object>> destinations = []
        for (String chatSpaceId : chatSpaceIds) {
            // DAR-BE-077: the owner is checked on the row. A companyUserGroupId condition beside the
            // full PK was silently dropped by one(), so this used to deliver into another tenant's space.
            def spaceRow = TenantScopedFinder.findOneOwnedByTenant(ec, DarpanEntityConstants.TENANT_CHAT_SPACE,
                    "chatSpaceId", chatSpaceId, tenantId,
                    "run notification destination — owner re-checked against the run-result tenant")
            Map<String, Object> destination = describeDestination(ec, tenantId, chatSpaceId, spaceRow)
            if (destination != null) {
                destinations.add(destination)
            } else if (chatSpaceId == automationChatSpaceId) {
                // Spec-promised warn (review finding 3): dropping a subscriber's own space is expected
                // self-service churn and stays silent, but dropping the AUTOMATION's linked space is an
                // operator-facing configuration gap — surface it. Never log the webhook URL or token.
                logger.warn("Automation-linked chat space dropped from run notification: space {} ({}) result {} — {}",
                        spaceRow?.spaceName, chatSpaceId, resultId, describeUnusableSpace(ec, tenantId, spaceRow))
            }
        }
        return [destinations: destinations, subscriptionRows: subscriptionRows]
    }

    /**
     * Best-effort move of every notify-me subscription from the run-result row of the attempt that
     * just ended to the row of the attempt now replacing it.
     *
     * <p>A subscription is anchored to ONE run-result row, but a retried automation gives each attempt
     * its own row — so without this, a subscription taken during attempt N could never fire for
     * attempt N+1, and would be left behind pointing at a row nobody will ever notify again. Moving it
     * forward is what makes "notify me" mean "tell me how this run ends" rather than "tell me how this
     * one attempt ends", and it is what lets a single purge-on-notify close the whole chain out.</p>
     *
     * <p>Deliberately NOT a purge: the abandoned row is still the anchor the dead-letter alert uses
     * (it is whatever {@code execution.reconciliationRunResultId} points at), so deleting these rows at
     * the transient close silently drops ad hoc subscribers from the give-up alert.</p>
     *
     * <p>{@code reconciliationRunResultId} is part of the primary key, so this is create-then-delete
     * rather than an update. Create first: if the create fails the old row survives and the chain can
     * still notify through it, whereas deleting first would lose the subscription outright. A
     * subscriber who already subscribed to the new attempt as well keeps that row and the stale one is
     * simply dropped.</p>
     *
     * @return how many subscriptions were carried forward
     */
    static int reassignRunSubscriptions(def ec, Object fromRunResultId, Object toRunResultId) {
        String fromId = ((fromRunResultId)?.toString()?.trim())
        String toId = ((toRunResultId)?.toString()?.trim())
        if (!fromId || !toId || fromId == toId) return 0
        int movedCount = 0
        try {
            List subscriptionRows = TenantScopedFinder.findGlobalUnscoped(ec,
                            DarpanEntityConstants.RUN_NOTIFY_SUBSCRIPTION,
                            "retry carry-forward keyed by the abandoned attempt's run-result id — rows are re-anchored to the new attempt of the same execution")
                    ?.condition("reconciliationRunResultId", fromId)
                    ?.useCache(false)?.list() ?: []
            for (def subscriptionRow : subscriptionRows) {
                try {
                    String userId = ((subscriptionRow.userId)?.toString()?.trim())
                    def alreadySubscribed = TenantScopedFinder.findGlobalUnscoped(ec,
                                    DarpanEntityConstants.RUN_NOTIFY_SUBSCRIPTION,
                                    "carry-forward duplicate check — same subscriber may already have subscribed to the new attempt")
                            ?.condition("reconciliationRunResultId", toId)
                            ?.condition("userId", userId)
                            ?.useCache(false)?.one()
                    if (alreadySubscribed == null) {
                        def carriedRow = ec.entity.makeValue(DarpanEntityConstants.RUN_NOTIFY_SUBSCRIPTION)
                        carriedRow.set("reconciliationRunResultId", toId)
                        carriedRow.set("userId", userId)
                        carriedRow.set("chatSpaceId", subscriptionRow.chatSpaceId)
                        carriedRow.set("subscribedDate", subscriptionRow.subscribedDate)
                        carriedRow.create()
                        movedCount++
                    }
                    subscriptionRow.delete()
                } catch (Throwable t) {
                    logger.warn("Failed to carry a run notification subscription from {} to {}: {}",
                            fromId, toId, t.message)
                }
            }
        } catch (Throwable t) {
            logger.warn("Failed to carry run notification subscriptions from {} to {}: {}", fromId, toId, t.message)
        }
        return movedCount
    }

    /**
     * Best-effort purge of every notify-me subscription for a run that reached a terminal state
     * WITHOUT ever notifying and with no further attempt to carry it to — today, the automation
     * NO_DATA close.
     *
     * <p>Only for paths that do not notify. A run that notifies purges inside
     * {@link #notifyRunCompleted} after its claim is won; calling this first would delete the very
     * subscriber destinations that notification is about to resolve.</p>
     *
     * <p>Why it is needed at all: {@code subscribe#RunNotification} only accepts a PENDING/RUNNING
     * run, and before the run-result row started being minted at RUNNING an automation run was never
     * observable in that state, so it could not be subscribed to. Now it can — for the whole run — and
     * a subscription left behind by a run that never notifies is permanent: it can never fire, and it
     * counts forever as chat-space usage, which makes settings refuse to delete that space.</p>
     *
     * @return how many subscription rows were found for the run (best-effort; 0 on any read failure)
     */
    static int purgeSubscriptionsForUnnotifiedRun(def ec, Object reconciliationRunResultId) {
        String resultId = ((reconciliationRunResultId)?.toString()?.trim())
        if (!resultId) return 0
        try {
            List subscriptionRows = TenantScopedFinder.findGlobalUnscoped(ec,
                            DarpanEntityConstants.RUN_NOTIFY_SUBSCRIPTION,
                            "terminal-run subscription cleanup keyed by run-result id — rows are deleted, never returned to a caller")
                    ?.condition("reconciliationRunResultId", resultId)
                    ?.useCache(false)?.list() ?: []
            purgeRunSubscriptions(subscriptionRows, resultId)
            return subscriptionRows.size()
        } catch (Throwable t) {
            logger.warn("Failed to purge subscriptions for unnotified terminal run {}: {}", resultId, t.message)
            return 0
        }
    }

    /**
     * Best-effort delete of every notify-me subscription row for a terminal run (review finding 1).
     * Called after {@link #claimNotification} wins — so at most once per run-result — or from
     * {@link #purgeSubscriptionsForUnnotifiedRun} for a terminal run that never notifies at all.
     * Never allowed to fail the notification path or the run it is reporting on — any per-row delete
     * error is logged and skipped.
     */
    private static void purgeRunSubscriptions(List subscriptionRows, String resultId) {
        if (!subscriptionRows) return
        for (def subscriptionRow : subscriptionRows) {
            try {
                subscriptionRow.delete()
            } catch (Throwable t) {
                logger.warn("Failed to purge run notification subscription for result {} user {}: {}",
                        resultId, subscriptionRow?.userId, t.message)
            }
        }
    }

    /**
     * Claims the run's one notification: true for exactly one caller. The row is read FOR UPDATE inside a transaction (the
     * caller's, else its own), so a second claimer waits on the first's lock and then reads notifiedDate as set (OC49).
     * Moqui's updateAll read the row without a lock and updated it by primary key, so two claimers finishing together both
     * read it empty and both won. A claim that fails reports false and is logged.
     */
    private static boolean claimNotification(def ec, String resultId) {
        try {
            return (boolean) ec.transaction.runUseOrBegin(60, "notification claim for run result ${resultId}".toString(), {
                def resultRow = TenantScopedFinder.findGlobalUnscoped(ec,
                                DarpanEntityConstants.RECONCILIATION_RUN_RESULT,
                                "notify claim — the run-result row read for update by its id; its notifiedDate decides the one winner")
                        ?.condition("reconciliationRunResultId", resultId)
                        ?.useCache(false)
                        ?.forUpdate(true)
                        ?.one()
                if (resultRow == null || resultRow.notifiedDate != null) return false
                resultRow.set("notifiedDate", ec.user.nowTimestamp)
                resultRow.update()
                return true
            })
        } catch (Throwable t) {
            logger.warn("Failed to claim notification for run result {}: {}", resultId, t.message)
            return false
        }
    }

    static String buildRunResultUrl(def ec, Map<String, Object> context) {
        String appBaseUrl = resolveAppBaseUrl(ec)
        String savedRunId = ((context.savedRunId)?.toString()?.trim()) ?:
                ((context.reconciliationMappingId)?.toString()?.trim()) ?:
                ((context.ruleSetId)?.toString()?.trim())
        String runResultId = ((context.reconciliationRunResultId)?.toString()?.trim())
        String tenantId = ((context.companyUserGroupId)?.toString()?.trim())
        String encodedSavedRunId = savedRunId ? URLEncoder.encode(savedRunId, StandardCharsets.UTF_8.name()).replace("+", "%20") : null
        // DAR-BE-384: a run's one address. The page reads its name, systems and result from the run, so only the tenant
        // rides along (the app cannot switch into a tenant the link never names).
        if (appBaseUrl && savedRunId && runResultId) {
            String tenantQuery = tenantId ? "?tenantId=${URLEncoder.encode(tenantId, StandardCharsets.UTF_8.name())}" : ""
            return "${appBaseUrl}/runs/${encodedSavedRunId}/${URLEncoder.encode(runResultId, StandardCharsets.UTF_8.name()).replace("+", "%20")}${tenantQuery}".toString()
        }

        String outputFileName = ((context.resultDataManagerPath)?.toString()?.trim())
        if (!appBaseUrl || !savedRunId || !outputFileName) return null

        String encodedOutputFileName = URLEncoder.encode(outputFileName, StandardCharsets.UTF_8.name()).replace("+", "%20")
        String path = "/reconciliation/run-result/${encodedSavedRunId}/${encodedOutputFileName}"
        Map<String, String> queryParams = [
                runName         : ((context.runName)?.toString()?.trim()),
                file1SystemLabel: resolveFileSystemLabel(ec, context, "file1", null),
                file2SystemLabel: resolveFileSystemLabel(ec, context, "file2", null),
                // The alert reaches an operator who may be working in a different tenant, and the app
                // cannot switch into a tenant the link never names. Appended last so the parameters
                // already in circulation keep their positions. The findAll below drops it when blank,
                // which is also what makes links sent before this change keep working.
                tenantId        : tenantId,
        ].findAll { entry -> ((entry.value)?.toString()?.trim()) } as Map<String, String>

        String queryText = queryParams.collect { entry ->
            "${URLEncoder.encode(entry.key, StandardCharsets.UTF_8.name())}=${URLEncoder.encode(entry.value, StandardCharsets.UTF_8.name())}"
        }.join("&")
        return "${appBaseUrl}${path}${queryText ? "?" + queryText : ""}".toString()
    }

    /**
     * Splits a run's processingWarnings into genuinely actionable warnings and always-emitted audit
     * notes.
     *
     * Every verification pass deliberately records one "show your work" sentence on EVERY run — see
     * {@link darpan.facade.reconciliation.ExchangePairVerificationSupport#buildAuditNote} — into the
     * same processingWarnings array that carries real failures. Unclassified, that made the chat
     * header read "completed WITH ISSUES" on every such run, all-clear ones included; an
     * alarm that is always on carries no signal, and it buried the runs that genuinely broke.
     *
     * Classification lives here, at the presentation layer, rather than at the producer: the stored
     * artifact string stays byte-identical, so the run-result page's audit trail is untouched.
     * Matching is on the exact producer-owned prefix constants — deliberately NOT a loose
     * "Exchange presence check" match, because that pass's real warnings ("… could not write diff rows",
     * "… skipped: manifest unreadable") share that opening. Fix I6:
     * ReturnPresenceVerificationSupport.AUDIT_NOTE_PREFIX ("Return presence check: ") was missing
     * from this list entirely, so every returns run — including all-clear ones — misclassified as
     * WITH ISSUES.
     */
    static Map<String, List<String>> partitionAuditNotes(Object rawWarnings) {
        List<String> warnings = []
        List<String> auditNotes = []
        (rawWarnings instanceof List ? (List) rawWarnings : []).each { Object raw ->
            String entry = ((raw)?.toString()?.trim())
            if (!entry) return
            if (entry.startsWith(ExchangePairVerificationSupport.AUDIT_NOTE_PREFIX) ||
                    entry.startsWith(MissingDiffVerificationSupport.AUDIT_NOTE_PREFIX) ||
                    entry.startsWith(ReturnPresenceVerificationSupport.AUDIT_NOTE_PREFIX) ||
                    entry.startsWith(RebuiltReturnPairingSupport.AUDIT_NOTE_PREFIX)) {
                auditNotes.add(entry)
            } else {
                warnings.add(entry)
            }
        }
        return [warnings: warnings, auditNotes: auditNotes]
    }

    /** Endpoint -> system is one parentEnumId hop; the cap only stops a malformed cycle. */
    private static final int SYSTEM_SOURCE_MAX_HOPS = 5

    /**
     * Name the SYSTEM behind an endpoint enum. Endpoints and systems share
     * enumTypeId="DarpanSystemSource" and are told apart only by parentEnumId: OMS_RETURNS
     * ("HotWax Returns (Reconciliation API)") carries parentEnumId=OMS ("HotWax"), while a
     * top-level system carries none. Walking up is what turns an extract endpoint into the system
     * a reader actually thinks in.
     *
     * Returns null rather than a guess when the id is unknown, is not a DarpanSystemSource, or the
     * lookup throws — every caller has a stamped label to fall back to, and a wrong system name is
     * worse than a verbose-but-true endpoint name.
     */
    static String resolveSystemSourceName(def ec, Object enumIdValue) {
        String enumId = (enumIdValue)?.toString()?.trim()
        if (!enumId || ec == null) return null

        try {
            String currentId = enumId
            def row = null
            for (int hop = 0; hop < SYSTEM_SOURCE_MAX_HOPS; hop++) {
                def candidate = TenantScopedFinder.findGlobalUnscoped(ec, "moqui.basic.Enumeration",
                                "framework reference data: system source name lookup")
                        .condition("enumId", currentId)
                        .useCache(true)
                        .one()
                // A missing parent row leaves `row` on the last one that resolved, so a half-seeded
                // graph degrades to the endpoint's own name instead of to nothing.
                if (candidate == null) break
                row = candidate

                String parentId = (candidate.parentEnumId)?.toString()?.trim()
                if (!parentId || parentId == currentId) break
                currentId = parentId
            }

            if (row == null) return null
            if (((row.enumTypeId)?.toString()?.trim()) != "DarpanSystemSource") return null
            return ((row.description)?.toString()?.trim()) ?: null
        } catch (Throwable ignored) {
            return null
        }
    }

    /**
     * A reconciliation count is per SYSTEM ("Missing from HotWax: 259"), not per extract endpoint.
     * Reported from prod 2026-08-26: alerts read "Missing from HotWax Returns (Reconciliation API)",
     * because the automation stamps the endpoint label into ${prefix}SystemLabel and this preferred
     * that stamped label over the enum it also stamps. The system name now wins when one resolves.
     *
     * The stamped label is still the fallback, and it carries two real cases: sources with no system
     * identity at all (CSV/SFTP uploads), and the pairing below.
     */
    static String resolveFileSystemLabel(def ec, Map<String, Object> context, String prefix, String fallback) {
        String otherPrefix = ("file1" == prefix) ? "file2" : "file1"
        String systemName = resolveSystemSourceName(ec, context["${prefix}SystemEnumId"])
        String otherSystemName = resolveSystemSourceName(ec, context["${otherPrefix}SystemEnumId"])

        // Two endpoints of the SAME system (HotWax Returns vs HotWax Transfer Orders) would both
        // render "Missing from HotWax", leaving two different counts wearing one name and no way to
        // tell them apart. That pairing keeps the endpoint labels, which are what distinguish them.
        // darpan-ui's darpanSystemNamePair carries the same guard for the run-result tiles.
        boolean bothSidesSameSystem = systemName && otherSystemName && systemName.equalsIgnoreCase(otherSystemName)
        if (systemName && !bothSidesSameSystem) return systemName

        String explicitLabel = ((context["${prefix}SystemLabel"])?.toString()?.trim()) ?:
                ((context["${prefix}Label"])?.toString()?.trim())
        if (explicitLabel) return explicitLabel

        String systemEnumId = ((context["${prefix}SystemEnumId"])?.toString()?.trim())
        if (!systemEnumId) return fallback

        try {
            return ReconciliationServices.resolveEnumLabel(ec, systemEnumId, fallback ?: systemEnumId)
        } catch (Throwable ignored) {
            return systemEnumId
        }
    }

    static String resolveAppBaseUrl(def ec) {
        // Resolution order: env var, Moqui resource property, Java system property (deploy/test override),
        // then the first non-* webapp_allow_origin. DEFAULT_APP_BASE_URL is now null (audit H11.2 — used
        // to silently route prod chat links to the dev firebase host when nothing was configured); when
        // every source is empty buildRunResultUrl returns null and the link is suppressed.
        String rawBaseUrl = System.getenv(APP_BASE_URL_ENV)?.toString()?.trim() ?:
                ec?.resource?.properties?.get(APP_BASE_URL_PROPERTY)?.toString()?.trim() ?:
                System.getProperty(APP_BASE_URL_PROPERTY)?.toString()?.trim() ?:
                resolveFirstAllowedOrigin(ec) ?:
                DEFAULT_APP_BASE_URL
        return normalizeAppBaseUrl(rawBaseUrl)
    }

    protected static String resolveFirstAllowedOrigin(def ec) {
        // Moqui writes conf default-property values (webapp_allow_origins among them) as System properties, which
        // ec.resource.properties does not hold; without the fallback an instance with no DARPAN_APP_BASE_URL (local, UAT)
        // never resolved an app origin.
        String rawOrigins = (ec?.resource?.properties?.get("webapp_allow_origins") ?: System.getProperty("webapp_allow_origins"))?.toString()?.trim()
        if (!rawOrigins || rawOrigins == "*") return null
        return rawOrigins.split(",").collect { it.trim() }.find { it && it != "*" }
    }

    protected static String normalizeAppBaseUrl(Object rawBaseUrl) {
        String value = ((rawBaseUrl)?.toString()?.trim())
        if (!value) return null
        if (!value.startsWith("http://") && !value.startsWith("https://")) value = "https://${value}".toString()
        try {
            URI uri = URI.create(value)
            if (!uri.scheme || !uri.host) return null
        } catch (Exception ignored) {
            return null
        }
        return value.replaceAll(/\/+$/, "")
    }

    /**
     * The single delivery entry point: picks the provider transport, or hands off to the test hook.
     *
     * <p>The hook is checked here, before the provider branch, and is still called with exactly
     * {@code (webhookUrl, payload)} — every existing test closure declares two parameters, and a
     * Groovy closure with a declared arity throws when called with three. Provider-specific response
     * handling is therefore tested through {@link #interpretSlackResponse} rather than through the
     * hook.</p>
     */
    protected static Map<String, Object> deliverToDestination(Map<String, Object> destination,
                                                              Map<String, Object> payload) {
        boolean botDelivery = destination.deliveryMode == DELIVERY_SLACK_BOT
        // The hook is still handed a single String, not the destination map: every existing test
        // closure declares (String, Map), and a Groovy closure with a declared arity throws when the
        // shape changes. For bot delivery that String is the channel id — the thing a test would
        // assert on anyway.
        String destinationRef = botDelivery ?
                ((destination.slackChannelId)?.toString()) : ((destination.webhookUrl)?.toString())
        // DAR-BE-108: a streak celebration is provider-neutral until here. Shaped before the hook so
        // tests see exactly what each provider would be sent; a payload without one passes unchanged.
        boolean slack = botDelivery || resolveChatProvider(destination.chatProviderEnumId) == PROVIDER_SLACK
        Map<String, Object> shaped = slack ?
                StreakCelebrationSupport.forSlackWebhook(payload) : StreakCelebrationSupport.forGoogleChat(payload)
        if (deliveryHook != null) {
            return (deliveryHook.call(destinationRef, shaped) ?: [:]) as Map<String, Object>
        }

        if (botDelivery) {
            Map<String, Object> outcome = SlackApiClient.postMessage(
                    (String) destination.botToken, (String) destination.slackChannelId,
                    ((shaped?.text)?.toString()) ?: "", shaped?.blocks as List)
            // Normalized onto the shape the notify loop already logs, so the Google Chat and webhook
            // paths keep reading identically.
            return [ok             : outcome.ok,
                    statusCode     : outcome.statusCode,
                    providerMessage: outcome.operatorMessage ?: outcome.errorCode,
                    errorCode      : outcome.errorCode]
        }
        return slack ? deliverSlack(destinationRef, shaped) : deliverGoogleChat(destinationRef, shaped)
    }

    /**
     * DAR-BE-015. Posts one payload to a webhook that belongs to no tenant (Darpan's own error space). The provider is read from
     * the URL host: hooks.slack.com is Slack, anything else Google Chat. The caller validated the URL when it was saved.
     */
    static Map<String, Object> deliverToWebhook(String webhookUrl, Map<String, Object> payload) {
        return deliverToDestination([webhookUrl: webhookUrl.trim(), chatProviderEnumId: providerForWebhookUrl(webhookUrl)] as Map<String, Object>, payload)
    }

    /** The chat provider a bare webhook URL belongs to, from its host: hooks.slack.com is Slack, anything else Google Chat. */
    static String providerForWebhookUrl(String webhookUrl) {
        String host = null
        try { host = new URI(webhookUrl?.trim()).host?.toLowerCase() } catch (Exception ignored) { }
        return host == SLACK_WEBHOOK_HOST ? PROVIDER_SLACK : PROVIDER_GOOGLE
    }

    protected static Map<String, Object> deliverGoogleChat(String webhookUrl, Map<String, Object> payload) {
        if (deliveryHook != null) return (deliveryHook.call(webhookUrl, payload) ?: [:]) as Map<String, Object>

        Map<String, Object> response = postJson(webhookUrl, GOOGLE_CHAT_HOST, payload)
        int statusCode = (int) response.statusCode
        return [
                ok        : statusCode >= 200 && statusCode < 300,
                statusCode: statusCode,
        ]
    }

    protected static Map<String, Object> deliverSlack(String webhookUrl, Map<String, Object> payload) {
        if (deliveryHook != null) return (deliveryHook.call(webhookUrl, payload) ?: [:]) as Map<String, Object>

        Map<String, Object> response = postJson(webhookUrl, SLACK_WEBHOOK_HOST, payload)
        return interpretSlackResponse((int) response.statusCode, response.body)
    }

    /**
     * Slack's incoming-webhook success contract, isolated so it can be tested without a socket.
     *
     * <p>A webhook success is <b>HTTP 200 with the plain-text body {@code ok}</b> — nothing else.
     * Failures come back as 400/403/404 carrying a code in the body ({@code invalid_payload},
     * {@code invalid_token}, {@code no_service}, {@code no_text}, {@code channel_is_archived},
     * {@code action_prohibited}, {@code channel_not_found}), which the status check alone catches;
     * the body is kept so the operator learns WHICH of those happened, since they need different fixes.</p>
     *
     * <p>The body is still required to equal {@code ok} rather than trusting 2xx: the cost is one
     * comparison, and it guards a case the status cannot — a proxy or captive gateway answering 200
     * with its own page, which is otherwise indistinguishable from a delivered message. An empty
     * 200 body fails for the same reason.</p>
     *
     * <p>NOTE the contrast with the Slack <b>Web API</b> ({@link SlackApiClient}), which is the
     * opposite: it reports failure as HTTP 200 with {@code {"ok": false, "error": ...}}. The two
     * Slack surfaces do not share an error contract, and assuming they do breaks one of them.</p>
     */
    static Map<String, Object> interpretSlackResponse(int statusCode, Object rawBody) {
        String body = ((rawBody)?.toString()?.trim())
        // "ok" is the receiver deliberately: body is null for a null/absent response body, and
        // body.equalsIgnoreCase(...) throws there — inside the delivery loop that surfaced as an
        // exception rather than as the failed delivery it actually is.
        boolean ok = statusCode >= 200 && statusCode < 300 && "ok".equalsIgnoreCase(body)
        return [
                ok             : ok,
                statusCode     : statusCode,
                providerMessage: ok ? null : (body ?: null),
        ]
    }

    /**
     * DAR-OPS-029 S99-067 (OC234): the stored URL is checked again here, not only when it was saved, because a config transfer
     * copies webhookUrl as it is. Off its provider's host or not https, it is refused (IllegalArgumentException, which every
     * delivery loop counts as a failed delivery) instead of sent.
     */
    private static Map<String, Object> postJson(String webhookUrl, String providerHost, Map<String, Object> payload) {
        HttpResponse<String> response = NotificationHttp.post(webhookUrl, providerHost, "application/json; charset=utf-8",
                JsonOutput.toJson(payload), 10)
        return [statusCode: response.statusCode(), body: response.body()]
    }

    /**
     * The run's completion instant in the RUN TENANT's zone, for the time-of-day flavour line.
     *
     * completedDate is a server timestamp; reading it in the JVM default zone would compute
     * "Friday afternoon" five and a half hours out for a team on IST, flipping the day for anything
     * after 18:30.
     *
     * Deliberately NOT TenantAccessSupport.resolveActiveTenantTimeZone(ec): that reads the CURRENT
     * SESSION's active tenant, and this runs on automation and scheduler threads whose active tenant
     * is not the run's (often there is no user at all). The run's own tenant is read here instead,
     * with an explicit companyUserGroupId condition on both reads.
     *
     * Returns null on any failure — the flavour line simply drops, which is the correct cost.
     */
    static ZonedDateTime resolveCompletedMoment(def ec, String tenantId, String resultId) {
        if (!tenantId || !resultId) return null
        try {
            // Same primary-key trap as the chat-space read above.
            def resultRow = TenantScopedFinder.findOneOwnedByTenant(ec,
                    DarpanEntityConstants.RECONCILIATION_RUN_RESULT, "reconciliationRunResultId",
                    resultId, tenantId,
                    "completedDate read verified against the run tenant after a primary-key read")
            def completedDate = resultRow?.completedDate
            if (completedDate == null) return null

            return ((java.sql.Timestamp) completedDate).toInstant().atZone(resolveTenantZone(ec, tenantId))
        } catch (Throwable t) {
            logger.warn("Completed-moment resolution failed for result {}: {}", resultId, t.message)
            return null
        }
    }

    /** The tenant's own zone (TenantSetting.timeZone), UTC when unset or unknown to the JVM. */
    static ZoneId resolveTenantZone(def ec, String tenantId) {
        def tenantSettingRow = TenantScopedFinder.findGlobalUnscoped(ec,
                        DarpanEntityConstants.TENANT_SETTING,
                        "tenant timezone read pinned to run tenant — explicit companyUserGroupId condition applied")
                ?.condition("companyUserGroupId", tenantId)
                ?.useCache(false)?.one()
        String zoneText = ((tenantSettingRow?.timeZone)?.toString()?.trim())
        try {
            return zoneText ? ZoneId.of(zoneText) : ZoneId.of("UTC")
        } catch (Throwable badZone) {
            // A stored zone id the JVM does not know must not cost the whole notification.
            logger.warn("Unknown tenant time zone '{}' for tenant {}; falling back to UTC", zoneText, tenantId)
            return ZoneId.of("UTC")
        }
    }
}
