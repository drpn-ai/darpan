package darpan.facade

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.Moqui
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-UI-182: the signed-in user's own "seen" flags (the New Year welcome is shown once per person). Each user reads and
 * writes only their own darpan.seen.* keys; any other preference, the active tenant's included, is out of reach.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserPreferenceFacadeServicesTests {
    private ExecutionContext ec
    private static final String S = "facade.UserPreferenceFacadeServices."
    private static final String KEY = "darpan.seen.newYear2027"
    private static final List<List<String>> USERS = [["UPREF_A", "upref.a"], ["UPREF_B", "upref.b"]]

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "user-preference-smoke")
        ec.entity.makeDataLoader().location("component://darpan/data/SecuritySeedData.xml").dummyFks(true).load()
    }

    @AfterAll
    void cleanup() { ReconciliationSmokeTestSupport.cleanupMoqui(ec) }

    @BeforeEach
    void reset() {
        ["moqui.security.UserPreference"].each { ec.entity.find(it).disableAuthz().deleteAll() }
        USERS.each { id, name ->
            ec.entity.makeValue("moqui.security.UserAccount").setAll([userId: id, username: name, userFullName: name,
                    emailAddress: "${name}@example.com", disabled: "N", requirePasswordChange: "N"]).createOrUpdate()
            if (ec.entity.find("moqui.security.UserGroupMember").condition("userId", id).disableAuthz().count() == 0) {
                ec.entity.makeValue("moqui.security.UserGroupMember").setAll([userGroupId: "DARPAN_USER", userId: id,
                        fromDate: Timestamp.valueOf("2026-01-01 00:00:00")]).create()
            }
        }
        ec.message.clearErrors()
    }

    private Map callAs(String username, String method, Map params) {
        Map holder = [:]
        Thread worker = new Thread({
            ExecutionContext tec = Moqui.getExecutionContextFactory().getExecutionContext()
            try {
                if (username != null && !tec.user.internalLoginUser(username)) throw new IllegalStateException("could not log in ${username}")
                try {
                    holder.result = tec.service.sync().name(S + method).parameters(new LinkedHashMap(params)).call()
                } catch (Throwable e) {
                    holder.denied = e
                }
                holder.errors = new ArrayList<String>(tec.message.errors) + (tec.message.validationErrors*.message ?: [])
                holder.hasError = tec.message.hasError()
            } catch (Throwable t) {
                holder.failure = t
            } finally {
                tec.destroy()
            }
        } as Runnable, "user-preference-smoke")
        worker.start(); worker.join()
        if (holder.failure) throw (Throwable) holder.failure
        return holder
    }

    private String get(String username, String key) {
        Map out = callAs(username, "get#MyPreference", [preferenceKey: key])
        assertNull(out.denied, "denied: ${out.denied}")
        assertFalse(out.hasError as boolean, "errors: ${out.errors}")
        return (out.result as Map)?.preferenceValue as String
    }

    private void store(String username, String key, String value) {
        Map out = callAs(username, "store#MyPreference", [preferenceKey: key, preferenceValue: value])
        assertNull(out.denied, "denied: ${out.denied}")
        assertFalse(out.hasError as boolean, "errors: ${out.errors}")
    }

    private long rows() { return ec.entity.find("moqui.security.UserPreference").disableAuthz().count() }

    @Test
    void storeThenGetReturnsTheValueForTheSignedInUser() {
        store("upref.a", KEY, "2027-01-01T09:00:00Z")
        assertEquals("2027-01-01T09:00:00Z", get("upref.a", KEY))
        def row = ec.entity.find("moqui.security.UserPreference").condition("userId", "UPREF_A").condition("preferenceKey", KEY).disableAuthz().one()
        assertNotNull(row, "stored against the caller's own userId")
    }

    @Test
    void anotherUserDoesNotSeeIt() {
        store("upref.a", KEY, "2027-01-01T09:00:00Z")
        assertNull(get("upref.b", KEY))
    }

    @Test
    void getOfAnUnsetKeyIsNull() {
        assertNull(get("upref.a", KEY))
    }

    @Test
    void aKeyOutsideDarpanSeenIsRefused() {
        ["darpan.activeTenant", "darpan.seen.", "darpan.seen.a.b", "darpan.seen." + "x" * 61, "", "DARPAN.SEEN.x",
          // DAR-UI-182 review: only the keys a moment uses, so a caller cannot mint rows without end
          "darpan.seen.anything", "darpan.seen.newYear27", "darpan.seen.newYear20270", "darpan.seen.newyear2027"].each { String key ->
            Map put = callAs("upref.a", "store#MyPreference", [preferenceKey: key, preferenceValue: "x"])
            assertTrue(put.denied != null || put.hasError as boolean, "store of '${key}' must be refused")
            Map read = callAs("upref.a", "get#MyPreference", [preferenceKey: key])
            assertTrue(read.denied != null || read.hasError as boolean, "get of '${key}' must be refused")
        }
        assertEquals(0L, rows(), "nothing written")
    }

    @Test
    void aValueOver255IsRefused() {
        Map put = callAs("upref.a", "store#MyPreference", [preferenceKey: KEY, preferenceValue: "x" * 256])
        assertTrue(put.denied != null || put.hasError as boolean)
        assertEquals(0L, rows())
    }

    @Test
    void storeTwiceOverwrites() {
        store("upref.a", KEY, "first")
        store("upref.a", KEY, "second")
        assertEquals("second", get("upref.a", KEY))
        assertEquals(1L, rows())
    }

    @Test
    void anonymousCannotReadOrWrite() {
        Map put = callAs(null, "store#MyPreference", [preferenceKey: KEY, preferenceValue: "x"])
        assertTrue(put.denied != null || put.hasError as boolean)
        assertEquals(0L, rows())
    }
}
