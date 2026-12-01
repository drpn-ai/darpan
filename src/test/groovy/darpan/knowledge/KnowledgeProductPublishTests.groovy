package darpan.knowledge

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-161. KnowledgeSupport.checkProductEntries, the publish's checks, with no Moqui: every refusal kind, and what an
 * accepted entry carries into its row. Tenants, labels and entries are synthetic.
 */
class KnowledgeProductPublishTests {

    private static final List<Map> IDENTIFIERS = [
            [value: 'KB_ACME', kind: 'tenantId', caseSensitive: true, tenantId: 'KB_ACME'],
            [value: 'Fencepost', kind: 'label', caseSensitive: false, tenantId: 'KB_GAMMA'],
    ] as List<Map>

    @Test
    void anEmptyPublishIsRefused() {
        [null, []].each { List entries ->
            Map out = KnowledgeSupport.checkProductEntries(entries, IDENTIFIERS, null)
            assertEquals([], out.accepted)
            assertEquals(1, (out.refused as List).size())
            Map refusal = (out.refused as List<Map>)[0]
            assertEquals(0, refusal.position)
            assertTrue((refusal.reasons as List<String>)[0].contains('empty publish'), "${refusal}")
        }
    }

    @Test
    void eachRefusalNamesItsPositionKeyAndReasons() {
        List entries = [
                entry('good-one', 'Good one', 'A plain product fact.'),
                '# No header at all\n\nJust text.\n',
                entry('tenant-tier', 'Tenant tier', 'Not a product entry.').replace('tier: product', 'tier: tenant'),
                entry('has-email', 'Has an email', 'Write to ops@acme.example about it.'),
                entry('names-tenant', 'Names a tenant', 'Only KB_ACME sets this field.'),
                entry('good-one', 'Good one again', 'The same key twice.'),
                '   ',
                42,
        ]
        Map out = KnowledgeSupport.checkProductEntries(entries, IDENTIFIERS, null)
        assertEquals([1], (out.accepted as List<Map>)*.position)
        Map<Integer, Map> refused = (out.refused as List<Map>).collectEntries { [(it.position as Integer): it] }
        assertEquals([2, 3, 4, 5, 6, 7, 8], refused.keySet().sort())

        assertTrue((refused[2].reasons as List<String>)[0].startsWith('unparseable: entry #2: missing header'), "${refused[2]}")
        assertEquals(null, refused[2].key, 'no key when it did not parse')
        assertEquals([key: 'tenant-tier', reasons: ['tier tenant']], refused[3].subMap(['key', 'reasons']))
        assertEquals(['shape email'], refused[4].reasons)
        assertEquals(['tenant tenantId'], refused[5].reasons, 'the identifier kind, never its value')
        assertEquals([key: 'good-one', reasons: ['duplicate key']], refused[6].subMap(['key', 'reasons']))
        assertEquals(['empty'], refused[7].reasons)
        assertEquals(['empty'], refused[8].reasons, 'a non-string entry is no entry')
    }

    @Test
    void allowPhrasesLiftOnlyThePhraseAndTravelWithTheEntry() {
        List<String> allow = ['# generic words only', '', '  fencepost errors  ', 'unused phrase']
        Map out = KnowledgeSupport.checkProductEntries([
                entry('allowed', 'Paging', 'Paging has Fencepost Errors at the last page.'),
                entry('bare-label', 'Owner', 'These reads are run by Fencepost.'),
                entry('no-phrase', 'Plain', 'Nothing to lift here.'),
        ], IDENTIFIERS, allow)
        List<Map> accepted = out.accepted as List<Map>
        assertEquals(['allowed', 'no-phrase'], accepted.collect { (it.parsed as Map).key })
        assertEquals('fencepost errors', accepted[0].allowPhrases, 'only the phrases the text holds, comments and blanks skipped')
        assertEquals('', accepted[1].allowPhrases)
        assertEquals([[position: 2, key: 'bare-label', reasons: ['tenant label']]], out.refused)
    }

    @Test
    void columnLimitsAreRefusalsNotDatabaseErrors() {
        String longSource = 's' * 1024
        String longTags = (1..200).collect { "tag${it}" }.join(', ')
        String okSource = 'x' * 900
        Map out = KnowledgeSupport.checkProductEntries([
                entry('long-source', 'Long source', 'Body.').replace('source: synthetic test', "source: ${longSource}"),
                entry('long-tags', 'Long tags', 'Body.').replace('tags: walrus', "tags: ${longTags}"),
                entry('long-kind', 'Long kind', 'Body.').replace('kind: api-limit', "kind: ${'k' * 64}"),
                entry('ok-source', 'Ok source', 'Body.').replace('source: synthetic test', "source: ${okSource}"),
        ], IDENTIFIERS, null)
        assertEquals(['ok-source'], (out.accepted as List<Map>).collect { (it.parsed as Map).key }, 'a product source may run past 255')
        List<Map> refused = out.refused as List<Map>
        assertEquals(['source is 1024 characters, limit 1023'], refused.find { it.key == 'long-source' }.reasons)
        assertTrue((refused.find { it.key == 'long-tags' }.reasons as List<String>)[0].startsWith('tags is '), "${refused}")
        assertEquals(['kind is 64 characters, limit 63'], refused.find { it.key == 'long-kind' }.reasons)
    }

    @Test
    void contentHashIsTheMarkdownsSha256() {
        String text = entry('hashed', 'Hashed', 'Same text, same hash.')
        Map first = (KnowledgeSupport.checkProductEntries([text], IDENTIFIERS, null).accepted as List<Map>)[0]
        Map again = (KnowledgeSupport.checkProductEntries([text], IDENTIFIERS, null).accepted as List<Map>)[0]
        Map changed = (KnowledgeSupport.checkProductEntries([text + 'More.\n'], IDENTIFIERS, null).accepted as List<Map>)[0]
        assertTrue((first.contentHash as String) ==~ /[0-9a-f]{64}/, "${first.contentHash}")
        assertEquals(first.contentHash, again.contentHash)
        assertNotEquals(first.contentHash, changed.contentHash)
    }

    @Test
    void theLeakCheckIsTheFileLoadsOwn() {
        assertEquals(['shape email', 'tenant tenantId'],
                KnowledgeSupport.productLeakReasons('KB_ACME at ops@acme.example', IDENTIFIERS, null))
        assertEquals([], KnowledgeSupport.productLeakReasons('fencepost errors again', IDENTIFIERS, ['fencepost errors']))
        assertEquals(['tenant label'], KnowledgeSupport.productLeakReasons('fencepost errors again', IDENTIFIERS, null))
    }

    private static String entry(String key, String title, String body) {
        return "---\nid: ${key}\ntier: product\nsystem: oms\nkind: api-limit\ntags: walrus\nsource: synthetic test\n" +
                "reviewBy: 2099-01-01\n---\n# ${title}\n\n${body}\n"
    }
}
