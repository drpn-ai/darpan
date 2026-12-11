package darpan.datasource

import darpan.facade.common.OutboundHttpClient
import darpan.facade.common.OutboundHttpPolicy
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * DAR-BE-176. One GraphQL POST for a data-defined source, for any system. Where to call, how to sign in, where the
 * answer reports its cost bucket and errors, which codes mean "throttled" or "cost refused", and what is retried all
 * come from the definition's connection and limits; the connection record supplies the values.
 *
 * Throws on ANY error, never "no data": an unpaced or failed read must not look like an empty one. A throttled call
 * waits for the bucket and is asked again up to limits.maxThrottleWaitSeconds; a transient failure (a retry status, a
 * timeout or reset) up to limits.maxAttempts; a cost refusal is thrown at once (costRefused) for the caller to ask for
 * a smaller page. Every document is a query (DataSourceDefinitionSupport), so asking again is safe.
 */
class GraphQlTransport {

    static final long MIN_THROTTLE_BACKOFF_MILLIS = 1_000L
    static final String DEFAULT_ERROR_CODE_AT = "errors[*].extensions.code"
    /** Headers a connection's extra headers may never set: the sign-in, cookies, routing (audit M5.3). */
    static final Set<String> BLOCKED_HEADERS = (["authorization", "cookie", "host", "proxy-authorization", "proxy-authenticate",
            "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "forwarded", "content-type", "content-length"] as Set<String>).asImmutable()

    private static final Logger logger = LoggerFactory.getLogger(GraphQlTransport.class)

    final String url
    final Map<String, String> headers
    final CostBucketGovernor governor
    private final Map limits
    /** DAR-BE-308 T3: the connection record, for a shared pacer (limits.sharedPacing) to find whose share a call spends. */
    private final Map connectionRecord
    private final Closure sender
    private final AtomicInteger calls = new AtomicInteger()
    Closure sleeper = { long ms -> Thread.sleep(ms) }

    /**
     * definition: a checked DataSourceDefinition document. connectionRecord: the connector's config record as a plain
     * Map (decrypted fields included). sender (tests): { url, headers, body -> [statusCode, body] }.
     */
    GraphQlTransport(Map definition, Map connectionRecord, Closure sender = null) {
        Map connection = (Map) definition.connection
        this.limits = (Map) (definition.limits ?: [:])
        this.connectionRecord = connectionRecord ?: [:]
        this.url = buildUrl((String) connection.urlTemplate, connectionRecord ?: [:])
        this.headers = buildHeaders(connection, connectionRecord ?: [:])
        int timeout = ((connection.timeoutSeconds ?: 120) as Number).intValue()
        int maxInFlight = ((limits.maxInFlight ?: 6) as Number).intValue()
        this.sender = sender ?: defaultSender(timeout)
        this.governor = sender == null ? CostBucketGovernor.shared(bucketKey(url, headers), maxInFlight) : new CostBucketGovernor(maxInFlight)
    }

    /**
     * The bucket belongs to the credential, not the host: two tenants or two connections on one URL must never pace or
     * starve each other. Keyed by the URL and a SHA-256 of every header sent (the sign-in included), so no secret is kept.
     */
    static String bucketKey(String url, Map<String, String> headers) {
        String signed = new TreeMap<String, String>(headers ?: [:]).collect { k, v -> "${k}:${v}" }.join("\n")
        return url + "|" + java.security.MessageDigest.getInstance("SHA-256")
                .digest(signed.getBytes(StandardCharsets.UTF_8)).encodeHex().toString()
    }

    int getCallCount() { return calls.get() }

    /** The answer's `data`. reservation: the cost this call holds against the bucket. */
    Map execute(String document, Map variables, int reservation) {
        Map payload = [query: document]
        if (variables) payload.variables = variables
        String json = JsonOutput.toJson(payload)
        String operation = (document =~ /query\s+(\w+)/).with { it.find() ? it.group(1) : "query" }
        Map retry = retryLimitsOf(limits)
        int maxAttempts = (int) retry.maxAttempts
        long retryBackoff = (long) retry.retryBackoff
        long maxThrottleWait = (long) retry.maxThrottleWait
        long throttledWait = 0L
        int transientFailures = 0
        // DAR-BE-308 T3: a definition naming a shared pacer takes its turn there first, each attempt, in addition to the
        // bucket's wait and never instead of it. Asked once per call, as the coded reads ask their peak share.
        PacedTurn turn = SharedPacing.turnFor((String) limits.sharedPacing, connectionRecord, url)
        for (int attempt = 0; ; attempt++) {
            long paceWait = turn != null ? turn.waitMillis(reservation, governor.restoreRate, governor.maximum) : 0L
            if (paceWait > 0L) {
                try {
                    sleeper.call(paceWait)
                } catch (InterruptedException e) {
                    turn.settle(reservation, null)
                    throw e
                }
            }
            long wait = governor.sleepMillisFor(reservation)
            try {
                if (wait > 0L) sleepOrGiveBack(governor, reservation, sleeper, wait)
                acquireOrGiveBack(governor, reservation)
            } catch (InterruptedException e) {
                // No answer will settle this attempt: the pacer's turn comes back here, as the bucket's does.
                if (turn != null) turn.settle(reservation, null)
                throw e
            }
            int n = calls.incrementAndGet()
            long started = System.currentTimeMillis()
            Map body = null
            String outcome = "error"
            long backoff = 0L
            try {
                Map answer = (Map) sender.call(url, headers, json)
                int status = ((answer?.statusCode ?: 0) as Number).intValue()
                body = parseBody(status, answer?.body as String)
                Map data = dataOf(status, body)
                outcome = "ok"
                return data
            } catch (DataSourceCallException e) {
                outcome = e.code
                if (e.costRefused) throw e
                if (isRetryStatusCode(limits, e.code)) {
                    backoff = transientBackoff(++transientFailures, maxAttempts, retryBackoff, operation, e.message)
                } else if (codesOf(limits, "throttledCodes").contains(e.code) && throttledWait < maxThrottleWait) {
                    backoff = MIN_THROTTLE_BACKOFF_MILLIS + (long) (Math.random() * 1000L)
                } else {
                    throw e
                }
            } catch (IOException e) {
                outcome = "IO"
                backoff = transientBackoff(++transientFailures, maxAttempts, retryBackoff, operation, e.toString())
            } finally {
                governor.settle(reservation, bucketOf(limits, body), (Map) limits.costBucket)
                if (turn != null) turn.settle(reservation, body)
                governor.releaseCall()
                logger.info("data source call op={} n={} attempt={} outcome={} waitMs={} reserved={} ms={}",
                        operation, n, attempt, outcome, wait, reservation, System.currentTimeMillis() - started)
            }
            sleeper.call(backoff)
            throttledWait += backoff + wait
        }
    }

    private Map parseBody(int status, String raw) {
        Object parsed = null
        try { parsed = raw ? new JsonSlurper().parseText(raw) : null } catch (ignored) { }
        if (parsed instanceof Map) return (Map) parsed
        if (retryStatusesOf(limits).contains(status)) throw new DataSourceCallException("HTTP_${status}".toString(), "HTTP ${status}: ${raw?.take(200)}".toString())
        throw new DataSourceCallException("UNPARSEABLE", "HTTP ${status}: the answer was not JSON: ${raw?.take(200)}".toString())
    }

    /**
     * GraphQL answers errors as a list of objects; an empty list is success. A plain string or object in `errors` is a
     * gateway's own refusal. The code is read at limits.errorCodeAt.
     */
    private Map dataOf(int status, Map body) {
        Object errors = body.errors
        if (errors instanceof List && !((List) errors).isEmpty()) {
            Object code = JsonPathValues.value(body, (limits.errorCodeAt ?: DEFAULT_ERROR_CODE_AT) as String)
            Object first = ((List) errors)[0]
            String message = first instanceof Map ? ((Map) first).message as String : first as String
            String c = code?.toString() ?: "GRAPHQL_ERROR"
            throw new DataSourceCallException(c, message ?: c, codesOf(limits, "costRefusedCodes").contains(c))
        }
        if (errors != null && !(errors instanceof List)) throw new DataSourceCallException("REJECTED", "HTTP ${status}: ${errors}".toString())
        if (retryStatusesOf(limits).contains(status)) throw new DataSourceCallException("HTTP_${status}".toString(), "HTTP ${status}".toString())
        if (status < 200 || status >= 300) throw new DataSourceCallException("HTTP_${status}".toString(), "HTTP ${status} with no error body".toString())
        return (body.data instanceof Map) ? (Map) body.data : [:]
    }

    // ---------------------------------------------------------------- limits, read the same way by both transports

    /** The definition's retry limits: attempts (at least 1), the backoff step, and the longest throttle wait in millis. */
    static Map retryLimitsOf(Map limits) {
        return [maxAttempts    : Math.max(1, ((limits?.maxAttempts ?: 3) as Number).intValue()),
                retryBackoff   : Math.max(0L, ((limits?.retryBackoffMillis ?: 1000) as Number).longValue()),
                maxThrottleWait: ((limits?.maxThrottleWaitSeconds != null ? limits.maxThrottleWaitSeconds : 300) as Number).longValue() * 1000L]
    }

    /** The cost bucket an answer reports, at the definition's path, or null. */
    static Map bucketOf(Map limits, Map body) {
        Map bucket = (Map) limits?.costBucket
        if (body == null || bucket == null) return null
        Object status = JsonPathValues.value(body, (String) bucket.at)
        return status instanceof Map ? (Map) status : null
    }

    /** The wait before the next attempt after `failures` transient failures, or TRANSIENT once they reach maxAttempts. */
    static long transientBackoff(int failures, int maxAttempts, long retryBackoff, String what, String cause) {
        if (failures >= maxAttempts) {
            throw new DataSourceCallException("TRANSIENT", "${what} failed ${failures} attempts; last: ${cause}".toString())
        }
        return retryBackoff * failures
    }

    static boolean isRetryStatusCode(Map limits, String code) {
        return code?.startsWith("HTTP_") && retryStatusesOf(limits).contains(code.substring(5) as int)
    }

    static Set<Integer> retryStatusesOf(Map limits) {
        return ((limits?.retryStatuses ?: []) as List).collect { (it as Number).intValue() } as Set<Integer>
    }

    static Set<String> codesOf(Map limits, String key) {
        return ((limits?.get(key) ?: []) as List).collect { it.toString() } as Set<String>
    }

    /**
     * Takes a call slot; an interrupt while waiting for one gives the reservation back, since no answer will settle it.
     * Without that, an interrupted read left its reservation outstanding on the shared bucket for the JVM's life.
     */
    /** The pacing sleep before a call; an interrupt during it gives the reservation back, as acquireOrGiveBack does. */
    static void sleepOrGiveBack(CostBucketGovernor governor, int reservation, Closure sleeper, long wait) {
        try {
            sleeper.call(wait)
        } catch (InterruptedException e) {
            governor.settle(reservation, null, null)
            throw e
        }
    }

    static void acquireOrGiveBack(CostBucketGovernor governor, int reservation) {
        try {
            governor.acquireCall()
        } catch (InterruptedException e) {
            governor.settle(reservation, null, null)
            throw e
        }
    }

    /** The URL template filled from the connection record; a field followed by "/" loses its own trailing slashes. */
    static String buildUrl(String template, Map record) {
        StringBuffer out = new StringBuffer()
        def m = (template =~ /\{([A-Za-z][A-Za-z0-9_]*)\}/)
        while (m.find()) {
            String value = record.get(m.group(1))?.toString()?.trim()
            if (!value) throw new IllegalArgumentException("The connection has no ${m.group(1)}; the definition's URL needs it.")
            boolean slashNext = m.end() < template.length() && template.charAt(m.end()) == '/' as char
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(slashNext ? value.replaceAll('/+$', '') : value))
        }
        m.appendTail(out)
        return out.toString()
    }

    /** Accept + Content-Type, the connection's extra headers (never sign-in or routing headers), then the sign-in. */
    static Map<String, String> buildHeaders(Map connection, Map record) {
        Map<String, String> headers = new LinkedHashMap<>()
        headers.put("Accept", "application/json")
        Map auth = (Map) connection.auth
        if (auth.headersJsonField) {
            Object raw = record.get(auth.headersJsonField)
            Object extra = raw instanceof Map ? raw : (raw?.toString()?.trim() ? new JsonSlurper().parseText(raw.toString()) : [:])
            if (!(extra instanceof Map)) throw new IllegalArgumentException("The connection's extra headers must be a JSON object.")
            ((Map) extra).each { k, v ->
                String name = k?.toString()?.trim()
                String value = v?.toString()
                if (!name || BLOCKED_HEADERS.contains(name.toLowerCase()) || !(name ==~ /[A-Za-z0-9_.-]{1,64}/)) {
                    throw new IllegalArgumentException("The connection's extra headers may not set '${name}'.")
                }
                if (value == null || value.length() > 4096 || value =~ /[\x00-\x1F\x7F]/) {
                    throw new IllegalArgumentException("The connection's extra header '${name}' has a value that cannot be sent.")
                }
                headers.put(name, value)
            }
        }
        Map kinds = (Map) auth.kinds
        String kind = auth.kindField ? record.get(auth.kindField)?.toString()?.trim()?.toUpperCase() : (kinds.size() == 1 ? kinds.keySet()[0] : null)
        // A connection whose kind field is blank signs in as the definition's defaultKind, when it names one.
        if (!kind && auth.defaultKind) kind = auth.defaultKind.toString().toUpperCase()
        Map spec = (Map) kinds.find { k, v -> k.toString().toUpperCase() == kind }?.value
        if (spec == null) throw new IllegalArgumentException("The connection signs in as '${kind}', which the definition does not know.")
        switch (spec.method) {
            case "BASIC":
                String user = record.get(spec.userField)?.toString()?.trim()
                String password = record.get(spec.passwordField)?.toString()
                if (!user || !password) throw new IllegalArgumentException("Basic sign-in needs ${spec.userField} and ${spec.passwordField}.")
                headers.put("Authorization", "Basic " + "${user}:${password}".getBytes(StandardCharsets.UTF_8).encodeBase64().toString())
                break
            case "BEARER":
            case "HEADER":
                String token = ((spec.tokenFields ?: []) as List).collect { record.get(it)?.toString()?.trim() }.find { it }
                if (!token) throw new IllegalArgumentException("Sign-in '${kind}' needs one of ${spec.tokenFields}.")
                if (spec.method == "BEARER") headers.put("Authorization", "Bearer " + token)
                else headers.put(spec.header as String, token)
                break
            default:
                break
        }
        headers.put("Content-Type", "application/json")
        return headers
    }

    /** DAR-BE-262: through OutboundHttpClient, which connects only to addresses the outbound policy checked (no DNS rebinding). */
    private static Closure defaultSender(int readTimeoutSeconds) {
        return { String url, Map headers, String body ->
            def check = OutboundHttpPolicy.validate(url)
            if (!check.ok) throw new IllegalStateException("The source URL is blocked by the outbound policy: ${check.error}")
            Map answer = OutboundHttpClient.send(OutboundHttpClient.shared(), "POST", url, headers, body, readTimeoutSeconds)
            return [statusCode: answer.statusCode, body: answer.body]
        }
    }
}
