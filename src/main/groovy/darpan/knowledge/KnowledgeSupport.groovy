package darpan.knowledge

import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import jakarta.transaction.Synchronization
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.sql.Date
import java.time.LocalDate
import java.util.stream.Collectors
import java.util.stream.Stream

/**
 * DAR-BE-161. The knowledge base wired to Moqui: one product index (files under the configured path, loaded once per
 * JVM; with no path, the ProductKnowledgeEntry rows a Darpan admin publishes, rebuilt after a publish here and re-checked
 * against a cheap fingerprint at most every minute for a publish on another node) and one index per tenant (that
 * tenant's ACTIVE KnowledgeEntry rows, built on first search). A search opens the product index and the named tenant's
 * index and nothing else, so one tenant's entry can never reach another.
 *
 * Every tenant read names the tenant as an explicit companyUserGroupId condition (the admin fence carries no tenant
 * filter). A product file or row that holds a private shape or any tenant's identifier is dropped (a publish holding
 * one is refused whole); a tenant write that names another tenant's identifier or holds customer personal data is
 * refused. All are logged by origin and reason kind only, never the matched value.
 */
class KnowledgeSupport {

    static final String PRODUCT_PATH_PROPERTY = 'darpan.knowledge.productPath'
    /** The product repo's allow phrases (one per line, # comments): generic words a tenant label also uses. */
    static final String ALLOW_PHRASES_FILE = 'allow-phrases.txt'
    static final String ALLOW_DIRECT_WRITES_PROPERTY = 'darpan.knowledge.allowDirectWrites'
    static final String ENTRY_ENTITY = 'darpan.knowledge.KnowledgeEntry'
    /** The product tier as rows, instance-wide (no tenant column): used when PRODUCT_PATH_PROPERTY is not set. */
    static final String PRODUCT_ENTITY = 'darpan.knowledge.ProductKnowledgeEntry'
    /** How long a rows-built product tier is served before its fingerprint is compared again (a publish on another node). */
    static final long PRODUCT_RECHECK_MILLIS = 60_000L
    /**
     * ProductKnowledgeEntry columns the parse caps leave open for the product tier (text-short 63, text-medium 255,
     * text-intermediate 1023): a longer value is a publish refusal, not a database error.
     */
    static final Map<String, Integer> PRODUCT_ROW_MAX_CHARS = [kind: 63, system: 255, owner: 255, tags: 1023, source: 1023].asImmutable()
    /** The allowPhrases column (text-intermediate). */
    static final int PRODUCT_ALLOW_PHRASES_MAX_CHARS = 1023
    static final String ACTIVE = 'ACTIVE'
    static final String RETIRED = 'RETIRED'
    static final int TENANT_INDEX_CACHE_SIZE = 16
    /** Shapes that are a tenant's customers' personal data; order and return ids are allowed in the tenant tier. */
    static final Set<String> CUSTOMER_DATA_SHAPES = ['shopifyGid', 'email', 'phone'] as Set<String>

    private static final Logger logger = LoggerFactory.getLogger(KnowledgeSupport)

    /** The connection fields whose URLs name a tenant's hosts (entity -> URL field). */
    private static final Map<String, String> CONNECTION_URL_FIELDS = [
            'darpan.hotwax.HotWaxOmsRestSourceConfig': 'baseUrl',
            'darpan.shopify.ShopifyAuthConfig'       : 'shopApiUrl',
            'darpan.reconciliation.NsAuthConfig'     : 'tokenUrl',
    ]

    // ---------------------------------------------------------------- product tier state

    private static final Object PRODUCT_LOCK = new Object()
    private static volatile ProductTier product

    private static class ProductTier {
        String path
        KnowledgeIndex index
        List<Map> entries = []
        /** Rows only (path null): the fingerprint the index was built from, and when it was last compared. */
        String fingerprint
        volatile long checkedAt
    }

    // ---------------------------------------------------------------- tenant tier state (guarded by TENANT_LOCK)

    private static final Object TENANT_LOCK = new Object()
    private static final Map<String, Long> GENERATIONS = new HashMap<String, Long>()
    /** Access-ordered, so the first key is the least recently searched; cacheTenantIndex evicts from the front. */
    private static final LinkedHashMap<String, KnowledgeIndex> TENANT_INDEXES =
            new LinkedHashMap<String, KnowledgeIndex>(TENANT_INDEX_CACHE_SIZE, 0.75f, true)

    /** Drops the loaded product tier, tenant generations and cached tenant indexes (DAR-OPS-026 shared-Moqui harness). */
    static void resetForTests() {
        synchronized (PRODUCT_LOCK) { product = null }
        synchronized (TENANT_LOCK) {
            GENERATIONS.clear()
            for (KnowledgeIndex idx : new ArrayList<KnowledgeIndex>(TENANT_INDEXES.values())) {
                try { idx.close() } catch (Throwable ignored) { }
            }
            TENANT_INDEXES.clear()
        }
    }

    // ---------------------------------------------------------------- reads

    /**
     * Product hits plus, when a tenant is named, that tenant's hits, merged by score. tenantTier is none (no tenant
     * named), deactivated (no tenant hits) or loaded; productTier is absent when no product entry is loaded.
     */
    static Map search(def ec, String tenantId, String words, String system, String kind, Integer limit) {
        return search(ec, tenantId, words, system, kind, limit, null)
    }

    /** As the 6-argument search; a non-blank audience (agent, team or dev) keeps only the entries meant for that reader. */
    static Map search(def ec, String tenantId, String words, String system, String kind, Integer limit, String audience) {
        int cap = (limit == null || limit < 1) ? KnowledgeIndex.DEFAULT_LIMIT : Math.min(limit, KnowledgeIndex.MAX_LIMIT)
        LocalDate today = LocalDate.now()
        List<Map> hits = []
        ProductTier tier = productTier(ec)
        if (tier.index != null) hits.addAll(tier.index.search(words, system, kind, cap, today, audience))

        String tenantTier = 'none'
        String tenant = tenantId?.trim()
        if (tenant) {
            if (isDeactivated(ec, tenant)) {
                tenantTier = 'deactivated'
                dropTenantIndex(tenant)
            } else {
                tenantTier = 'loaded'
                hits.addAll(withTenantIndex(ec, tenant) { KnowledgeIndex index -> index.search(words, system, kind, cap, today, audience) })
            }
        }
        hits.sort { Map a, Map b -> Float.compare((b.score ?: 0f) as float, (a.score ?: 0f) as float) }
        List<Map> out = hits.take(cap).collect { Map hit -> hit + [reviewBy: hit.reviewBy?.toString()] }
        return [hits: out, productTier: tier.index != null ? 'loaded' : 'absent', tenantTier: tenantTier]
    }

    /**
     * Every entry not past its reviewBy: the product tier's, then the named tenant's ACTIVE ones (none when the tenant is
     * deactivated, as in search), each tier by key, filtered by system, kind and audience when given:
     * [key, tier, title, systems, kind, audience].
     */
    static List<Map> catalog(def ec, String tenantId, String system, String kind, String audience) {
        LocalDate today = LocalDate.now()
        List<Map> out = []
        KnowledgeIndex productIndex = productTier(ec).index
        if (productIndex != null) out.addAll(productIndex.catalog(system, kind, audience, today))
        String tenant = tenantId?.trim()
        if (tenant) {
            if (isDeactivated(ec, tenant)) {
                dropTenantIndex(tenant)
            } else {
                out.addAll(withTenantIndex(ec, tenant) { KnowledgeIndex index -> index.catalog(system, kind, audience, today) })
            }
        }
        return out
    }

    /** The entry by key: the product tier first, then the named tenant's ACTIVE row. Null when neither holds it. */
    static Map entry(def ec, String tenantId, String key) {
        if (!key?.trim()) return null
        Map found = productTier(ec).index?.get(key.trim())
        if (found != null) return publicEntry(found)
        String tenant = tenantId?.trim()
        if (!tenant || isDeactivated(ec, tenant)) return null
        def row = firstRow(tenantRows(ec, tenant).condition('entryKey', key.trim()).condition('statusId', ACTIVE))
        return row == null ? null : publicEntry(rowToEntry(row))
    }

    /** Entries due for a re-read (reviewBy on or before today + withinDays, expired ones included): product, plus the tenant's. */
    static List<Map> forReview(def ec, String tenantId, int withinDays) {
        LocalDate due = LocalDate.now().plusDays(Math.max(withinDays, 0))
        List<Map> entries = productTier(ec).entries.findAll { Map e -> !((LocalDate) e.reviewBy).isAfter(due) }
        String tenant = tenantId?.trim()
        if (tenant && !isDeactivated(ec, tenant)) {
            tenantRows(ec, tenant).condition('statusId', ACTIVE)
                    .condition('reviewByDate', EntityCondition.LESS_THAN_EQUAL_TO, Date.valueOf(due))
                    .list().each { entries.add(rowToEntry(it)) }
        }
        return entries.sort { Map a, Map b -> ((LocalDate) a.reviewBy) <=> ((LocalDate) b.reviewBy) ?: (a.key as String) <=> (b.key as String) }
                .collect { Map e -> [key: e.key, tier: e.tier, title: e.title, source: e.source, owner: e.owner, reviewBy: e.reviewBy.toString()] }
    }

    /**
     * Every tenant's identifiers, for the leak check: [value, kind, caseSensitive, tenantId]. Company groups give
     * tenantId (case-sensitive) and label; connection URLs give host, the shop handle of a .myshopify.com host as
     * store and, for NetSuite, account. Cross-tenant on purpose, so only the encrypted-free URL fields are selected.
     */
    static List<Map> tenantIdentifiers(def ec) {
        Set<String> seen = new HashSet<String>()
        List<Map> out = []
        Closure addId = { String value, String kind, boolean caseSensitive, String tenantId ->
            String v = value?.trim()
            if (!v || !seen.add("${kind}|${tenantId}|${caseSensitive ? v : v.toLowerCase(Locale.ROOT)}".toString())) return
            out.add([value: v, kind: kind, caseSensitive: caseSensitive, tenantId: tenantId])
        }
        TenantScopedFinder.findGlobalUnscoped(ec, 'moqui.security.UserGroup', 'knowledge leak check: every tenant id and label')
                .condition('groupTypeEnumId', TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID)
                .selectField('userGroupId').selectField('description').useCache(false).list().each { group ->
            String tenant = group.userGroupId as String
            addId(tenant, 'tenantId', true, tenant)
            addId(group.description as String, 'label', false, tenant)
        }
        CONNECTION_URL_FIELDS.each { String entityName, String field ->
            if (!ec.entity.isEntityDefined(entityName)) return
            TenantScopedFinder.findGlobalUnscoped(ec, entityName, 'knowledge leak check: every tenant connection host')
                    .selectField('companyUserGroupId').selectField(field).useCache(false).list().each { row ->
                String tenant = row.companyUserGroupId as String
                String host = hostOf(row.get(field) as String)
                if (!host) return
                addId(host, 'host', false, tenant)
                addId(shopHandle(host), 'store', false, tenant)
                netsuiteAccounts(host).each { String account -> addId(account, 'account', false, tenant) }
            }
        }
        return out
    }

    // ---------------------------------------------------------------- writes (local staff only)

    /**
     * Upserts one tenant entry by (tenant, key). Refused, with nothing written, when direct writes are off, the text is
     * not a tenant entry, names another tenant's identifier, or holds customer personal data.
     */
    static Map store(def ec, String tenantId, String markdown) {
        String tenant = tenantId?.trim()
        if (!writesAllowed(ec) || !tenant) return null
        Map parsed
        try {
            parsed = KnowledgeEntryFile.parse(markdown, 'tenant:' + tenant)
        } catch (IllegalArgumentException e) {
            ec.message.addError(e.message)
            return null
        }
        String key = parsed.key as String
        if (parsed.tier != 'tenant') {
            ec.message.addError("Entry ${key} has tier ${parsed.tier}; only tier tenant entries are stored here.".toString())
            return null
        }
        List<String> reasons = writeCheckReasons(ec, tenant, markdown)
        if (reasons) {
            logger.warn("knowledge entry tenant:{}/{} refused: {}", tenant, key, reasons.join(', '))
            ec.message.addError("Entry ${key} was not stored: it holds ${reasons.join(', ')}.".toString())
            return null
        }

        Map fields = [companyUserGroupId: tenant, entryKey: key, title: parsed.title, body: parsed.body,
                      systems: (parsed.systems as List).join(','), entryKind: parsed.kind ?: null, tags: (parsed.tags as List).join(','),
                      sourceText: parsed.source, ownerName: parsed.owner, reviewByDate: Date.valueOf((LocalDate) parsed.reviewBy),
                      supersedesKey: parsed.supersedes ?: null, promotedToKey: parsed.promotedTo ?: null, audience: parsed.audience,
                      statusId: ACTIVE]
        def existing = firstRow(tenantRows(ec, tenant).condition('entryKey', key))
        boolean created = existing == null
        if (created) {
            ec.entity.makeValue(ENTRY_ENTITY).setAll(fields)
                    .set('knowledgeEntryId', TenantScopedFinder.mintId(ec, ENTRY_ENTITY, 'knowledgeEntryId', 'KE_'))
                    .set('createdByUserId', ec.user.userId).set('createdDate', ec.user.nowTimestamp).create()
        } else {
            def row = TenantScopedFinder.findOneOwnedByTenant(ec, ENTRY_ENTITY, 'knowledgeEntryId', existing.knowledgeEntryId, tenant,
                    'knowledge store: the row this tenant already holds under the key')
            if (row == null) { ec.message.addError("Entry ${key} was not found.".toString()); return null }
            row.setAll(fields).update()
        }
        invalidateAfterWrite(ec, tenant)
        return [entry: publicEntry(parsed + [tier: 'tenant']), created: created]
    }

    /**
     * The tenant-tier write check, shared by store and the config transfer import: the reason kinds the text cannot be
     * written to this tenant for (customer personal data, another tenant's identifier on this instance), never the
     * matched values. Empty when it may be written. No allow phrases: they apply to the product tier only.
     */
    static List<String> writeCheckReasons(def ec, String tenantId, String text) {
        List<String> reasons = []
        KnowledgeLeakCheck.shapeHits(text).findAll { CUSTOMER_DATA_SHAPES.contains(it) }.each { reasons.add("customer data (${it})".toString()) }
        List<Map> others = tenantIdentifiers(ec).findAll { Map id -> id.tenantId != tenantId }
        KnowledgeLeakCheck.identifierHits(text, others, null).each { reasons.add("another tenant's ${it}".toString()) }
        return reasons
    }

    /** Retires the tenant's entry with this key (kept for history, never searched). Same write gate as store. */
    static boolean retire(def ec, String tenantId, String key) {
        String tenant = tenantId?.trim()
        if (!writesAllowed(ec) || !tenant) return false
        def found = key?.trim() ? firstRow(tenantRows(ec, tenant).condition('entryKey', key.trim())) : null
        def row = found == null ? null : TenantScopedFinder.findOneOwnedByTenant(ec, ENTRY_ENTITY, 'knowledgeEntryId',
                found.knowledgeEntryId, tenant, 'knowledge retire: the row this tenant holds under the key')
        if (row == null) {
            ec.message.addError("Entry ${key ?: '(missing)'} was not found.".toString())
            return false
        }
        row.set('statusId', RETIRED).update()
        invalidateAfterWrite(ec, tenant)
        return true
    }

    /** Drops the tenant's cached index; the next search rebuilds it from the rows. */
    static void invalidate(String tenantId) {
        if (!tenantId) return
        synchronized (TENANT_LOCK) {
            GENERATIONS.put(tenantId, (GENERATIONS.get(tenantId) ?: 0L) + 1L)
            TENANT_INDEXES.remove(tenantId)?.close()
        }
    }

    // ---------------------------------------------------------------- product publish (Darpan admins)

    /**
     * Replaces the product tier's rows with these entries (markdown files, tier product). All or nothing: when any entry
     * fails to parse, is not tier product, fails the product leak check (honouring allowPhrases, the knowledge repo's
     * allow-phrases.txt lines), exceeds a column, or repeats a key, nothing is written and refused lists each such entry
     * [position (1-based), key when parsed, reasons]. An empty list is refused too (it would wipe the tier). Otherwise
     * every entry is upserted (an entry whose markdown hash and allow phrases match its row is left untouched) and every
     * row whose key is not in the set is deleted. dryRun answers the same counts and writes nothing.
     * Answers [created, updated, unchanged, removed, refused, dryRun].
     */
    static Map publishProduct(def ec, List entries, List allowPhrases, boolean dryRun) {
        Map out = [created: 0, updated: 0, unchanged: 0, removed: 0, refused: [], dryRun: dryRun]
        Map checked = checkProductEntries(entries, tenantIdentifiers(ec), allowPhrases)
        List<Map> refused = checked.refused as List<Map>
        if (refused) {
            out.refused = refused
            // Positions and reason kinds only: a parse reason can quote the entry.
            logger.warn("knowledge product publish refused, nothing written: {} of {} entries ({})", refused.size(),
                    entries?.size() ?: 0, refused.collect { Map r -> "#${r.position}: ${(r.reasons as List<String>).collect { it.replaceAll(/(?s):.*$/, '') }.join('/')}" }.join(', '))
            return out
        }

        Map<String, Object> existing = new LinkedHashMap<String, Object>()
        ec.entity.find(PRODUCT_ENTITY).useCache(false).list().each { existing.put(it.entryKey as String, it) }
        java.sql.Timestamp now = ec.user.nowTimestamp
        for (Map accepted in (checked.accepted as List<Map>)) {
            Map fields = productRowFields(accepted.parsed as Map) + [contentHash: accepted.contentHash, allowPhrases: accepted.allowPhrases ?: null]
            def row = existing.remove(fields.entryKey as String)
            if (row == null) {
                out.created = (out.created as int) + 1
                if (!dryRun) ec.entity.makeValue(PRODUCT_ENTITY).setAll(fields)
                        .set('publishedDate', now).set('publishedByUserId', ec.user.userId).create()
            } else if (row.contentHash == accepted.contentHash && (row.allowPhrases ?: '') == (accepted.allowPhrases ?: '')) {
                out.unchanged = (out.unchanged as int) + 1
            } else {
                out.updated = (out.updated as int) + 1
                if (!dryRun) row.setAll(fields).set('publishedDate', now).set('publishedByUserId', ec.user.userId).update()
            }
        }
        out.removed = existing.size()
        if (!dryRun) existing.values().each { it.delete() }
        if (!dryRun && ((out.created as int) + (out.updated as int) + (out.removed as int)) > 0) invalidateProductAfterWrite(ec)
        logger.info("knowledge product publish{}: {} created, {} updated, {} unchanged, {} removed", dryRun ? ' (dry run)' : '',
                out.created, out.updated, out.unchanged, out.removed)
        return out
    }

    /**
     * The publish's checks, no Moqui: [accepted: [[position, parsed, contentHash, allowPhrases (the allow phrases the text
     * holds, one per line)]], refused: [[position, key?, reasons]]]. identifiers is tenantIdentifiers' list.
     */
    static Map checkProductEntries(List entries, List<Map> identifiers, List allowPhrases) {
        List<Map> accepted = []
        List<Map> refused = []
        if (!entries) {
            refused.add([position: 0, reasons: ['no entries: an empty publish would remove the whole product tier']])
            return [accepted: accepted, refused: refused]
        }
        Set<String> allow = new LinkedHashSet<String>()
        (allowPhrases ?: []).each { Object line ->
            String phrase = line?.toString()?.trim()
            if (phrase && !phrase.startsWith('#')) allow.add(phrase)
        }
        Set<String> keys = new HashSet<String>()
        entries.eachWithIndex { Object raw, int i ->
            int position = i + 1
            String text = raw instanceof CharSequence ? raw.toString() : null
            List<String> reasons = []
            Map parsed = null
            String used = null
            if (!text?.trim()) {
                reasons.add('empty')
            } else {
                try {
                    parsed = KnowledgeEntryFile.parse(text, "entry #${position}".toString())
                } catch (IllegalArgumentException e) {
                    reasons.add("unparseable: ${e.message}".toString())
                }
                if (parsed != null && parsed.tier != 'product') reasons.add("tier ${parsed.tier}".toString())
                reasons.addAll(productLeakReasons(text, identifiers, allow))
                if (parsed != null) reasons.addAll(productRowLimitReasons(parsed))
                String lower = text.toLowerCase(Locale.ROOT)
                used = allow.findAll { lower.contains(it.toLowerCase(Locale.ROOT)) }.join('\n')
                if (used.length() > PRODUCT_ALLOW_PHRASES_MAX_CHARS) {
                    reasons.add("allow phrases used are ${used.length()} characters, limit ${PRODUCT_ALLOW_PHRASES_MAX_CHARS}".toString())
                }
                if (parsed != null && !keys.add(parsed.key as String)) reasons.add('duplicate key')
            }
            if (reasons) {
                Map refusal = [position: position] as Map
                if (parsed != null) refusal.key = parsed.key
                refusal.reasons = reasons
                refused.add(refusal)
            } else {
                accepted.add([position: position, parsed: parsed, contentHash: sha256(text), allowPhrases: used])
            }
        }
        return [accepted: accepted, refused: refused]
    }

    /** The column limits a product row adds to the parse caps, as reasons. */
    private static List<String> productRowLimitReasons(Map parsed) {
        Map<String, String> values = [kind: parsed.kind as String, system: (parsed.systems as List).join(','),
                                      owner: parsed.owner as String, tags: (parsed.tags as List).join(','), source: parsed.source as String]
        List<String> reasons = []
        PRODUCT_ROW_MAX_CHARS.each { String name, Integer cap ->
            String value = values.get(name)
            if (value != null && value.length() > cap) reasons.add("${name} is ${value.length()} characters, limit ${cap}".toString())
        }
        return reasons
    }

    private static Map productRowFields(Map parsed) {
        return [entryKey: parsed.key, title: parsed.title, body: parsed.body ?: null, systems: (parsed.systems as List).join(',') ?: null,
                entryKind: parsed.kind ?: null, tags: (parsed.tags as List).join(',') ?: null, sourceText: parsed.source,
                ownerName: parsed.owner, reviewByDate: Date.valueOf((LocalDate) parsed.reviewBy), supersedesKey: parsed.supersedes ?: null,
                audience: parsed.audience]
    }

    private static Map productRowToEntry(def row) {
        return [key       : row.entryKey, tier: 'product', systems: csv(row.systems as String), kind: row.entryKind ?: '',
                tags      : csv(row.tags as String), source: row.sourceText, owner: row.ownerName ?: KnowledgeEntryFile.DEFAULT_OWNER,
                reviewBy  : ((Date) row.reviewByDate).toLocalDate(), supersedes: row.supersedesKey ?: '', promotedTo: null,
                title     : row.title, body: row.body ?: '', audience: row.audience ?: KnowledgeEntryFile.defaultAudience('product')] as Map
    }

    /** A product row's text for the load-time leak check: every text column, lists written as the header writes them. */
    private static String productRowText(def row) {
        return [row.entryKey, row.title, row.body, csv(row.systems as String).join(', '), row.entryKind,
                csv(row.tags as String).join(', '), row.sourceText, row.ownerName, row.supersedesKey]
                .findAll { it }.join('\n')
    }

    private static List<String> lines(String value) {
        return (value ?: '').split('\n').collect { it.trim() }.findAll { it } as List<String>
    }

    private static String sha256(String text) {
        return MessageDigest.getInstance('SHA-256').digest(text.getBytes(StandardCharsets.UTF_8)).encodeHex().toString()
    }

    // ---------------------------------------------------------------- product loading

    /**
     * The product tier: files when PRODUCT_PATH_PROPERTY is set (loaded once per path, as before rows existed), otherwise
     * the ProductKnowledgeEntry rows, served from the built index until a publish here drops it or, at most every
     * PRODUCT_RECHECK_MILLIS, the rows' fingerprint shows another node published.
     */
    private static ProductTier productTier(def ec) {
        String path = System.getProperty(PRODUCT_PATH_PROPERTY)?.trim() ?: null
        ProductTier current = product
        if (current != null && current.path == path && (path != null || isFresh(current))) return current
        synchronized (PRODUCT_LOCK) {
            current = product
            if (current != null && current.path == path) {
                if (path != null || isFresh(current)) return current
                String fingerprint = productFingerprint(ec)
                if (fingerprint != null && fingerprint == current.fingerprint) {
                    current.checkedAt = System.currentTimeMillis()
                    return current
                }
            }
            product = path ? loadProduct(ec, path) : loadProductRows(ec)
            return product
        }
    }

    private static boolean isFresh(ProductTier tier) {
        return System.currentTimeMillis() - tier.checkedAt < PRODUCT_RECHECK_MILLIS
    }

    /**
     * Row count and the latest lastUpdatedStamp of the product rows: any publish that creates, updates or removes a row
     * changes one of them. Null when the rows cannot be read (the tier then rebuilds, and answers absent if still unreadable).
     */
    static String productFingerprint(def ec) {
        try {
            long count = TenantScopedFinder.findGlobalUnscopedPerRequest(ec, PRODUCT_ENTITY,
                    'knowledge product tier: instance-wide rows, has a publish changed them').useCache(false).count()
            List latest = TenantScopedFinder.findGlobalUnscopedPerRequest(ec, PRODUCT_ENTITY,
                    'knowledge product tier: instance-wide rows, the latest publish stamp')
                    .selectField('lastUpdatedStamp').orderBy('-lastUpdatedStamp').limit(1).useCache(false).list()
            Object stamp = latest ? latest.get(0).get('lastUpdatedStamp') : null
            return "${count}|${stamp instanceof java.util.Date ? ((java.util.Date) stamp).time : ''}".toString()
        } catch (Exception e) {
            logger.warn("knowledge product rows unreadable for the fingerprint ({})", e.class.simpleName)
            return null
        }
    }

    /** The product tier from the ProductKnowledgeEntry rows, each leak-checked again as a product file is. */
    private static ProductTier loadProductRows(def ec) {
        ProductTier tier = new ProductTier(path: null, checkedAt: System.currentTimeMillis())
        // Fingerprint first: a publish landing between the two reads costs one extra rebuild, never a stale tier kept.
        tier.fingerprint = productFingerprint(ec)
        List rows
        try {
            rows = TenantScopedFinder.findGlobalUnscoped(ec, PRODUCT_ENTITY, 'knowledge product tier: instance-wide rows, no tenant owns them')
                    .orderBy('entryKey').useCache(false).list()
        } catch (Exception e) {
            logger.warn("knowledge product tier absent: the product rows could not be read ({})", e.class.simpleName)
            tier.fingerprint = null
            return tier
        }
        if (rows.isEmpty()) {
            logger.info("knowledge product tier absent: {} is not set and no product entry is published", PRODUCT_PATH_PROPERTY)
            return tier
        }
        List<Map> identifiers = tenantIdentifiers(ec)
        int position = 0
        for (def row in rows) {
            position++
            List<String> reasons = productLeakReasons(productRowText(row), identifiers, lines(row.allowPhrases as String))
            if (reasons) {
                // The key itself may hold the hit, so the row is named by its position in key order only.
                logger.warn("knowledge product row #{} dropped: {}", position, reasons.join(', '))
                continue
            }
            tier.entries.add(productRowToEntry(row))
        }
        if (tier.entries.isEmpty()) {
            logger.warn("knowledge product tier absent: no product row loaded")
            return tier
        }
        tier.index = KnowledgeIndex.build(tier.entries)
        logger.info("knowledge product tier loaded from rows: {} entries, {} dropped", tier.entries.size(), rows.size() - tier.entries.size())
        return tier
    }

    /** Drops a rows-built product tier; the next read rebuilds it. A files-built tier is kept (rows do not feed it). */
    static void invalidateProduct() {
        synchronized (PRODUCT_LOCK) {
            if (product != null && product.path == null) product = null
        }
    }

    /** invalidateProduct now and again once the publish's transaction completes, as invalidateAfterWrite does for a tenant. */
    static void invalidateProductAfterWrite(def ec) {
        invalidateProduct()
        if (ec.transaction.isTransactionInPlace()) {
            ec.transaction.registerSynchronization(new Synchronization() {
                @Override void beforeCompletion() { }
                @Override void afterCompletion(int status) { invalidateProduct() }
            })
        }
    }

    /**
     * The leak check every product entry passes, file, publish or row alike: no private shape, and no tenant's
     * identifier once the allow phrases are lifted. Reason kinds only, never the matched value.
     */
    static List<String> productLeakReasons(String text, List<Map> identifiers, Collection<String> allowPhrases) {
        List<String> reasons = []
        KnowledgeLeakCheck.shapeHits(text).each { reasons.add("shape ${it}".toString()) }
        Set<String> allow = allowPhrases ? new LinkedHashSet<String>(allowPhrases) : null
        KnowledgeLeakCheck.identifierHits(text, identifiers, allow).each { reasons.add("tenant ${it}".toString()) }
        return reasons
    }

    private static ProductTier loadProduct(def ec, String path) {
        ProductTier tier = new ProductTier(path: path)
        Path root = Paths.get(path)
        Path productDir = root.resolve('product')
        if (!Files.isDirectory(productDir) || !Files.isReadable(productDir)) {
            logger.warn("knowledge product tier absent: {} has no readable product directory", path)
            return tier
        }
        List<Path> files
        try {
            Stream<Path> walk = Files.walk(productDir)
            try {
                files = walk.filter { Path p -> Files.isRegularFile(p) && p.fileName.toString().endsWith('.md') }.sorted()
                        .collect(Collectors.toList())
            } finally {
                walk.close()
            }
        } catch (IOException | UncheckedIOException e) {
            logger.warn("knowledge product tier absent: {} could not be listed ({})", path, e.class.simpleName)
            return tier
        }

        List<Map> identifiers = tenantIdentifiers(ec)
        Set<String> allowPhrases = allowPhrases(root)
        Set<String> keys = new HashSet<String>()
        int position = 0
        for (Path file in files) {
            position++
            String origin = root.relativize(file).toString()
            List<String> reasons = []
            Map parsed = null
            String text = null
            try {
                text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
            } catch (IOException ignored) {
                reasons.add('unreadable')
            }
            if (text != null) {
                try {
                    parsed = KnowledgeEntryFile.parse(text, origin)
                } catch (IllegalArgumentException ignored) {
                    reasons.add('unparseable')   // the parse message can quote the file, so only its kind is logged
                }
                if (parsed != null && parsed.tier != 'product') reasons.add("tier ${parsed.tier}".toString())
                reasons.addAll(productLeakReasons(text, identifiers, allowPhrases))
                if (parsed != null && !reasons && !keys.add(parsed.key as String)) reasons.add('duplicate key')
            }
            if (reasons) {
                // A hit in the text or in the path itself: the log line must not carry the path.
                boolean leak = reasons.any { it.startsWith('shape ') || it.startsWith('tenant ') } ||
                        KnowledgeLeakCheck.shapeHits(origin) || KnowledgeLeakCheck.identifierHits(origin, identifiers, null)
                logger.warn(dropLogLine(position, origin, reasons, leak))
                continue
            }
            tier.entries.add(parsed)
        }
        if (tier.entries.isEmpty()) {
            logger.warn("knowledge product tier absent: no entry under {} loaded", productDir)
            return tier
        }
        tier.index = KnowledgeIndex.build(tier.entries)
        logger.info("knowledge product tier loaded: {} entries, {} dropped", tier.entries.size(), files.size() - tier.entries.size())
        return tier
    }

    /**
     * The log line for a dropped product file. A shape or identifier hit could sit in the file's path or key itself, so
     * such a drop names the file by its position in the sorted walk and the first 8 hex of the SHA-1 of its relative
     * path, never the path; a parse, tier or duplicate drop names the path.
     */
    static String dropLogLine(int position, String origin, List<String> reasons, boolean leak) {
        if (!leak) return "knowledge entry ${origin} dropped: ${reasons.join(', ')}".toString()
        String sha = MessageDigest.getInstance('SHA-1').digest(origin.getBytes(StandardCharsets.UTF_8)).encodeHex().toString().take(8)
        return "knowledge entry #${position} (sha1 ${sha}) dropped: ${reasons.join(', ')}".toString()
    }

    /** The product repo's allow phrases: one per line, blank lines and # comments skipped. Absent or unreadable is none. */
    private static Set<String> allowPhrases(Path root) {
        Path file = root.resolve(ALLOW_PHRASES_FILE)
        Set<String> out = new LinkedHashSet<String>()
        if (!Files.isRegularFile(file)) return out
        try {
            Files.readAllLines(file, StandardCharsets.UTF_8).each { String line ->
                String phrase = line.trim()
                if (phrase && !phrase.startsWith('#')) out.add(phrase)
            }
        } catch (IOException ignored) {
            logger.warn("knowledge allow phrases unreadable under the product path; none applied")
        }
        return out
    }

    // ---------------------------------------------------------------- tenant indexes

    private static <T> T withTenantIndex(def ec, String tenant, Closure<T> work) {
        long generation
        synchronized (TENANT_LOCK) {
            KnowledgeIndex cached = TENANT_INDEXES.get(tenant)
            if (cached != null) return work.call(cached)
            generation = GENERATIONS.get(tenant) ?: 0L
        }
        List<Map> entries = tenantRows(ec, tenant).condition('statusId', ACTIVE).list().collect { rowToEntry(it) }
        KnowledgeIndex built = KnowledgeIndex.build(entries)
        synchronized (TENANT_LOCK) {
            KnowledgeIndex cached = TENANT_INDEXES.get(tenant)
            if (cached != null) {
                built.close()
                return work.call(cached)
            }
            if ((GENERATIONS.get(tenant) ?: 0L) == generation) {
                TENANT_INDEXES.put(tenant, built)
                while (TENANT_INDEXES.size() > TENANT_INDEX_CACHE_SIZE) {
                    Iterator<Map.Entry<String, KnowledgeIndex>> eldest = TENANT_INDEXES.entrySet().iterator()
                    eldest.next().value.close()
                    eldest.remove()
                }
                return work.call(built)
            }
        }
        // A write landed while this index was built: answer from it once, never cache it.
        try {
            return work.call(built)
        } finally {
            built.close()
        }
    }

    private static void dropTenantIndex(String tenant) {
        synchronized (TENANT_LOCK) {
            TENANT_INDEXES.remove(tenant)?.close()
        }
    }

    /**
     * Invalidates now and again once the write's transaction completes, so no search caches the pre-commit rows. Store,
     * retire and the config transfer / version restore apply all call it.
     */
    static void invalidateAfterWrite(def ec, String tenant) {
        invalidate(tenant)
        if (ec.transaction.isTransactionInPlace()) {
            ec.transaction.registerSynchronization(new Synchronization() {
                @Override void beforeCompletion() { }
                @Override void afterCompletion(int status) { invalidate(tenant) }
            })
        }
    }

    // ---------------------------------------------------------------- helpers

    /** The tenant's rows, always with an explicit tenant condition (the admin fence carries no tenant filter). */
    private static def tenantRows(def ec, String tenant) {
        return ec.entity.find(ENTRY_ENTITY).condition('companyUserGroupId', tenant).useCache(false)
    }

    /** The first row of a find, by list() (never one(): the key here is not the primary key). */
    private static def firstRow(def find) {
        def rows = find.list()
        return rows.isEmpty() ? null : rows.get(0)
    }

    private static boolean isDeactivated(def ec, String tenant) {
        def setting = TenantScopedFinder.findOneOwnedByTenant(ec, 'darpan.auth.TenantSetting', 'companyUserGroupId', tenant, tenant,
                'knowledge: is the tenant deactivated')
        return setting?.disabled == 'Y'
    }

    private static boolean writesAllowed(def ec) {
        if (System.getProperty(ALLOW_DIRECT_WRITES_PROPERTY) == 'true') return true
        ec.message.addError("Knowledge entries are written on a local instance only (${ALLOW_DIRECT_WRITES_PROPERTY} is not true here).".toString())
        return false
    }

    private static Map rowToEntry(def row) {
        return [key       : row.entryKey, tier: 'tenant', systems: csv(row.systems as String), kind: row.entryKind ?: '',
                tags      : csv(row.tags as String), source: row.sourceText, owner: row.ownerName ?: KnowledgeEntryFile.DEFAULT_OWNER,
                reviewBy  : ((Date) row.reviewByDate).toLocalDate(), supersedes: row.supersedesKey ?: '', promotedTo: row.promotedToKey ?: null, title: row.title,
                body      : row.body ?: '', audience: row.audience ?: 'agent'] as Map
    }

    /** The entry as services answer it: reviewBy as yyyy-MM-dd. */
    private static Map publicEntry(Map entry) {
        return [key: entry.key, tier: entry.tier, systems: entry.systems, kind: entry.kind, tags: entry.tags, source: entry.source,
                owner: entry.owner, reviewBy: entry.reviewBy?.toString(), supersedes: entry.supersedes, promotedTo: entry.promotedTo, title: entry.title, body: entry.body,
                audience: KnowledgeEntryFile.audienceOf(entry)]
    }

    private static List<String> csv(String value) {
        return (value ?: '').split(',').collect { it.trim() }.findAll { it } as List<String>
    }

    /** The lower-cased host of a URL (scheme optional); null for blank, unparseable or dot-less hosts such as localhost. */
    private static String hostOf(String url) {
        String text = url?.trim()
        if (!text) return null
        String host
        try {
            host = new URI(text.contains('://') ? text : 'https://' + text).host
        } catch (URISyntaxException ignored) {
            return null
        }
        host = host?.toLowerCase(Locale.ROOT)
        return host && host.contains('.') ? host : null
    }

    /** The shop handle of a Shopify host (kb-shop.myshopify.com -> kb-shop); null for any other host. */
    private static String shopHandle(String host) {
        if (!host?.endsWith('.myshopify.com')) return null
        String label = host.substring(0, host.indexOf('.'))
        return label ?: null
    }

    /**
     * The NetSuite account id a host names (1234567-sb1.restlets.api.netsuite.com): the label as written, its
     * 1234567_SB1 form, and the numeric production account.
     */
    private static List<String> netsuiteAccounts(String host) {
        if (!host?.endsWith('.netsuite.com')) return []
        String label = host.substring(0, host.indexOf('.'))
        if (!(label ==~ /\d{4,}(-[a-z]+\d*)?/)) return []
        Set<String> out = new LinkedHashSet<String>([label, label.replace('-', '_').toUpperCase(Locale.ROOT), label.replaceAll(/-.*$/, '')])
        return new ArrayList<String>(out)
    }
}
