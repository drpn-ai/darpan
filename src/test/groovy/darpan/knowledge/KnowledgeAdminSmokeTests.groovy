package darpan.knowledge

import darpan.admin.AuditLogTestSupport

import darpan.admin.AdminAccessSupport
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.Moqui
import org.moqui.context.ArtifactAuthorizationException
import org.moqui.context.ExecutionContext

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Date
import java.sql.Timestamp
import java.time.LocalDate

import static org.junit.jupiter.api.Assertions.*
import static darpan.reconciliation.support.TestHelpers.upsert

/**
 * DAR-BE-161. admin.KnowledgeAdminServices over darpan.knowledge.KnowledgeSupport: staff search and write the knowledge
 * base, and no path returns one tenant's entry to another or lets a tenant's identifiers into the product tier. Every
 * call runs with authz ON as a real super admin on a thread of its own (the AdminServicesSmokeTests pattern), so the
 * admin fence carries no tenant filter and only the explicit tenant conditions keep tenants apart. Tenants, hosts and
 * entries are synthetic.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KnowledgeAdminSmokeTests {

    private static final String SVC = "admin.KnowledgeAdminServices"
    private static final String ENTRY = "darpan.knowledge.KnowledgeEntry"
    private static final String PRODUCT_ROW = "darpan.knowledge.ProductKnowledgeEntry"
    private static final String ACME = "KB_ACME"
    private static final String BETA = "KB_BETA"
    /** A synthetic tenant whose label is a common word, for the product tier's allow phrases. */
    private static final String GAMMA = "KB_GAMMA"
    private static final String SUPER_ID = "KB_SUPER"
    private static final String SUPER_USERNAME = "kb.super"
    private static final String EDITOR_ID = "KB_EDITOR"
    private static final String EDITOR_USERNAME = "kb.editor"
    private static final String SHOPIFY_HOST = "kb-acme-test.myshopify.com"
    private static final String NS_ACCOUNT = "1234567-sb1"
    private static final String WRITES = "darpan.knowledge.allowDirectWrites"
    private static final String PRODUCT_PATH = "darpan.knowledge.productPath"
    private static final Timestamp T0 = Timestamp.valueOf("2026-01-01 00:00:00")

    private ExecutionContext ec
    private Path productRoot

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "knowledge-admin")
        ec.entity.makeDataLoader().location("component://darpan/data/SecuritySeedData.xml").dummyFks(true).load()

        upsert(ec, "moqui.security.UserAccount", [userId: SUPER_ID, username: SUPER_USERNAME, userFullName: "KB Super",
                emailAddress: "kb.super@example.com", disabled: "N", requirePasswordChange: "N"])
        upsert(ec, "moqui.security.UserAccount", [userId: EDITOR_ID, username: EDITOR_USERNAME, userFullName: "KB Editor",
                emailAddress: "kb.editor@example.com", disabled: "N", requirePasswordChange: "N"])
        upsert(ec, "moqui.security.UserGroupMember", [userGroupId: "DARPAN_SUPER_ADMIN", userId: SUPER_ID, fromDate: T0])
        upsert(ec, "moqui.security.UserGroupMember", [userGroupId: "DARPAN_USER", userId: EDITOR_ID, fromDate: T0])
        [(ACME): "Acme Synthetic", (BETA): "Beta Synthetic", (GAMMA): "Fencepost"].each { String tenant, String label ->
            upsert(ec, "moqui.security.UserGroup", [userGroupId: tenant, description: label,
                    groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
        }
        upsert(ec, "moqui.security.UserGroupMember", [userGroupId: ACME, userId: EDITOR_ID, fromDate: T0])
        upsert(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: ACME, userId: EDITOR_ID,
                permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID, fromDate: T0])
        upsert(ec, "moqui.security.UserPreference", [userId: SUPER_ID, preferenceKey: TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY,
                preferenceValue: ACME])
        upsert(ec, "moqui.security.UserPreference", [userId: EDITOR_ID, preferenceKey: TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY,
                preferenceValue: ACME])
        upsert(ec, "darpan.shopify.ShopifyAuthConfig", [shopifyAuthConfigId: "KB_ACME_SHOP", companyUserGroupId: ACME,
                shopApiUrl: "https://${SHOPIFY_HOST}/admin/api".toString(), apiVersion: "2025-01"])
        upsert(ec, "darpan.reconciliation.NsAuthConfig", [nsAuthConfigId: "KB_BETA_NS", companyUserGroupId: BETA,
                tokenUrl: "https://${NS_ACCOUNT}.suitetalk.api.netsuite.com/services/rest/auth/oauth2/v1/token".toString()])

        productRoot = Files.createTempDirectory("kb-product-")
        Path oms = Files.createDirectories(productRoot.resolve("product/oms"))
        Path nested = Files.createDirectories(productRoot.resolve("product/shopify/deep"))
        Files.writeString(oms.resolve("walrus-good-one.md"), productFile("walrus-good-one", "Walrus paging rule",
                "The walrus read pages by cursor and retries twice."))
        Files.writeString(oms.resolve("walrus-good-two.md"), productFile("walrus-good-two", "Walrus refund timing",
                "A walrus refund lands after the capture settles."))
        Files.writeString(nested.resolve("walrus-good-three.md"), productFile("walrus-good-three", "Walrus bulk export",
                "Bulk walrus exports finish within the hour."))
        Files.writeString(oms.resolve("walrus-no-header.md"), "# Walrus without a header\n\nThe walrus has no header.\n")
        Files.writeString(oms.resolve("walrus-bad-date.md"), productFile("walrus-bad-date", "Walrus bad date",
                "The walrus date is written the wrong way.").replace("reviewBy: 2099-01-01", "reviewBy: 31/01/2027"))
        Files.writeString(oms.resolve("walrus-bad-email.md"), productFile("walrus-bad-email", "Walrus contact",
                "Write to ops@acme.example about the walrus."))
        Files.writeString(oms.resolve("walrus-bad-tenant.md"), productFile("walrus-bad-tenant", "Walrus owner",
                "The walrus field is set by KB_BETA only."))
        // Allow phrases live beside product/ in the product repo; they lift a generic phrase, never the bare label.
        Files.writeString(productRoot.resolve("allow-phrases.txt"), "# generic words only\n\nfencepost errors\n")
        Files.writeString(oms.resolve("narwhal-allowed.md"), productFile("narwhal-allowed", "Narwhal paging",
                "Narwhal paging has fencepost errors at the last page.", "narwhal"))
        Files.writeString(oms.resolve("narwhal-bare-label.md"), productFile("narwhal-bare-label", "Narwhal owner",
                "Narwhal reads are run by Fencepost.", "narwhal"))
        // Audience (puffin entries): agent, team, and one with an audience the parser refuses (dropped). Product expiry is
        // KnowledgeIndexTests' (an expired product file would also show in forReviewListsDueEntries).
        Path puffin = Files.createDirectories(productRoot.resolve("product/puffin"))
        Files.writeString(puffin.resolve("puffin-agent.md"), productFile("puffin-agent", "Puffin agent note",
                "The puffin read is for the agent.", "puffin", "agent"))
        Files.writeString(puffin.resolve("puffin-team.md"), productFile("puffin-team", "Puffin team note",
                "The puffin read is for the team.", "puffin", "team").replace("system: oms", "system: shopify"))
        Files.writeString(puffin.resolve("puffin-bad-audience.md"), productFile("puffin-bad-audience", "Puffin bad audience",
                "The puffin read names no known reader.", "puffin", "everyone"))
        ec.message.clearErrors()
    }

    @AfterAll
    void cleanup() {
        System.clearProperty(WRITES)
        System.clearProperty(PRODUCT_PATH)
        productRoot?.toFile()?.deleteDir()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void reset() {
        [ENTRY, PRODUCT_ROW, "darpan.auth.TenantSetting", "darpan.config.TenantConfigPending"].each {
            ec.entity.find(it).disableAuthz().deleteAll()
        }
        AuditLogTestSupport.wipe(ec)
        [ACME, BETA].each { KnowledgeSupport.invalidate(it) }
        KnowledgeSupport.invalidateProduct()
        System.setProperty(WRITES, "true")
        System.setProperty(PRODUCT_PATH, productRoot.toString())
        ec.message.clearErrors()
    }

    @AfterEach
    void clearWrites() {
        System.clearProperty(WRITES)
    }

    // ---------------------------------------------------------------- tenants apart

    @Test
    void crossTenantSearchNeverLeaks() {
        assertNoErrors(store(BETA, tenantFile("beta-zebra", "Beta joins on the zebra field", "The zebra field joins both sides.")))

        Map asAcme = kb("search#Knowledge", [tenantUserGroupId: ACME, words: "zebra field", limit: 20])
        assertNoErrors(asAcme)
        assertEquals("loaded", asAcme.result.tenantTier)
        assertTrue((asAcme.result.hits as List<Map>).every { it.key != "beta-zebra" }, "KB_ACME never sees KB_BETA's entry: ${asAcme.result.hits}")
        assertTrue((asAcme.result.hits as List<Map>).every { it.tier != "tenant" })

        Map asBeta = kb("search#Knowledge", [tenantUserGroupId: BETA, words: "zebra field", limit: 20])
        assertNoErrors(asBeta)
        List<Map> hits = asBeta.result.hits as List<Map>
        assertEquals(["beta-zebra"], hits*.key)
        assertEquals("tenant", hits[0].tier)
        assertEquals("Beta joins on the zebra field", hits[0].title)

        Map productOnly = kb("search#Knowledge", [words: "zebra field", limit: 20])
        assertEquals("none", productOnly.result.tenantTier)
        assertTrue((productOnly.result.hits as List<Map>).isEmpty(), "no tenant named: the product tier only")
    }

    @Test
    void crossTenantGetFails() {
        assertNoErrors(store(BETA, tenantFile("beta-only", "Beta only entry", "Only the beta tenant has this.")))
        assertNoErrors(store(ACME, tenantFile("shared-key", "Acme copy", "The acme side of a shared key.")))
        assertNoErrors(store(BETA, tenantFile("shared-key", "Beta copy", "The beta side of a shared key.")))

        Map fromAcme = kb("get#KnowledgeEntry", [tenantUserGroupId: ACME, key: "beta-only"])
        assertNoErrors(fromAcme)
        assertNull(fromAcme.result.entry, "KB_ACME cannot read KB_BETA's entry by its key")

        Map fromBeta = kb("get#KnowledgeEntry", [tenantUserGroupId: BETA, key: "beta-only"])
        assertEquals("Beta only entry", (fromBeta.result.entry as Map)?.title, "positive control: the owner reads it")

        assertEquals("Acme copy", (kb("get#KnowledgeEntry", [tenantUserGroupId: ACME, key: "shared-key"]).result.entry as Map).title)
        assertEquals("Beta copy", (kb("get#KnowledgeEntry", [tenantUserGroupId: BETA, key: "shared-key"]).result.entry as Map).title)
        assertNull(kb("get#KnowledgeEntry", [key: "beta-only"]).result.entry, "no tenant named: product only")

        Map unknown = kb("get#KnowledgeEntry", [tenantUserGroupId: "KB_NOPE", key: "beta-only"])
        assertTrue(unknown.errors.any { it.contains("Tenant KB_NOPE was not found.") }, "${unknown.errors}")
    }

    @Test
    void writeNamingAnotherTenantIsRefused() {
        Map refused = store(ACME, tenantFile("names-beta", "Names the other tenant", "Rows here come from KB_BETA as well."))
        assertTrue(refused.hasError as boolean, "naming another tenant's id is refused")
        assertTrue(refused.errors.any { it.contains("tenantId") }, "the refusal names the identifier kind: ${refused.errors}")
        assertFalse(refused.errors.any { it.contains(BETA) }, "the refusal never repeats the matched value: ${refused.errors}")
        assertEquals(0L, entryCount(ACME))

        Map label = store(ACME, tenantFile("names-beta-label", "Names the other label", "Beta Synthetic runs a second store."))
        assertTrue(label.hasError as boolean, "another tenant's label is refused too")
        Map host = store(BETA, tenantFile("names-acme-host", "Names the other host", "Reads come from ${SHOPIFY_HOST} too."))
        assertTrue(host.hasError as boolean, "another tenant's connection host is refused")
        Map handle = store(BETA, tenantFile("names-acme-shop", "Names the other shop", "The KB-ACME-TEST admin shows it."))
        assertTrue(handle.hasError as boolean, "another tenant's shop handle is refused")
        assertTrue(handle.errors.any { it.contains("another tenant's store") }, "${handle.errors}")
        assertFalse(handle.errors.any { it.toLowerCase().contains("kb-acme-test") }, "${handle.errors}")
        assertEquals(0L, entryCount(BETA))

        Map own = store(ACME, tenantFile("names-acme", "Names itself", "Rows here come from KB_ACME via ${SHOPIFY_HOST}."))
        assertNoErrors(own)
        assertEquals(true, own.result.created)
        assertEquals(1L, entryCount(ACME))
    }

    @Test
    void customerPersonalDataIsRefused() {
        Map email = store(ACME, tenantFile("has-email", "Has an email", "Ask ops@acme.example about it."))
        assertTrue(email.hasError as boolean)
        assertTrue(email.errors.any { it.contains("email") }, "${email.errors}")
        assertFalse(email.errors.any { it.contains("ops@acme.example") })
        assertEquals(0L, entryCount(ACME))

        Map order = store(ACME, tenantFile("has-order", "Has an order id", "Order M1088731 shows the split."))
        assertNoErrors(order)
        assertEquals("has-order", (order.result.entry as Map).key)
        assertEquals(1L, entryCount(ACME))
    }

    // ---------------------------------------------------------------- product tier

    @Test
    void productLoadDropsBadFilesOnly() {
        Map out = kb("search#Knowledge", [words: "walrus", limit: 20])
        assertNoErrors(out)
        assertEquals("loaded", out.result.productTier)
        assertEquals("none", out.result.tenantTier)
        List<Map> hits = out.result.hits as List<Map>
        assertEquals(["walrus-good-one", "walrus-good-three", "walrus-good-two"], (hits*.key as List<String>).sort())
        assertTrue(hits.every { it.tier == "product" })
        ["walrus-bad-date", "walrus-bad-email", "walrus-bad-tenant"].each { String key ->
            assertNull(kb("get#KnowledgeEntry", [key: key]).result.entry, "${key} is never served")
        }
        Map good = kb("get#KnowledgeEntry", [tenantUserGroupId: ACME, key: "walrus-good-two"]).result.entry as Map
        assertEquals("product", good.tier)
        assertEquals("2099-01-01", good.reviewBy)
    }

    @Test
    void productAllowPhrasesLiftOnlyThePhrase() {
        Map out = kb("search#Knowledge", [words: "narwhal", limit: 20])
        assertNoErrors(out)
        assertEquals(["narwhal-allowed"], (out.result.hits as List<Map>)*.key, "the allow phrase lifts the generic use only")
        assertNull(kb("get#KnowledgeEntry", [key: "narwhal-bare-label"]).result.entry, "the bare label is still a tenant identifier")
    }

    @Test
    void tenantWritesIgnoreTheAllowPhrases() {
        Map refused = store(ACME, tenantFile("acme-fence", "Acme fence", "Paging has fencepost errors."))
        assertTrue(refused.hasError as boolean, "allow phrases are product-only: ${refused.errors}")
        assertTrue(refused.errors.any { it.contains("another tenant's label") }, "${refused.errors}")
    }

    @Test
    void dropLogLineHidesThePathOnALeak() {
        String origin = "product/oms/kb-acme-test.md"
        String leak = KnowledgeSupport.dropLogLine(7, origin, ["tenant store"], true)
        assertTrue(leak ==~ /knowledge entry #7 \(sha1 [0-9a-f]{8}\) dropped: tenant store/, leak)
        assertFalse(leak.contains("kb-acme"), leak)
        assertEquals("knowledge entry ${origin} dropped: unparseable".toString(), KnowledgeSupport.dropLogLine(7, origin, ["unparseable"], false))
    }

    @Test
    void productPathAbsent() {
        assertNoErrors(store(ACME, tenantFile("acme-walrus", "Acme walrus note", "The acme walrus is tenant data.")))

        System.clearProperty(PRODUCT_PATH)
        Map unset = kb("search#Knowledge", [tenantUserGroupId: ACME, words: "walrus", limit: 20])
        assertNoErrors(unset)
        assertEquals("absent", unset.result.productTier)
        assertEquals(["acme-walrus"], (unset.result.hits as List<Map>)*.key)

        System.setProperty(PRODUCT_PATH, productRoot.resolve("no-such-dir").toString())
        Map missing = kb("search#Knowledge", [tenantUserGroupId: ACME, words: "walrus", limit: 20])
        assertNoErrors(missing)
        assertEquals("absent", missing.result.productTier)
        assertEquals(["acme-walrus"], (missing.result.hits as List<Map>)*.key)

        System.setProperty(PRODUCT_PATH, productRoot.toString())
        Map back = kb("search#Knowledge", [tenantUserGroupId: ACME, words: "walrus", limit: 20])
        assertEquals("loaded", back.result.productTier)
        assertEquals(4, (back.result.hits as List).size(), "three product hits and the tenant's one, merged")
    }

    // ---------------------------------------------------------------- writes

    @Test
    void writesNeedTheProperty() {
        insertRow("KE_KB_1", ACME, "kept", "Kept entry")
        System.clearProperty(WRITES)

        Map stored = store(ACME, tenantFile("not-allowed", "Not allowed", "Writes are off here."))
        assertTrue(stored.hasError as boolean)
        assertTrue(stored.errors.any { it.contains(WRITES) }, "${stored.errors}")
        assertEquals(1L, entryCount(ACME), "nothing written")

        Map retired = kb("retire#KnowledgeEntry", [tenantUserGroupId: ACME, key: "kept"])
        assertTrue(retired.hasError as boolean)
        assertEquals("ACTIVE", ec.entity.find(ENTRY).condition("knowledgeEntryId", "KE_KB_1").disableAuthz().useCache(false).list()[0].statusId)
    }

    @Test
    void storeMapsPromotedToToPromotedToKey() {
        String md = tenantFile("promo-key", "Promoted lesson", "Rewritten as a product entry.").replace("source: synthetic test\n", "source: synthetic test\npromotedTo: some-product-key\n")
        assertNoErrors(store(ACME, md))
        def row = ec.entity.find(ENTRY).condition("companyUserGroupId", ACME).condition("entryKey", "promo-key").disableAuthz().useCache(false).list()[0]
        assertEquals("some-product-key", row.promotedToKey)
    }

    @Test
    void searchSeesWritesAtOnce() {
        Map first = store(ACME, tenantFile("quick-write", "Quokka timing rule", "The quokka rule changes at noon."))
        assertNoErrors(first)
        assertEquals(true, first.result.created)
        assertEquals(["quick-write"], (kb("search#Knowledge", [tenantUserGroupId: ACME, words: "quokka"]).result.hits as List<Map>)*.key)

        Map again = store(ACME, tenantFile("quick-write", "Quokka timing rule, revised", "The quokka rule changes at midnight."))
        assertNoErrors(again)
        assertEquals(false, again.result.created, "an upsert by tenant and key")
        assertEquals(1L, entryCount(ACME))
        assertEquals(["Quokka timing rule, revised"],
                (kb("search#Knowledge", [tenantUserGroupId: ACME, words: "midnight"]).result.hits as List<Map>)*.title)

        Map retired = kb("retire#KnowledgeEntry", [tenantUserGroupId: ACME, key: "quick-write"])
        assertNoErrors(retired)
        assertEquals(true, retired.result.ok)
        assertTrue((kb("search#Knowledge", [tenantUserGroupId: ACME, words: "quokka"]).result.hits as List).isEmpty())
        assertNull(kb("get#KnowledgeEntry", [tenantUserGroupId: ACME, key: "quick-write"]).result.entry, "a retired entry is not served")

        Map otherTenant = kb("retire#KnowledgeEntry", [tenantUserGroupId: BETA, key: "quick-write"])
        assertTrue(otherTenant.hasError as boolean, "KB_BETA cannot retire KB_ACME's key")

        List audits = ec.entity.find("darpan.admin.AdminAuditLog").condition("targetType", "KnowledgeEntry").disableAuthz().useCache(false).list()
        assertEquals(["${ACME}:quick-write".toString()] * 3, audits*.targetId, "two stores and one retire, each audited; the refusal is not")
    }

    @Test
    void deactivatedTenantHasNoTenantHits() {
        assertNoErrors(store(ACME, tenantFile("acme-heron", "Heron mapping", "The heron field maps one to one.")))
        assertEquals(["acme-heron"], (kb("search#Knowledge", [tenantUserGroupId: ACME, words: "heron"]).result.hits as List<Map>)*.key)

        assertNoErrors(callAs(SUPER_USERNAME, "admin.TenantAdminServices.deactivate#Tenant", [tenantUserGroupId: ACME]))
        Map out = kb("search#Knowledge", [tenantUserGroupId: ACME, words: "heron"])
        assertNoErrors(out)
        assertEquals("deactivated", out.result.tenantTier)
        assertTrue((out.result.hits as List).isEmpty())
    }

    @Test
    void forReviewListsDueEntries() {
        String soon = LocalDate.now().plusDays(5).toString()
        assertNoErrors(store(ACME, tenantFile("due-soon", "Due soon", "Read again shortly.").replace("reviewBy: 2099-01-01", "reviewBy: ${soon}")))
        assertNoErrors(store(ACME, tenantFile("due-later", "Due later", "Read again much later.")))
        assertNoErrors(store(BETA, tenantFile("beta-due", "Beta due", "Beta reads again shortly.").replace("reviewBy: 2099-01-01", "reviewBy: ${soon}")))

        Map out = kb("get#KnowledgeForReview", [tenantUserGroupId: ACME])
        assertNoErrors(out)
        assertEquals(["due-soon"], (out.result.entries as List<Map>)*.key, "within 14 days, this tenant only")
        assertEquals(soon, (out.result.entries as List<Map>)[0].reviewBy)
    }

    // ---------------------------------------------------------------- audience

    @Test
    void searchFiltersByAudience() {
        assertNoErrors(store(ACME, tenantFile("acme-puffin", "Acme puffin note", "The acme puffin is for the agent.")))
        assertNoErrors(store(ACME, tenantFile("acme-puffin-dev", "Acme puffin dev note", "The acme puffin is for engineers.", "dev")))
        assertNoErrors(store(BETA, tenantFile("beta-puffin", "Beta puffin note", "The beta puffin is for the agent.")))
        assertEquals("agent", row(ACME, "acme-puffin").audience, "the tier default is stored, not left empty")
        assertEquals("dev", row(ACME, "acme-puffin-dev").audience)

        Map agent = kb("search#Knowledge", [tenantUserGroupId: ACME, words: "puffin", limit: 20, audience: "agent"])
        assertNoErrors(agent)
        assertEquals(["acme-puffin", "puffin-agent"], ((agent.result.hits as List<Map>)*.key as List<String>).sort(),
                "agent entries of both tiers; never another tenant's or a dropped file")
        assertTrue((agent.result.hits as List<Map>).every { it.audience == "agent" })

        Map all = kb("search#Knowledge", [tenantUserGroupId: ACME, words: "puffin", limit: 20])
        assertNoErrors(all)
        assertEquals(["acme-puffin", "acme-puffin-dev", "puffin-agent", "puffin-team"], ((all.result.hits as List<Map>)*.key as List<String>).sort(),
                "no audience: every reader's, as before")
        assertEquals(["puffin-team"], (kb("search#Knowledge", [words: "puffin", limit: 20, audience: "team"]).result.hits as List<Map>)*.key)

        assertEquals("agent", (kb("get#KnowledgeEntry", [tenantUserGroupId: ACME, key: "acme-puffin"]).result.entry as Map).audience)
        assertEquals("team", (kb("get#KnowledgeEntry", [key: "puffin-team"]).result.entry as Map).audience)
        assertEquals("dev", (kb("get#KnowledgeEntry", [key: "walrus-good-one"]).result.entry as Map).audience, "a product file without one: dev")
        assertNull(kb("get#KnowledgeEntry", [key: "puffin-bad-audience"]).result.entry, "an unknown audience drops the file")

        Map refused = store(ACME, tenantFile("acme-puffin-bad", "Acme puffin bad", "Capital letters are refused.", "Agent"))
        assertTrue(refused.hasError as boolean)
        assertTrue(refused.errors.any { it.contains("audience must be agent, team or dev") }, "${refused.errors}")
        assertNull(row(ACME, "acme-puffin-bad"))
    }

    @Test
    void aRowWithoutAnAudienceIsForTheAgent() {
        insertRow("KE_KB_OLD", ACME, "old-puffin", "Old puffin row")
        assertNull(row(ACME, "old-puffin").audience, "a row written before audience existed")
        assertEquals("agent", (kb("get#KnowledgeEntry", [tenantUserGroupId: ACME, key: "old-puffin"]).result.entry as Map).audience)
        assertEquals(["old-puffin"], (catalogAs(ACME, null, null, "agent").findAll { it.tier == "tenant" })*.key)
    }

    @Test
    void catalogListsProductThenTenant() {
        assertNoErrors(store(ACME, tenantFile("acme-puffin", "Acme puffin note", "The acme puffin is for the agent.")))
        assertNoErrors(store(ACME, tenantFile("acme-puffin-dev", "Acme puffin dev note", "The acme puffin is for engineers.", "dev")))
        assertNoErrors(store(ACME, tenantFile("acme-puffin-old", "Acme puffin old", "Past its date.").replace("reviewBy: 2099-01-01", "reviewBy: 2020-01-01")))
        assertNoErrors(store(ACME, tenantFile("acme-puffin-gone", "Acme puffin gone", "Retired.")))
        assertNoErrors(kb("retire#KnowledgeEntry", [tenantUserGroupId: ACME, key: "acme-puffin-gone"]))
        assertNoErrors(store(BETA, tenantFile("beta-puffin", "Beta puffin note", "The beta puffin is for the agent.")))

        List<Map> all = catalogAs(ACME, null, null, null)
        assertEquals(["narwhal-allowed", "puffin-agent", "puffin-team", "walrus-good-one", "walrus-good-three", "walrus-good-two",
                      "acme-puffin", "acme-puffin-dev"], all*.key,
                "product by key, then the tenant's live ACTIVE rows by key; no expired, retired, dropped or other tenant's entry")
        assertEquals(["product"] * 6 + ["tenant"] * 2, all*.tier)
        Map acme = all.find { it.key == "acme-puffin" }
        assertEquals([key: "acme-puffin", tier: "tenant", title: "Acme puffin note", systems: ["oms"], kind: "join-key", audience: "agent"], acme)

        assertEquals(["puffin-agent", "acme-puffin"], catalogAs(ACME, null, null, "agent")*.key)
        assertEquals(["puffin-team"], catalogAs(ACME, "shopify", null, null)*.key)
        assertEquals(["acme-puffin", "acme-puffin-dev"], catalogAs(ACME, null, "join-key", null)*.key)
        assertEquals(["acme-puffin-dev"], catalogAs(ACME, "oms", "join-key", "dev")*.key)
        assertEquals(["puffin-agent"], catalogAs(null, null, null, "agent")*.key, "no tenant: the product tier only")
        assertEquals(["puffin-agent", "beta-puffin"], catalogAs(BETA, null, null, "agent")*.key)

        assertNoErrors(callAs(SUPER_USERNAME, "admin.TenantAdminServices.deactivate#Tenant", [tenantUserGroupId: ACME]))
        assertEquals(["puffin-agent"], catalogAs(ACME, null, null, "agent")*.key, "a deactivated tenant adds nothing")
    }

    // ---------------------------------------------------------------- product tier as rows (publish#ProductKnowledge)

    @Test
    void publishRefusalsWriteNothing() {
        assertNoErrors(publish([productFile("otter-kept", "Otter kept", "The otter fact stays.", "otter")]))
        String keptHash = productRow("otter-kept").contentHash
        AuditLogTestSupport.wipe(ec)

        Map leak = publish([productFile("otter-kept", "Otter kept, edited", "Edited.", "otter"),
                            productFile("otter-names-beta", "Otter owner", "The otter field is set by KB_BETA only.", "otter")])
        assertNoErrors(leak)
        assertEquals([[position: 2, key: "otter-names-beta", reasons: ["tenant tenantId"]]], leak.result.refused)
        assertEquals([0, 0, 0, 0], [leak.result.created, leak.result.updated, leak.result.unchanged, leak.result.removed])

        Map duplicate = publish([productFile("otter-dup", "Otter one", "One.", "otter"), productFile("otter-dup", "Otter two", "Two.", "otter")])
        assertEquals([[position: 2, key: "otter-dup", reasons: ["duplicate key"]]], duplicate.result.refused)

        Map unparseable = publish(["no header here"])
        assertTrue(((unparseable.result.refused as List<Map>)[0].reasons as List<String>)[0].startsWith("unparseable: entry #1"))

        Map tenantTier = publish([tenantFile("otter-tenant", "Otter tenant", "A tenant entry.")])
        assertEquals(["tier tenant"], (tenantTier.result.refused as List<Map>)[0].reasons)

        Map empty = publish([])
        assertTrue(empty.hasError as boolean, "an empty list never wipes the tier")

        assertEquals(["otter-kept"], ec.entity.find(PRODUCT_ROW).disableAuthz().useCache(false).list()*.entryKey, "every refusal wrote nothing")
        assertEquals(keptHash, productRow("otter-kept").contentHash)
        assertTrue(ec.entity.find("darpan.admin.AdminAuditLog").condition("targetType", "ProductKnowledge").disableAuthz().useCache(false).list().isEmpty(),
                "a refusal is not audited")
    }

    @Test
    void publishReplacesTheWholeSetAndLeavesUnchangedRowsAlone() {
        Map first = publish([productFile("otter-a", "Otter a", "Alpha.", "otter"), productFile("otter-b", "Otter b", "Bravo.", "otter"),
                             productFile("otter-c", "Otter c", "Charlie.", "otter")])
        assertNoErrors(first)
        assertEquals([3, 0, 0, 0], [first.result.created, first.result.updated, first.result.unchanged, first.result.removed])
        def a = productRow("otter-a")
        assertEquals(SUPER_ID, a.publishedByUserId)
        assertEquals("oms", a.systems)
        assertEquals("dev", a.audience, "a product entry without an audience is for engineers")

        Map second = publish([productFile("otter-a", "Otter a", "Alpha.", "otter"), productFile("otter-b", "Otter b", "Bravo, revised.", "otter"),
                              productFile("otter-d", "Otter d", "Delta.", "otter")])
        assertNoErrors(second)
        assertEquals([1, 1, 1, 1], [second.result.created, second.result.updated, second.result.unchanged, second.result.removed])
        assertEquals(false, second.result.dryRun)
        assertEquals(["otter-a", "otter-b", "otter-d"], ec.entity.find(PRODUCT_ROW).orderBy("entryKey").disableAuthz().useCache(false).list()*.entryKey)
        assertEquals(a.lastUpdatedStamp, productRow("otter-a").lastUpdatedStamp, "an unchanged entry is not rewritten")
        assertEquals("Bravo, revised.", productRow("otter-b").body)

        List audits = ec.entity.find("darpan.admin.AdminAuditLog").condition("targetType", "ProductKnowledge").orderBy("auditTimestamp")
                .disableAuthz().useCache(false).list()
        assertEquals(2, audits.size())
        assertEquals("Published product knowledge: 1 added, 1 replaced, 1 unchanged, 1 removed.", audits[1].detailText)
    }

    @Test
    void dryRunWritesNothing() {
        assertNoErrors(publish([productFile("otter-a", "Otter a", "Alpha.", "otter")]))
        AuditLogTestSupport.wipe(ec)
        Map dry = publish([productFile("otter-b", "Otter b", "Bravo.", "otter"), productFile("otter-c", "Otter c", "Charlie.", "otter")], null, true)
        assertNoErrors(dry)
        assertEquals([2, 0, 0, 1], [dry.result.created, dry.result.updated, dry.result.unchanged, dry.result.removed])
        assertEquals(true, dry.result.dryRun)
        assertEquals(["otter-a"], ec.entity.find(PRODUCT_ROW).disableAuthz().useCache(false).list()*.entryKey)
        assertTrue(ec.entity.find("darpan.admin.AdminAuditLog").disableAuthz().useCache(false).list().isEmpty(), "a dry run is not audited")
    }

    @Test
    void rowsServeTheProductTierWithoutAPath() {
        System.clearProperty(PRODUCT_PATH)
        assertEquals("absent", kb("search#Knowledge", [words: "otter"]).result.productTier, "no path and no rows")

        assertNoErrors(publish([productFile("otter-agent", "Otter agent note", "The otter read is for the agent.", "otter", "agent"),
                                productFile("otter-team", "Otter team note", "The otter read is for the team.", "otter", "team"),
                                productFile("otter-dev", "Otter dev note", "The otter read is for engineers.", "otter"),
                                productFile("otter-fence", "Otter paging", "Otter paging has fencepost errors at the last page.", "otter")],
                ["# generic words only", "fencepost errors"]))
        assertEquals("fencepost errors", productRow("otter-fence").allowPhrases)
        assertNoErrors(store(ACME, tenantFile("acme-otter", "Acme otter", "The acme otter is tenant data.")))

        Map all = kb("search#Knowledge", [tenantUserGroupId: ACME, words: "otter", limit: 20])
        assertNoErrors(all)
        assertEquals("loaded", all.result.productTier)
        assertEquals(["acme-otter", "otter-agent", "otter-dev", "otter-fence", "otter-team"], ((all.result.hits as List<Map>)*.key as List<String>).sort(),
                "published rows, the allow-phrased one included, merged with the tenant's")
        assertEquals(["acme-otter", "otter-agent"], ((kb("search#Knowledge", [tenantUserGroupId: ACME, words: "otter", limit: 20, audience: "agent"])
                .result.hits as List<Map>)*.key as List<String>).sort())

        assertEquals(["otter-agent", "otter-dev", "otter-fence", "otter-team", "acme-otter"], catalogAs(ACME, null, null, null)*.key)
        assertEquals(["otter-team"], catalogAs(null, null, null, "team")*.key)
        Map entry = kb("get#KnowledgeEntry", [key: "otter-team"]).result.entry as Map
        assertEquals([key: "otter-team", tier: "product", title: "Otter team note", audience: "team", reviewBy: "2099-01-01", systems: ["oms"]],
                entry.subMap(["key", "tier", "title", "audience", "reviewBy", "systems"]))
        assertEquals("The otter read is for the team.", entry.body)

        System.setProperty(PRODUCT_PATH, productRoot.toString())
        Map files = kb("search#Knowledge", [words: "otter walrus", limit: 20])
        assertEquals("loaded", files.result.productTier)
        assertFalse((files.result.hits as List).isEmpty())
        assertTrue((files.result.hits as List<Map>).every { (it.key as String).startsWith("walrus-") }, "a set path serves files, never rows: ${files.result.hits}")
        assertNull(kb("get#KnowledgeEntry", [key: "otter-team"]).result.entry)
    }

    @Test
    void rowsAreLeakCheckedAgainAtLoad() {
        System.clearProperty(PRODUCT_PATH)
        insertProductRow("otter-clean", "Otter clean", "A clean otter fact.", null)
        insertProductRow("otter-leak", "Otter leak", "Written straight to the table: KB_BETA owns this.", null)
        insertProductRow("otter-phrase", "Otter phrase", "Paging has fencepost errors.", "fencepost errors")
        insertProductRow("otter-bare", "Otter bare", "Run by Fencepost.", "fencepost errors")

        Map out = kb("search#Knowledge", [words: "otter", limit: 20])
        assertNoErrors(out)
        assertEquals(["otter-clean", "otter-phrase"], ((out.result.hits as List<Map>)*.key as List<String>).sort(),
                "a row naming a tenant is dropped as a file would be; its stored allow phrase lifts only the phrase")
    }

    @Test
    void anotherNodesPublishShowsAfterTheFingerprintCheck() {
        System.clearProperty(PRODUCT_PATH)
        assertNoErrors(publish([productFile("otter-first", "Otter first", "The first otter fact.", "otter")]))
        assertEquals(["otter-first"], (kb("search#Knowledge", [words: "otter"]).result.hits as List<Map>)*.key, "a publish here shows at once")
        def built = KnowledgeSupport.@product

        insertProductRow("otter-elsewhere", "Otter elsewhere", "Published on another node.", null)
        assertEquals(["otter-first"], (kb("search#Knowledge", [words: "otter"]).result.hits as List<Map>)*.key, "served from the index inside the minute")

        built.checkedAt = 0L
        assertEquals(["otter-elsewhere", "otter-first"], ((kb("search#Knowledge", [words: "otter"]).result.hits as List<Map>)*.key as List<String>).sort(),
                "the fingerprint changed, so the tier is rebuilt")
        def rebuilt = KnowledgeSupport.@product
        assertNotSame(built, rebuilt)

        rebuilt.checkedAt = 0L
        kb("search#Knowledge", [words: "otter"])
        assertSame(rebuilt, KnowledgeSupport.@product, "an unchanged fingerprint keeps the built index")
        assertTrue(rebuilt.checkedAt > 0L)
    }

    // ---------------------------------------------------------------- access and identifiers

    @Test
    void superAdminOnly() {
        Map fenced = callAs(EDITOR_USERNAME, "${SVC}.search#Knowledge".toString(), [words: "walrus"])
        assertNotNull(fenced.authzDenied, "the DARPAN_ADMIN_API fence refuses a tenant editor")

        Map gated = callAs(EDITOR_USERNAME, "${SVC}.search#Knowledge".toString(), [tenantUserGroupId: ACME, words: "walrus"], true)
        assertNull(gated.authzDenied)
        assertEquals([AdminAccessSupport.SUPER_ADMIN_REQUIRED_MESSAGE], gated.errors)
        assertNull(gated.result?.hits)
    }

    @Test
    void identifiersCoverTenantsAndHosts() {
        Map out = kb("get#KnowledgeIdentifiers", [:])
        assertNoErrors(out)
        List<Map> ids = out.result.identifiers as List<Map>
        assertNotNull(ids.find { it.value == ACME && it.kind == "tenantId" && it.tenantId == ACME && it.caseSensitive == true })
        assertNotNull(ids.find { it.value == "Acme Synthetic" && it.kind == "label" && it.tenantId == ACME })
        assertNotNull(ids.find { it.value == SHOPIFY_HOST && it.kind == "host" && it.tenantId == ACME })
        assertNotNull(ids.find { it.value == "kb-acme-test" && it.kind == "store" && it.tenantId == ACME && it.caseSensitive == false },
                "a .myshopify.com host gives its shop handle")
        assertNull(ids.find { it.kind == "store" && it.tenantId == BETA }, "a NetSuite host gives no shop handle")
        assertNotNull(ids.find { it.value == "${NS_ACCOUNT}.suitetalk.api.netsuite.com" && it.kind == "host" && it.tenantId == BETA })
        assertNotNull(ids.find { it.value == NS_ACCOUNT && it.kind == "account" && it.tenantId == BETA })
        assertTrue(ids.every { it.tenantId != "DARPAN_USER" }, "only company groups are tenants")
    }

    // ---------------------------------------------------------------- helpers

    private static String productFile(String key, String title, String body, String tags = "walrus", String audience = null) {
        return "---\nid: ${key}\ntier: product\nsystem: oms\nkind: api-limit\ntags: ${tags}\nsource: synthetic test\n" +
                (audience ? "audience: ${audience}\n" : "") + "reviewBy: 2099-01-01\n---\n# ${title}\n\n${body}\n"
    }

    private static String tenantFile(String key, String title, String body, String audience = null) {
        return "---\nid: ${key}\ntier: tenant\nsystem: oms\nkind: join-key\nsource: synthetic test\n" +
                (audience ? "audience: ${audience}\n" : "") + "reviewBy: 2099-01-01\n---\n# ${title}\n\n${body}\n"
    }

    private Map publish(List entries, List allowPhrases = null, boolean dryRun = false) {
        Map params = [entries: entries, dryRun: dryRun]
        if (allowPhrases != null) params.allowPhrases = allowPhrases
        return kb("publish#ProductKnowledge", params)
    }

    private def productRow(String key) {
        List rows = ec.entity.find(PRODUCT_ROW).condition("entryKey", key).disableAuthz().useCache(false).list()
        return rows ? rows[0] : null
    }

    /** A row written straight to the table (another node's publish, or a hand edit): no publish checks ran on it. */
    private void insertProductRow(String key, String title, String body, String allowPhrases) {
        ec.entity.makeValue(PRODUCT_ROW).setAll([entryKey: key, title: title, body: body, systems: "oms", tags: "otter",
                sourceText: "synthetic", ownerName: "Aditi Patel", reviewByDate: Date.valueOf("2099-01-01"), audience: "agent",
                allowPhrases: allowPhrases, contentHash: "0" * 64, publishedDate: new Timestamp(System.currentTimeMillis())]).create()
    }

    private def row(String tenant, String key) {
        List rows = ec.entity.find(ENTRY).condition("companyUserGroupId", tenant).condition("entryKey", key).disableAuthz().useCache(false).list()
        return rows ? rows[0] : null
    }

    /**
     * KnowledgeSupport.catalog as the super admin on a thread of its own. Called outside any service, so entity authz is
     * off here: in the app the calling service's grant covers the read, and the tenant condition is catalog's own.
     */
    private List<Map> catalogAs(String tenant, String system, String kind, String audience) {
        Map holder = [:]
        Thread worker = new Thread({
            ExecutionContext tec = Moqui.getExecutionContextFactory().getExecutionContext()
            try {
                if (!tec.user.internalLoginUser(SUPER_USERNAME)) throw new IllegalStateException("could not log in ${SUPER_USERNAME}")
                tec.artifactExecution.disableAuthz()
                holder.result = KnowledgeSupport.catalog(tec, tenant, system, kind, audience)
            } catch (Throwable t) {
                holder.failure = t
            } finally {
                tec.destroy()
            }
        } as Runnable, "knowledge-catalog")
        worker.start()
        worker.join()
        if (holder.failure) throw (Throwable) holder.failure
        return holder.result as List<Map>
    }

    private Map store(String tenant, String markdown) {
        return kb("store#KnowledgeEntry", [tenantUserGroupId: tenant, markdown: markdown])
    }

    private Map kb(String verbNoun, Map params) {
        return callAs(SUPER_USERNAME, "${SVC}.${verbNoun}".toString(), params)
    }

    private long entryCount(String tenant) {
        return ec.entity.find(ENTRY).condition("companyUserGroupId", tenant).disableAuthz().useCache(false).count()
    }

    private void insertRow(String id, String tenant, String key, String title) {
        ec.entity.makeValue(ENTRY).setAll([knowledgeEntryId: id, companyUserGroupId: tenant, entryKey: key, title: title,
                body: "Synthetic body.", sourceText: "synthetic", ownerName: "Aditi Patel", reviewByDate: Date.valueOf("2099-01-01"),
                statusId: "ACTIVE", createdDate: new Timestamp(System.currentTimeMillis())]).create()
    }

    /** One service call on a fresh thread (authz ON, empty artifact stack) as the named user; bypassFence skips the fence only. */
    private Map callAs(String username, String serviceName, Map params, boolean bypassFence = false) {
        Map holder = [:]
        Thread worker = new Thread({
            ExecutionContext tec = Moqui.getExecutionContextFactory().getExecutionContext()
            try {
                if (!tec.user.internalLoginUser(username)) throw new IllegalStateException("could not log in ${username}")
                def call = tec.service.sync().name(serviceName).parameters(new LinkedHashMap(params))
                if (bypassFence) call.disableAuthz()
                try {
                    holder.result = call.call()
                } catch (ArtifactAuthorizationException e) {
                    holder.authzDenied = e
                }
                holder.errors = new ArrayList<String>(tec.message.errors)
                holder.validationErrors = tec.message.validationErrors*.message
                holder.hasError = tec.message.hasError()
            } catch (Throwable t) {
                holder.failure = t
            } finally {
                tec.destroy()
            }
        } as Runnable, "knowledge-admin-${username}")
        worker.start()
        worker.join()
        if (holder.failure) throw (Throwable) holder.failure
        return holder
    }

    private static void assertNoErrors(Map out) {
        assertNull(out.authzDenied, "unexpected authz denial: ${out.authzDenied}")
        assertFalse(out.hasError as boolean, "unexpected errors: ${out.errors} ${out.validationErrors}")
    }
}
