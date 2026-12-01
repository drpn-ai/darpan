package darpan.knowledge

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import java.time.LocalDate

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** Pure unit tests (no Moqui) for the in-memory Lucene knowledge index. Entries are synthetic. */
class KnowledgeIndexTests {

    private static final LocalDate TODAY = LocalDate.of(2026, 10, 30)
    private KnowledgeIndex index

    private static Map entry(String key, String title, List<String> systems, String kind, List<String> tags, String body,
                             LocalDate reviewBy = LocalDate.of(2027, 6, 1)) {
        return [key: key, tier: 'product', systems: systems, kind: kind, tags: tags, source: 'probe', owner: 'Jo Doe',
                reviewBy: reviewBy, supersedes: null, title: title, body: body] as Map
    }

    @BeforeEach
    void setUp() {
        index = KnowledgeIndex.build([
                entry('oms-gql-query-cost-cap', 'OMS GraphQL caps one query at 1000 cost', ['hotwax'], 'limit',
                        ['graphql', 'QUERY_COST_BUDGET'], 'A single query over the cost cap is rejected. ' + ('x' * 400)),
                entry('ns-suiteql-row-limit', 'SuiteQL returns at most 1000 rows', ['netsuite'], 'limit',
                        ['suiteql', 'pagination'], 'Page with offset when more rows are needed.'),
                entry('ns-status-codes', 'NetSuite status codes are single letters', ['netsuite'], 'gotcha',
                        ['status'], 'Billed is B, pending billing is F.'),
                entry('shopify-order-window', 'Shopify hides orders older than sixty days', ['shopify'], 'gotcha',
                        ['orders', 'window'], 'Request the read all orders scope.'),
                entry('audit-rule-two', 'Audit rule for open returns', ['hotwax', 'netsuite'], 'rule',
                        ['R2', 'returns'], 'Returns open past the window are flagged.'),
                entry('stale-note', 'Expired returns note', ['hotwax'], 'rule',
                        ['returns'], 'This one is past its review date.', LocalDate.of(2026, 10, 29)),
        ])
    }

    @AfterEach
    void tearDown() { index?.close() }

    private List<String> keys(List<Map> hits) { hits.collect { it.get('key') as String } }

    @Test
    void findsByWords() {
        List<Map> hits = index.search('query cost cap', null, null, 5, TODAY)
        assertFalse(hits.isEmpty())
        assertEquals('oms-gql-query-cost-cap', hits.get(0).get('key'))
        assertEquals('product', hits.get(0).get('tier'))
    }

    @Test
    void findsAnExactCode() {
        assertEquals('oms-gql-query-cost-cap', index.search('QUERY_COST_BUDGET', null, null, 5, TODAY).get(0).get('key'))
        assertEquals('audit-rule-two', index.search('R2', null, null, 5, TODAY).get(0).get('key'))
    }

    @Test
    void filtersBySystemAndKind() {
        List<Map> ns = index.search('status rows returns', 'netsuite', null, 20, TODAY)
        assertFalse(ns.isEmpty())
        ns.each { assertTrue(['ns-suiteql-row-limit', 'ns-status-codes', 'audit-rule-two'].contains(it.get('key'))) }
        List<Map> limits = index.search('query rows cap', null, 'limit', 20, TODAY)
        assertEquals(['oms-gql-query-cost-cap', 'ns-suiteql-row-limit'] as Set, keys(limits) as Set)
    }

    @Test
    void excludesExpired() {
        assertFalse(keys(index.search('returns', null, null, 20, TODAY)).contains('stale-note'))
        assertTrue(keys(index.search('returns', null, null, 20, LocalDate.of(2026, 10, 29))).contains('stale-note'))
    }

    @Test
    void limitsAndSnippets() {
        assertTrue(index.search('returns query rows orders status', null, null, 0, TODAY).size() <= 5)
        assertTrue(index.search('returns query rows orders status', null, null, 50, TODAY).size() <= 20)
        index.search('query cost cap', null, null, 5, TODAY).each { assertTrue(((String) it.get('snippet')).length() <= 300) }
        assertEquals(300, ((String) index.search('query cost cap', null, null, 5, TODAY).get(0).get('snippet')).length())
    }

    @Test
    void emptyAndStopwordQueries() {
        ['', '   ', 'the and of', '?!', null].each { String q ->
            assertEquals([], index.search(q, null, null, 5, TODAY))
        }
    }

    @Test
    void getReturnsTheWholeEntry() {
        assertTrue(((String) index.get('oms-gql-query-cost-cap').get('body')).length() > 300)
        assertNull(index.get('nope'))
        assertNotNull(index.get('ns-status-codes'))
        assertEquals(6, index.size())
    }

    // ---------------------------------------------------------------- audience

    private static Map aud(String key, String tier, String audience, List<String> systems = ['hotwax'], String kind = 'limit',
                           LocalDate reviewBy = LocalDate.of(2099, 1, 1)) {
        Map e = [key: key, tier: tier, systems: systems, kind: kind, tags: ['otter'], source: 'probe', owner: 'Jo Doe',
                 reviewBy: reviewBy, supersedes: null, title: "Otter note ${key}".toString(), body: 'The otter reads pages.'] as Map
        if (audience != null) e.put('audience', audience)
        return e
    }

    /** product: one per audience plus one with none (dev); tenant: one with none (agent) and one marked dev; one expired agent. */
    private static KnowledgeIndex audienceIndex() {
        return KnowledgeIndex.build([
                aud('p-agent', 'product', 'agent', ['Shopify'], 'Gotcha'),
                aud('p-team', 'product', 'team'),
                aud('p-dev', 'product', 'dev'),
                aud('p-none', 'product', null, ['netsuite', 'hotwax']),
                aud('t-none', 'tenant', null, [], ''),
                aud('t-dev', 'tenant', 'dev'),
                aud('t-upper', 'tenant', 'AGENT'),
                aud('p-agent-stale', 'product', 'agent', ['hotwax'], 'limit', TODAY.minusDays(1)),
                aud('p-agent-today', 'product', 'agent', ['hotwax'], 'limit', TODAY),
        ])
    }

    @Test
    void searchFiltersByAudience() {
        KnowledgeIndex idx = audienceIndex()
        try {
            assertEquals(['p-agent', 'p-agent-today', 't-none', 't-upper'] as Set, keys(idx.search('otter', null, null, 20, TODAY, 'agent')) as Set,
                    'a tenant entry with no audience is for the agent; a product one is not; an expired one never returns')
            assertEquals(['p-team'], keys(idx.search('otter', null, null, 20, TODAY, 'team')))
            assertEquals(['p-dev', 'p-none', 't-dev'] as Set, keys(idx.search('otter', null, null, 20, TODAY, 'dev')) as Set)
            assertEquals(['p-agent', 'p-agent-today', 't-none', 't-upper'] as Set, keys(idx.search('otter', null, null, 20, TODAY, ' AGENT ')) as Set,
                    'the filter ignores case and spaces')
            assertEquals([], idx.search('otter', null, null, 20, TODAY, 'everyone'), 'an unknown reader sees nothing, never everything')
            idx.search('otter', null, null, 20, TODAY, 'agent').each { assertEquals('agent', it.get('audience')) }
        } finally {
            idx.close()
        }
    }

    @Test
    void searchWithoutAnAudienceIsTheOldSearch() {
        KnowledgeIndex idx = audienceIndex()
        try {
            List<String> all = keys(idx.search('otter', null, null, 20, TODAY))
            assertEquals(8, all.size(), 'every entry but the expired one')
            assertEquals(all, keys(idx.search('otter', null, null, 20, TODAY, null)))
            assertEquals(all, keys(idx.search('otter', null, null, 20, TODAY, '  ')), 'a blank audience is no filter')
            Map hit = idx.search('otter', 'shopify', null, 20, TODAY).find { it.get('key') == 'p-agent' }
            assertEquals('agent', hit.get('audience'), 'hits carry the audience')
            assertEquals('dev', idx.search('otter', 'netsuite', null, 20, TODAY).get(0).get('audience'), 'p-none: the product default')
        } finally {
            idx.close()
        }
        // the fixture entries above carry no audience at all: every one is a product entry, so dev
        index.search('returns query rows orders status', null, null, 20, TODAY).each { assertEquals('dev', it.get('audience')) }
        assertEquals([], index.search('returns', null, null, 20, TODAY, 'agent'))
    }

    @Test
    void audienceCombinesWithSystemAndKind() {
        KnowledgeIndex idx = audienceIndex()
        try {
            assertEquals(['p-agent'], keys(idx.search('otter', 'shopify', 'gotcha', 20, TODAY, 'agent')))
            assertEquals([], idx.search('otter', 'shopify', null, 20, TODAY, 'dev'))
            assertEquals(['p-none'], keys(idx.search('otter', 'netsuite', null, 20, TODAY, 'dev')))
        } finally {
            idx.close()
        }
    }

    @Test
    void catalogListsLiveEntriesByKey() {
        KnowledgeIndex idx = audienceIndex()
        try {
            List<Map> all = idx.catalog(null, null, null, TODAY)
            assertEquals(['p-agent', 'p-agent-today', 'p-dev', 'p-none', 'p-team', 't-dev', 't-none', 't-upper'], keys(all),
                    'sorted by key; expired yesterday is out, due today is in')
            assertEquals(['key', 'tier', 'title', 'systems', 'kind', 'audience'] as Set, all.get(0).keySet(), 'no body, snippet or score')
            Map pAgent = all.get(0)
            assertEquals('product', pAgent.get('tier'))
            assertEquals('Otter note p-agent', pAgent.get('title'))
            assertEquals(['Shopify'], pAgent.get('systems'), 'systems as written')
            assertEquals('Gotcha', pAgent.get('kind'))
            assertEquals('agent', all.find { it.get('key') == 't-none' }.get('audience'))
            assertEquals('agent', all.find { it.get('key') == 't-upper' }.get('audience'), 'lower-cased')
            assertEquals('dev', all.find { it.get('key') == 'p-none' }.get('audience'))
            assertEquals([], all.find { it.get('key') == 't-none' }.get('systems'))
            assertEquals('', all.find { it.get('key') == 't-none' }.get('kind'))

            assertTrue(keys(idx.catalog(null, null, null, TODAY.minusDays(1))).contains('p-agent-stale'), 'live on its own last day')
            assertTrue(keys(idx.catalog(null, null, null, null)).containsAll(['p-agent', 't-none']), 'no date: today')
            assertFalse(keys(idx.catalog(null, null, null, null)).contains('p-agent-stale'))
        } finally {
            idx.close()
        }
    }

    @Test
    void catalogFilters() {
        KnowledgeIndex idx = audienceIndex()
        try {
            assertEquals(['p-agent', 'p-agent-today', 't-none', 't-upper'], keys(idx.catalog(null, null, 'agent', TODAY)))
            assertEquals(['p-agent', 'p-agent-today', 't-none', 't-upper'], keys(idx.catalog(null, null, ' Agent ', TODAY)))
            assertEquals(['p-team'], keys(idx.catalog(null, null, 'team', TODAY)))
            assertEquals([], idx.catalog(null, null, 'everyone', TODAY))
            assertEquals(['p-agent'], keys(idx.catalog('SHOPIFY', null, null, TODAY)), 'system ignores case')
            assertEquals(['p-none'], keys(idx.catalog('netsuite', null, null, TODAY)), 'any one of its systems')
            assertEquals(['p-agent'], keys(idx.catalog(null, 'gotcha', null, TODAY)), 'kind ignores case')
            assertEquals(['p-agent-today', 't-upper'], keys(idx.catalog('hotwax', 'limit', 'agent', TODAY)), 'all three at once')
            assertEquals(keys(idx.catalog(null, null, null, TODAY)), keys(idx.catalog(' ', '', '  ', TODAY)), 'blank filters are none')
            KnowledgeIndex empty = KnowledgeIndex.build([])
            try { assertEquals([], empty.catalog(null, null, null, TODAY)) } finally { empty.close() }
        } finally {
            idx.close()
        }
    }

    /** A default locale whose lower-casing differs (Turkish dotless i) changes no filter or code match. */
    @Test
    void lowerCasingIgnoresTheDefaultLocale() {
        Locale before = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag('tr-TR'))
        KnowledgeIndex turkish = null
        try {
            turkish = KnowledgeIndex.build([entry('imap-limit', 'IMAP pages stop at fifty', ['IMAP'], 'LIMIT', ['IMAP_PAGE'], 'Paging stops.')])
            assertEquals(['imap-limit'], turkish.search('pages', 'imap', 'limit', 5, TODAY)*.key)
            assertEquals(['imap-limit'], turkish.search('IMAP_PAGE', null, null, 5, TODAY)*.key)
        } finally {
            turkish?.close()
            Locale.setDefault(before)
        }
    }
}
