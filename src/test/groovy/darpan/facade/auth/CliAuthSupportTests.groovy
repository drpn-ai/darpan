package darpan.facade.auth

import darpan.reconciliation.support.FakeEntityFacade
import darpan.reconciliation.support.FakeEntityFind
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.moqui.util.ContextStack

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-CLI-003 Task 2 — CliAuthSupport.isCliSession on a web request, with stubs (no Moqui boot).
 * The booted smoke class has no web request, so the header, cookie and memo paths are proved here.
 */
class CliAuthSupportTests {

    private static final String CLI_KEY = "cli-raw-key"
    private static final String APP_KEY = "app-raw-key"

    @Test
    @DisplayName("final review R26: the host label loses bidi and other format characters, not only control characters")
    void hostLabelStripsFormatCharacters() {
        // U+202E right-to-left override, U+200B zero-width space, U+2066 left-to-right isolate, U+FEFF BOM.
        String label = CliAuthSupport.normalizeHostLabel("laptop\u202Ecod.exe\u200B\u2066x\uFEFF\u0007y")
        assertEquals("laptop cod.exe x y", label)
        assertFalse(label.codePoints().anyMatch { int cp -> Character.getType(cp) == Character.FORMAT })
        assertNull(CliAuthSupport.normalizeHostLabel("\u202E\u200B"))
    }

    @Test
    @DisplayName("a login_key header that is a CLI key is a CLI session")
    void loginKeyHeaderIsACliSession() {
        assertTrue(CliAuthSupport.isCliSession(ec(new RequestStub(headers: [login_key: " ${CLI_KEY} ".toString()]))))
        assertTrue(CliAuthSupport.isCliSession(ec(new RequestStub(headers: [api_key: CLI_KEY]))))
    }

    @Test
    @DisplayName("an ordinary app key is not a CLI session")
    void anOrdinaryKeyIsNotACliSession() {
        assertFalse(CliAuthSupport.isCliSession(ec(new RequestStub(headers: [login_key: APP_KEY]))))
        assertFalse(CliAuthSupport.isCliSession(ec(new RequestStub())))
    }

    @Test
    @DisplayName("a CLI key sent as a parameter or the persistent-login cookie is still a CLI session")
    void parameterOrCookieKeyIsACliSession() {
        assertTrue(CliAuthSupport.isCliSession(ec(new RequestStub(), [login_key: CLI_KEY])))
        assertTrue(CliAuthSupport.isCliSession(ec(new RequestStub(cookies: [new CookieStub(name: "darpan_login_key", value: CLI_KEY)]))))
    }

    @Test
    @DisplayName("a false placed in the context by a request cannot hide a CLI key")
    void aContextFalseCannotHideACliKey() {
        def stubEc = ec(new RequestStub(headers: [login_key: CLI_KEY]))
        stubEc.context.darpanCliSession = false
        assertTrue(CliAuthSupport.isCliSession(stubEc))
    }

    @Test
    @DisplayName("a true memo is honoured without a lookup")
    void aTrueMemoIsHonoured() {
        def stubEc = ec(new RequestStub())
        stubEc.context.darpanCliSession = true
        assertTrue(CliAuthSupport.isCliSession(stubEc))
        assertEquals(0, stubEc.entity.lookups)
    }

    @Test
    @DisplayName("a true memo on the shared map survives the isolated context a service call pushes")
    void aSharedMapMemoSurvivesPushContext() {
        ContextStack context = new ContextStack()
        context.getSharedMap().put(CliAuthSupport.CLI_SESSION_CONTEXT_KEY, true)
        context.pushContext()
        def stubEc = new Expando(context: context, web: null, factory: new FactoryStub(), entity: new EntityStub())
        assertTrue(CliAuthSupport.isCliSession(stubEc))
    }

    @Test
    @DisplayName("a false on the shared map cannot hide a CLI key on a web request")
    void aSharedMapFalseCannotHideACliKey() {
        ContextStack context = new ContextStack()
        context.getSharedMap().put(CliAuthSupport.CLI_SESSION_CONTEXT_KEY, false)
        def stubEc = ec(new RequestStub(headers: [login_key: CLI_KEY]))
        stubEc.context = context
        assertTrue(CliAuthSupport.isCliSession(stubEc))
        assertEquals(Boolean.TRUE, context.getSharedMap().get(CliAuthSupport.CLI_SESSION_CONTEXT_KEY))
    }

    @Test
    @DisplayName("the answer is memoised on the request")
    void theAnswerIsMemoisedOnTheRequest() {
        def request = new RequestStub(headers: [login_key: CLI_KEY])
        def stubEc = ec(request)
        assertTrue(CliAuthSupport.isCliSession(stubEc))
        assertTrue(CliAuthSupport.isCliSession(stubEc))
        assertEquals(1, stubEc.entity.lookups)
        assertEquals(Boolean.TRUE, request.attributes[CliAuthSupport.CLI_SESSION_ATTRIBUTE])
    }

    @Test
    @DisplayName("a web session a CLI key signed in stays a CLI session without the header")
    void aWebSessionACliKeySignedInStaysACliSession() {
        def session = new SessionStub()
        assertTrue(CliAuthSupport.isCliSession(ec(new RequestStub(headers: [login_key: CLI_KEY], session: session))))
        assertTrue(CliAuthSupport.isCliSession(ec(new RequestStub(session: session))))
    }

    @Test
    @DisplayName("no web request and no memo is not a CLI session")
    void noWebRequestIsNotACliSession() {
        def stubEc = new Expando(context: [:], web: null, factory: new FactoryStub(), entity: new EntityStub())
        assertFalse(CliAuthSupport.isCliSession(stubEc))
        stubEc.context.darpanCliSession = false
        assertFalse(CliAuthSupport.isCliSession(stubEc))
    }

    // ---- revalidateCliWebSession (R9: revoke and disable end a CLI key's web session at once) ----

    @Test
    @DisplayName("revalidate: a live CLI key's session passes")
    void revalidateLiveSessionPasses() {
        def session = new SessionStub()
        def first = ec(new RequestStub(headers: [login_key: CLI_KEY], session: session))
        assertNull(CliAuthSupport.revalidateCliWebSession(first))
        assertEquals("hash:${CLI_KEY}".toString(), session.attributes[CliAuthSupport.CLI_SESSION_MARK_ATTRIBUTE],
                "the mark carries the key's hash, not a bare TRUE")
        def later = ec(new RequestStub(session: session), [:], first.entity)
        assertNull(CliAuthSupport.revalidateCliWebSession(later))
        assertFalse(session.invalidated)
        assertFalse(later.user.loggedOutLocal)
    }

    @Test
    @DisplayName("revalidate: a revoked key's marked session is refused and ended")
    void revalidateRevokedKeysSessionIsRefused() {
        def session = new SessionStub()
        def first = ec(new RequestStub(headers: [login_key: CLI_KEY], session: session))
        assertNull(CliAuthSupport.revalidateCliWebSession(first))

        first.entity.rows("darpan.auth.CliSession")[0].revokedDate = new Timestamp(System.currentTimeMillis() - 1000L)
        def later = ec(new RequestStub(session: session), [:], first.entity)   // JSESSIONID only, no key
        assertNotNull(CliAuthSupport.revalidateCliWebSession(later))
        assertTrue(session.invalidated, "the web session must be invalidated")
        assertTrue(later.user.loggedOutLocal, "the user must be logged out of this request")
    }

    @Test
    @DisplayName("revalidate: an expired key's marked session is refused")
    void revalidateExpiredKeyIsRefused() {
        def entity = new EntityStub()
        entity.rows("moqui.security.UserLoginKey")[0].thruDate = new Timestamp(System.currentTimeMillis() - 1000L)
        def session = new SessionStub(attributes: [(CliAuthSupport.CLI_SESSION_MARK_ATTRIBUTE): "hash:${CLI_KEY}".toString()])
        def stubEc = ec(new RequestStub(session: session), [:], entity)
        assertNotNull(CliAuthSupport.revalidateCliWebSession(stubEc))
        assertTrue(session.invalidated)
    }

    @Test
    @DisplayName("revalidate: a disabled user's marked session is refused")
    void revalidateDisabledUserIsRefused() {
        def entity = new EntityStub()
        entity.rows("moqui.security.UserAccount")[0].disabled = "Y"
        def session = new SessionStub(attributes: [(CliAuthSupport.CLI_SESSION_MARK_ATTRIBUTE): "hash:${CLI_KEY}".toString()])
        def stubEc = ec(new RequestStub(session: session), [:], entity)
        assertNotNull(CliAuthSupport.revalidateCliWebSession(stubEc))
        assertTrue(session.invalidated)
    }

    @Test
    @DisplayName("DAR-BE-195: revalidate refuses a CLI session whose user is not a Darpan admin")
    void revalidateNonAdminIsRefused() {
        def entity = new EntityStub()
        entity.rows("moqui.security.UserGroupMember")[0].userGroupId = "DARPAN_USER"
        def session = new SessionStub(attributes: [(CliAuthSupport.CLI_SESSION_MARK_ATTRIBUTE): "hash:${CLI_KEY}".toString()])
        def stubEc = ec(new RequestStub(session: session), [:], entity)
        assertEquals(CliAuthSupport.CLI_ACCESS_REFUSED, CliAuthSupport.revalidateCliWebSession(stubEc))
        assertTrue(session.invalidated)
    }

    @Test
    @DisplayName("DAR-BE-195: an ended or not-yet-started admin membership does not open the CLI; ADMIN does")
    void cliAccessFollowsTheMembershipDates() {
        long now = System.currentTimeMillis()
        def entity = new EntityStub()
        def stubEc = ec(new RequestStub(), [:], entity)
        Map member = entity.rows("moqui.security.UserGroupMember")[0]
        assertTrue(CliAuthSupport.cliAccessAllowed(stubEc, "CLI_USER"))
        member.thruDate = new Timestamp(now - 1000L)
        assertFalse(CliAuthSupport.cliAccessAllowed(stubEc, "CLI_USER"), "an ended membership")
        member.thruDate = null
        member.fromDate = new Timestamp(now + 86_400_000L)
        assertFalse(CliAuthSupport.cliAccessAllowed(stubEc, "CLI_USER"), "a membership that starts tomorrow")
        member.fromDate = null
        member.userGroupId = "ADMIN"
        assertTrue(CliAuthSupport.cliAccessAllowed(stubEc, "CLI_USER"), "the ADMIN group counts as a Darpan admin")
        assertFalse(CliAuthSupport.cliAccessAllowed(stubEc, "SOMEONE_ELSE"))
        assertFalse(CliAuthSupport.cliAccessAllowed(stubEc, null))
    }

    @Test
    @DisplayName("DAR-BE-417: revalidate dates the admin membership at ec.user.nowTimestamp, not the wall clock")
    void revalidateDatesTheMembershipAtNowTimestamp() {
        long wall = System.currentTimeMillis()
        String mark = "hash:${CLI_KEY}".toString()

        // In force by the wall clock for another hour, but ended at ec.user.nowTimestamp: refused.
        def ended = new EntityStub()
        ended.rows("moqui.security.UserGroupMember")[0].thruDate = new Timestamp(wall + 3_600_000L)
        def endedSession = new SessionStub(attributes: [(CliAuthSupport.CLI_SESSION_MARK_ATTRIBUTE): mark])
        def endedEc = ec(new RequestStub(session: endedSession), [:], ended)
        endedEc.user.nowTimestamp = new Timestamp(wall + 7_200_000L)
        assertEquals(CliAuthSupport.CLI_ACCESS_REFUSED, CliAuthSupport.revalidateCliWebSession(endedEc),
                "a membership that ends before ec.user.nowTimestamp no longer opens the CLI")
        assertTrue(endedSession.invalidated)

        // Ended by the wall clock, but still in force at ec.user.nowTimestamp: passes.
        def live = new EntityStub()
        live.rows("moqui.security.UserGroupMember")[0].thruDate = new Timestamp(wall - 1000L)
        def liveSession = new SessionStub(attributes: [(CliAuthSupport.CLI_SESSION_MARK_ATTRIBUTE): mark])
        def liveEc = ec(new RequestStub(session: liveSession), [:], live)
        liveEc.user.nowTimestamp = new Timestamp(wall - 3_600_000L)
        assertNull(CliAuthSupport.revalidateCliWebSession(liveEc), "the decision follows ec.user.nowTimestamp, not the wall clock")
        assertFalse(liveSession.invalidated)
    }

    @Test
    @DisplayName("DAR-BE-195 review C1/M1: only a JSON-RPC call to logout#CliSession alone skips the tenant check")
    void onlyAJsonRpcLogoutSkipsTheTenantCheck() {
        String logout = "facade.CliAuthFacadeServices.logout#CliSession"
        assertTrue(CliAuthSupport.ownSignOutCall(["rpc", "json"], [method: logout]))
        assertFalse(CliAuthSupport.ownSignOutCall(["rest", "s1", "graphql"], [method: logout]), "a method parameter on the GraphQL path")
        assertFalse(CliAuthSupport.ownSignOutCall(["rpc", "json"], [method: "facade.AuthFacadeServices.get#SessionInfo"]), "session info names a tenant")
        assertFalse(CliAuthSupport.ownSignOutCall(["rpc", "json"], [_requestBodyJsonList: [[method: logout], [method: "facade.X.list#Y"]]]), "a batch")
        assertFalse(CliAuthSupport.ownSignOutCall(["rpc", "json"], [:]))
    }

    @Test
    @DisplayName("revalidate: a session with no mark is left alone")
    void revalidateUnmarkedSessionPasses() {
        def session = new SessionStub()
        def stubEc = ec(new RequestStub(headers: [login_key: APP_KEY], session: session))
        assertNull(CliAuthSupport.revalidateCliWebSession(stubEc))
        assertNull(session.attributes[CliAuthSupport.CLI_SESSION_MARK_ATTRIBUTE])
        assertFalse(session.invalidated)
        assertNull(CliAuthSupport.revalidateCliWebSession(new Expando(context: [:], web: null, entity: new EntityStub())))
    }

    // ---- stubs ----

    private static def ec(RequestStub request, Map secureParameters = [:], EntityStub entity = new EntityStub()) {
        def web = new Expando(request: request, secureRequestParameters: secureParameters)
        return new Expando(context: [:], web: web, factory: new FactoryStub(), entity: entity, user: new UserStub())
    }

    static class FactoryStub {
        String getLoginKeyHashType() { "SHA-256" }
        String getSimpleHash(String input, String salt, Object hashType, boolean base64) { "hash:${input}" }
    }

    static class UserStub {
        String userId = "CLI_USER"
        /** ec.user.nowTimestamp: the moment memberships are dated at (DAR-BE-417); a test moves it off the wall clock. */
        Timestamp nowTimestamp = new Timestamp(System.currentTimeMillis())
        boolean loggedOutLocal = false
        void logoutLocal() { loggedOutLocal = true; userId = null }
    }

    /** One live CLI session for CLI_KEY: unrevoked, key valid for a day, account enabled. Counts every find(). */
    static class EntityStub extends FakeEntityFacade {
        int lookups = 0

        EntityStub() {
            setTables([
                    "darpan.auth.CliSession"     : [[loginKeyHash: "hash:${CLI_KEY}".toString(), userId: "CLI_USER", revokedDate: null] as Map],
                    "moqui.security.UserLoginKey": [[loginKey: "hash:${CLI_KEY}".toString(), userId: "CLI_USER",
                                                     thruDate: new Timestamp(System.currentTimeMillis() + 86_400_000L)] as Map],
                    "moqui.security.UserAccount" : [[userId: "CLI_USER", username: "cli.user", disabled: "N"] as Map],
                    "moqui.security.UserGroupMember": [[userId: "CLI_USER", userGroupId: "DARPAN_ADMIN",
                                                        fromDate: new Timestamp(System.currentTimeMillis() - 86_400_000L), thruDate: null] as Map],
            ])
        }

        @Override
        FakeEntityFind find(String entityName) {
            lookups++
            return super.find(entityName)
        }
    }

    static class RequestStub {
        Map<String, String> headers = [:]
        List<CookieStub> cookies = []
        Map<String, Object> attributes = [:]
        SessionStub session
        String getHeader(String name) { headers[name] }
        CookieStub[] getCookies() { cookies ? cookies.toArray(new CookieStub[0]) : null }
        Object getAttribute(String name) { attributes[name] }
        void setAttribute(String name, Object value) { attributes[name] = value }
        SessionStub getSession(boolean create) { session?.invalidated ? null : session }
    }

    static class SessionStub {
        Map<String, Object> attributes = [:]
        boolean invalidated = false
        Object getAttribute(String name) { attributes[name] }
        void setAttribute(String name, Object value) { attributes[name] = value }
        void invalidate() { invalidated = true; attributes.clear() }
    }

    static class CookieStub {
        String name
        String value
    }
}
