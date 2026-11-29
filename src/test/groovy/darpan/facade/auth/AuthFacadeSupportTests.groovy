package darpan.facade.auth

import darpan.facade.common.FacadeSupport
import darpan.facade.common.TenantAccessSupport
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import java.sql.Timestamp
import java.util.Locale

import org.moqui.util.ContextStack

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

class AuthFacadeSupportTests {
    private static final String INCREMENT = "org.moqui.impl.UserServices.increment#UserAccountFailedLogins"
    private static final String ACCOUNT = "moqui.security.UserAccount"

    /** The one-time hash measurement (review L3) has run, as it has in a live JVM after its first sign-in attempt, so
     *  the decoy counts below see only the refusal's own work whatever order the tests run in. */
    @BeforeEach
    void hashCostAlreadyMeasured() {
        AuthFacadeSupport.@passwordHashCostMeasured = true
    }

    @Test
    void loginSessionIssuesLoginKeyTokenAndSessionInfo() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user", loginUserResult: true, loginKey: "issued-token")
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserGroupAndMember": new FinderStub(listResult: [
                        [userGroupId: "KREWE", userId: "EX_USER", description: "Krewe", groupTypeEnumId: "UgtDarpanCompany"],
                ]),
                (TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME): new FinderStub(listResult: [
                        [tenantUserGroupId: "KREWE", userId: "EX_USER", permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID],
                ]),
        ])
        def ec = executionContext(message: message, user: user, entity: entity, factory: new FactoryStub(expireHours: 2.0f))

        Map<String, Object> result = AuthFacadeSupport.loginSession(ec, "test.user", "secret")

        assertTrue(result.authenticated as boolean)
        assertEquals("issued-token", result.authToken)
        assertEquals("LOGIN_KEY", result.authTokenType)
        assertEquals("login_key", result.authTokenHeaderName)
        assertEquals(7200, result.authTokenExpiresInSeconds, "DAR-BE-261: the absolute lifetime, when darpan-ui drops the token")
        assertEquals(1.0f, user.loginKeyHours, "DAR-BE-261: the key itself starts with one 60-minute idle window")

        Map<String, Object> sessionInfo = result.sessionInfo as Map<String, Object>
        assertEquals("EX_USER", sessionInfo.userId)
        assertEquals("test.user", sessionInfo.username)
        assertEquals("test.user", sessionInfo.displayName)
        assertEquals("TENANT", sessionInfo.scopeType)
        assertEquals("KREWE", sessionInfo.customerScopeId)
        assertEquals("KREWE", sessionInfo.activeTenantUserGroupId)
        assertEquals("Krewe", sessionInfo.activeTenantLabel)
        assertEquals([[userGroupId: "KREWE", label: "Krewe"]], sessionInfo.availableTenants)
        assertEquals([TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID], sessionInfo.activeTenantPermissionGroupIds)
        assertTrue(sessionInfo.canViewActiveTenantData as boolean)
        assertTrue(sessionInfo.canRunActiveTenantReconciliation as boolean)
        assertTrue(sessionInfo.canEditActiveTenantData as boolean)
        assertFalse(sessionInfo.canManageDarpanCore as boolean)
        assertFalse(sessionInfo.isSuperAdmin as boolean)
        assertEquals("KREWE", user.context.activeTenantUserGroupId)
        assertTrue(result.ok as boolean)
        assertTrue((result.errors as List<String>).isEmpty())
    }

    @Test
    void getSessionInfoUsesCurrentMoquiUserState() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user", preferences: [
                (TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY): "KREWE",
                (TenantAccessSupport.DISPLAY_NAME_PREFERENCE_KEY): "Aditi",
        ])
        Timestamp lastLoginDate = Timestamp.valueOf("2026-04-30 14:14:00")
        user.userAccount = new Expando(timeZone: "Asia/Kolkata", userFullName: "Fallback User", lastLoginDate: lastLoginDate)
        Timestamp lastRunDate = Timestamp.valueOf("2026-04-30 14:44:00")
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserGroupAndMember": new FinderStub(listResult: [
                        [userGroupId: "GORJANA", userId: "EX_USER", description: "Gorjana", groupTypeEnumId: "UgtDarpanCompany"],
                        [userGroupId: "KREWE", userId: "EX_USER", description: "Krewe", groupTypeEnumId: "UgtDarpanCompany"],
                ]),
                (TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME): new FinderStub(listResult: [
                        [tenantUserGroupId: "GORJANA", userId: "EX_USER", permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID],
                        [tenantUserGroupId: "KREWE", userId: "EX_USER", permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID],
                ]),
                "moqui.security.UserLoginHistory": new FinderStub(oneResult: [
                        userId         : "EX_USER",
                        successfulLogin: "Y",
                        fromDate       : lastLoginDate,
                ]),
                "darpan.reconciliation.ReconciliationRunResult": new FinderStub(oneResult: [
                        reconciliationRunResultId: "RUN_RESULT_1",
                        savedRunId              : "ORDER_SYNC",
                        savedRunType            : "ruleset",
                        reconciliationRunId     : "RUN_1",
                        createdByUserId         : "EX_USER",
                        companyUserGroupId      : "KREWE",
                        createdDate             : lastRunDate,
                ]),
        ])
        def ec = executionContext(message: message, user: user, entity: entity)

        boolean authenticated = ((ec?.user?.userId)?.toString()?.trim()) != null
        Map<String, Object> sessionInfo = authenticated ? (TenantAccessSupport.buildSessionInfo(ec) as Map<String, Object>) : null
        Map<String, Object> envelope = FacadeSupport.envelope(ec)

        assertTrue(authenticated)
        assertEquals("EX_USER", sessionInfo.userId)
        assertEquals("test.user", sessionInfo.username)
        assertEquals("Aditi", sessionInfo.displayName)
        assertEquals(lastLoginDate, sessionInfo.lastLoginDate)
        assertEquals("TENANT", sessionInfo.scopeType)
        assertEquals("KREWE", sessionInfo.activeTenantUserGroupId)
        assertEquals("Krewe", sessionInfo.activeTenantLabel)
        assertEquals("ORDER_SYNC", ((Map) sessionInfo.lastRun).savedRunId)
        assertEquals(lastRunDate, ((Map) sessionInfo.lastRun).createdDate)
        assertEquals([TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID], sessionInfo.activeTenantPermissionGroupIds)
        assertTrue(sessionInfo.canViewActiveTenantData as boolean)
        assertFalse(sessionInfo.canRunActiveTenantReconciliation as boolean)
        assertFalse(sessionInfo.canEditActiveTenantData as boolean)
        assertFalse(sessionInfo.canManageDarpanCore as boolean)
        assertTrue(envelope.ok as boolean)
    }

    @Test
    void saveUserSettingsPersistsDisplayNameWithoutChangingTimezone() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user")
        user.userAccount.timeZone = "Asia/Kolkata"
        def ec = executionContext(message: message, user: user)

        assertTrue(TenantAccessSupport.saveUserSettings(ec, "Aditi"))

        assertEquals("Aditi", user.preferences[TenantAccessSupport.DISPLAY_NAME_PREFERENCE_KEY])
        assertEquals("Asia/Kolkata", user.userAccount.timeZone)
        assertTrue(FacadeSupport.envelope(ec).ok as boolean)
    }

    @Test
    void saveUserSettingsDoesNotRequireUserAccountFieldAccess() {
        MessageFacadeStub message = new MessageFacadeStub()
        EntityValueLikeUserAccountStub userAccount = new EntityValueLikeUserAccountStub(timeZone: "Asia/Kolkata")
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user", userAccount: userAccount)
        def ec = executionContext(message: message, user: user)

        assertTrue(TenantAccessSupport.saveUserSettings(ec, "Aditi"))

        assertEquals("Asia/Kolkata", userAccount.timeZone)
        assertFalse(userAccount.updated)
        assertTrue(message.errors.isEmpty())
    }

    @Test
    void verifyOwnPasswordAcceptsMatchingCurrentPasswordWithoutChangingSession() {
        MessageFacadeStub message = new MessageFacadeStub()
        EcfiStub ecfi = new EcfiStub(credentialsMatch: true)
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user")
        user.userAccount = new Expando(
                username: "test.user",
                currentPassword: "hashed-password",
                passwordSalt: "salt",
                passwordHashType: "SHA-256",
                passwordBase64: "N",
                timeZone: "Asia/Kolkata"
        )
        def ec = executionContext(message: message, user: user, ecfi: ecfi, entity: accountRow(user.userAccount))

        Map<String, Object> result = AuthFacadeSupport.verifyOwnPassword(ec, "old-password")

        assertTrue(result.authenticated as boolean)
        assertTrue(result.passwordVerified as boolean)
        assertTrue(result.ok as boolean)
        assertEquals("SHA-256", ecfi.requestedHashType)
        assertFalse(ecfi.requestedBase64)
        assertTrue(message.errors.isEmpty())
    }

    /** DAR-BE-399 (Aditi 2026-11-29, true fail-closed): an attempt is counted before its guess is compared, so a count
     *  that cannot be written refuses it, the right password included, with no compare spent. The failure is logged at
     *  ERROR (Darpan's error email keeps ERROR) and stays out of the caller's reply. */
    @Test
    void anUncountableAttemptIsRefusedTheRightPasswordIncluded() {
        MessageFacadeStub message = new MessageFacadeStub()
        ServiceFacadeStub service = new ServiceFacadeStub(message: message, failuresByName: [
                (INCREMENT): new IllegalStateException("lock wait timeout")])
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user")
        user.userAccount = new Expando(username: "test.user", currentPassword: "hashed-password", passwordSalt: "salt",
                passwordHashType: "SHA-256", passwordBase64: "N", timeZone: "Asia/Kolkata")
        EcfiStub ecfi = new EcfiStub(credentialsMatch: true)
        def ec = executionContext(message: message, user: user, service: service, ecfi: ecfi, entity: accountRow(user.userAccount))

        assertFalse(AuthPrimitives.countAttempt(ec, "EX_USER").counted, "an uncounted attempt must be reported")
        assertFalse(AuthFacadeSupport.verifyOwnPassword(ec, "old-password").passwordVerified as boolean, "the right password, uncounted, is refused")
        assertEquals(null, ecfi.requestedHashType, "and never compared")

        // The usual Moqui failure: no throw, the service's error text in ec.message. It stays out of the caller's reply,
        // and the caller's own error and message come back untouched.
        MessageFacadeStub callerMessage = new MessageFacadeStub()
        callerMessage.addError("the caller's own error")
        callerMessage.addMessage("the caller's own message")
        ServiceFacadeStub erroring = new ServiceFacadeStub(message: callerMessage, errorsByName: [
                (INCREMENT): "Lock wait timeout exceeded on USER_ACCOUNT"])
        assertFalse(AuthPrimitives.countAttempt(executionContext(message: callerMessage, service: erroring,
                entity: accountRow([userId: "EX_USER", disabled: "N"])), "EX_USER").counted)
        assertEquals(["the caller's own error"], callerMessage.errors)
        assertEquals(["the caller's own message"], callerMessage.messages)

        TransactionStub transaction = new TransactionStub()
        AuthPrimitives.Attempt counted = AuthPrimitives.countAttempt(executionContext(service: new ServiceFacadeStub(message: new MessageFacadeStub()),
                transaction: transaction, entity: accountRow([userId: "EX_USER", disabled: "N"])), "EX_USER")
        assertTrue(counted.mayCheck())
        assertEquals(1, transaction.requireNewCalls, "the count stands when the caller's refusal rolls back")
    }

    /** DAR-BE-399: a live session outlives the lockout its wrong guesses cause, so an account whose lockout is in effect
     *  answers no to its own right password, counted (it was an attempt) and never compared. */
    @Test
    void ownPasswordRefusesALockedAccountUncompared() {
        ServiceFacadeStub service = new ServiceFacadeStub(message: new MessageFacadeStub())
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user")
        EcfiStub ecfi = new EcfiStub(credentialsMatch: true)
        EntityFacadeStub entity = accountRow([userId: "EX_USER", username: "test.user", currentPassword: "hashed-password",
                passwordHashType: "SHA-256", passwordBase64: "N", disabled: "Y", disabledDateTime: null])
        def ec = executionContext(user: user, service: service, ecfi: ecfi, entity: entity)

        assertFalse(AuthFacadeSupport.ownPasswordMatches(ec, "old-password"))
        assertNotNull(service.callTo(INCREMENT))
        assertEquals(null, ecfi.requestedHashType)
        assertEquals([], entity.finders[ACCOUNT].updates, "its count is not taken back")
    }

    @Test
    void verifyOwnPasswordReturnsFalseForIncorrectCurrentPasswordWithoutServiceError() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user")
        user.userAccount = new Expando(
                username: "test.user",
                currentPassword: "hashed-password",
                passwordSalt: "salt",
                passwordHashType: "SHA-256",
                passwordBase64: "N",
                timeZone: "Asia/Kolkata"
        )
        def ec = executionContext(message: message, user: user, ecfi: new EcfiStub(credentialsMatch: false), entity: accountRow(user.userAccount))

        Map<String, Object> result = AuthFacadeSupport.verifyOwnPassword(ec, "wrong-password")

        assertTrue(result.authenticated as boolean)
        assertFalse(result.passwordVerified as boolean)
        assertTrue(result.ok as boolean)
        assertEquals([], result.errors)
    }

    @Test
    void getSessionInfoIncludesActiveTenantForAdminMemberships() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(userId: "EX_ADMIN", username: "john.doe", preferences: [
                (TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY): "KREWE",
        ])
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserGroupMember": new FinderStub(oneResult: [userGroupId: "ADMIN", userId: "EX_ADMIN"]),
                "moqui.security.UserGroup"      : new FinderStub(listResult: [
                        [userGroupId: "GORJANA", description: "Gorjana", groupTypeEnumId: "UgtDarpanCompany"],
                        [userGroupId: "KREWE", description: "Krewe", groupTypeEnumId: "UgtDarpanCompany"],
                ]),
        ])
        def ec = executionContext(message: message, user: user, entity: entity)

        boolean authenticated = ((ec?.user?.userId)?.toString()?.trim()) != null
        Map<String, Object> sessionInfo = authenticated ? (TenantAccessSupport.buildSessionInfo(ec) as Map<String, Object>) : null
        Map<String, Object> envelope = FacadeSupport.envelope(ec)

        assertTrue(authenticated)
        assertTrue(sessionInfo.isSuperAdmin as boolean)
        assertEquals("TENANT", sessionInfo.scopeType)
        assertEquals("KREWE", sessionInfo.activeTenantUserGroupId)
        assertEquals("Krewe", sessionInfo.activeTenantLabel)
        assertEquals([
                [userGroupId: "GORJANA", label: "Gorjana"],
                [userGroupId: "KREWE", label: "Krewe"],
        ], sessionInfo.availableTenants)
        assertEquals([
                TenantAccessSupport.DARPAN_SUPER_ADMIN_GROUP_ID,
                TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID,
                TenantAccessSupport.DARPAN_TENANT_USER_GROUP_ID,
        ], sessionInfo.activeTenantPermissionGroupIds)
        assertTrue(sessionInfo.canViewActiveTenantData as boolean)
        assertTrue(sessionInfo.canRunActiveTenantReconciliation as boolean)
        assertTrue(sessionInfo.canEditActiveTenantData as boolean)
        assertTrue(sessionInfo.canManageDarpanCore as boolean)
        assertTrue(envelope.ok as boolean)
    }

    @Test
    void logoutSessionRevokesSuppliedLoginKeyAndLogsOutCurrentUser() {
        MessageFacadeStub message = new MessageFacadeStub()
        FinderStub keyFinder = new FinderStub(deleteAllResult: 1)
        EntityFacadeStub entity = new EntityFacadeStub(finders: ["moqui.security.UserLoginKey": keyFinder])
        RequestStub request = new RequestStub(headers: ["login_key": "header-token"])
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user")
        def ec = executionContext(message: message, user: user, entity: entity, request: request)

        Map<String, Object> result = AuthFacadeSupport.logoutSession(ec)

        assertTrue(result.authTokenRevoked as boolean)
        assertFalse(result.authenticated as boolean)
        assertTrue(user.loggedOutLocally)
        assertEquals("hash:header-token", keyFinder.conditions["loginKey"])
        assertTrue(result.ok as boolean)
    }

    @Test
    void logoutSessionDoesNotBroadcastLogoutToOtherSessionsOnSharedAccount() {
        MessageFacadeStub message = new MessageFacadeStub()
        EntityFacadeStub entity = new EntityFacadeStub(finders: ["moqui.security.UserLoginKey": new FinderStub(deleteAllResult: 1)])
        RequestStub request = new RequestStub(headers: ["login_key": "header-token"])
        UserStub user = new UserStub(userId: "EX_USER", username: "hotwax.user")
        def ec = executionContext(message: message, user: user, entity: entity, request: request)

        Map<String, Object> result = AuthFacadeSupport.logoutSession(ec)

        // Framework logoutUser() writes hasLoggedOut=Y on the shared UserAccount row, which
        // force-logs-out every other session on the same account — logout#Session must not use it.
        assertFalse(user.loggedOut)
        assertTrue(user.loggedOutLocally)
        assertTrue(request.session.invalidated)
        assertFalse(result.authenticated as boolean)
        assertTrue(result.ok as boolean)
    }

    @Test
    void loginSessionTokenIssuanceFailureEndsOnlyCallersSession() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(userId: "EX_USER", username: "hotwax.user", loginUserResult: true, loginKey: null)
        def ec = executionContext(message: message, user: user)

        Map<String, Object> result = AuthFacadeSupport.loginSession(ec, "hotwax.user", "secret")

        assertFalse(result.authenticated as boolean)
        assertTrue((result.errors as List<String>).contains("Unable to issue auth token"))
        assertFalse(user.loggedOut)
        assertTrue(user.loggedOutLocally)
    }

    // ----- Audit W5 #39 — AuthSessionSupport cookie writer + SameSite escalation -----

    @Test
    void loginSessionEmitsPersistentCookieWithLaxSameOriginDefault() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user", loginUserResult: true, loginKey: "issued-token")
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserGroupAndMember": new FinderStub(listResult: [
                        [userGroupId: "KREWE", userId: "EX_USER", description: "Krewe", groupTypeEnumId: "UgtDarpanCompany"],
                ]),
                (TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME): new FinderStub(listResult: [
                        [tenantUserGroupId: "KREWE", userId: "EX_USER", permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID],
                ]),
        ])
        // Same-origin request (no Origin header) → expect SameSite=Lax, no Secure (request not TLS).
        RequestStub request = new RequestStub(headers: [Host: "darpan.example.com"])
        ResponseStub response = new ResponseStub()
        def ec = executionContext(message: message, user: user, entity: entity, request: request, response: response, factory: new FactoryStub(expireHours: 2.0f))

        AuthFacadeSupport.loginSession(ec, "test.user", "secret")

        List<String> setCookies = response.setCookieHeaders()
        assertEquals(1, setCookies.size())
        String header = setCookies[0]
        assertTrue(header.startsWith("darpan_login_key=issued-token;"))
        assertTrue(header.contains("Max-Age=7200"))
        assertTrue(header.contains("Path=/"))
        assertTrue(header.contains("HttpOnly"))
        assertTrue(header.contains("SameSite=Lax"))
        assertFalse(header.contains("Secure"))
    }

    @Test
    void loginSessionEmitsCookieWithSameSiteNoneAndSecureOnCrossOriginTls() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user", loginUserResult: true, loginKey: "issued-token")
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserGroupAndMember": new FinderStub(listResult: [
                        [userGroupId: "KREWE", userId: "EX_USER", description: "Krewe", groupTypeEnumId: "UgtDarpanCompany"],
                ]),
                (TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME): new FinderStub(listResult: [
                        [tenantUserGroupId: "KREWE", userId: "EX_USER", permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID],
                ]),
        ])
        // SPA at darpan.hotwax.io → api.darpan.hotwax.io, TLS-terminated upstream (X-Forwarded-Proto).
        RequestStub request = new RequestStub(headers: [
                Host                 : "api.darpan.hotwax.io",
                Origin               : "https://darpan.hotwax.io",
                "X-Forwarded-Proto"  : "https",
        ])
        ResponseStub response = new ResponseStub()
        def ec = executionContext(message: message, user: user, entity: entity, request: request, response: response)

        AuthFacadeSupport.loginSession(ec, "test.user", "secret")

        String header = response.setCookieHeaders()[0]
        assertTrue(header.contains("SameSite=None"))
        assertTrue(header.contains("Secure"))
    }

    @Test
    void logoutSessionEmitsExpiredCookieEvenWhenRequestHadNoCookieToRevoke() {
        MessageFacadeStub message = new MessageFacadeStub()
        EntityFacadeStub entity = new EntityFacadeStub(finders: ["moqui.security.UserLoginKey": new FinderStub(deleteAllResult: 0)])
        RequestStub request = new RequestStub(headers: ["login_key": "header-token"])
        ResponseStub response = new ResponseStub()
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user")
        def ec = executionContext(message: message, user: user, entity: entity, request: request, response: response)

        AuthFacadeSupport.logoutSession(ec)

        // Logout must clear the browser-side cookie even when nothing was deleted server-side.
        String header = response.setCookieHeaders()[0]
        assertTrue(header.startsWith("darpan_login_key=;"))
        assertTrue(header.contains("Max-Age=0"))
        assertTrue(header.contains("Expires=Thu, 01 Jan 1970 00:00:00 GMT"))
    }

    @Test
    void logoutSessionAlsoRevokesCookieSidedLoginKeyRowWhenPresent() {
        MessageFacadeStub message = new MessageFacadeStub()
        FinderStub keyFinder = new FinderStub(deleteAllResult: 1)
        EntityFacadeStub entity = new EntityFacadeStub(finders: ["moqui.security.UserLoginKey": keyFinder])
        // No request header, only a persistent-login cookie. Cookie path must still revoke + clear.
        RequestStub request = new RequestStub(cookies: [new CookieStub(name: "darpan_login_key", value: "cookie-token")])
        ResponseStub response = new ResponseStub()
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user")
        def ec = executionContext(message: message, user: user, entity: entity, request: request, response: response)

        Map<String, Object> result = AuthFacadeSupport.logoutSession(ec)

        assertTrue(result.authTokenRevoked as boolean)
        assertEquals("hash:cookie-token", keyFinder.conditions["loginKey"])
        assertTrue(response.setCookieHeaders()[0].contains("Max-Age=0"))
    }

    // ─── Forced / expired password change ────────────────────────────────────────────────────────────
    //
    // Framework text, reproduced verbatim from MoquiShiroRealm.loginPostPassword. These strings are the
    // contract: loginUser() returns a bare false for every rejection alike, so the bracketed marker in the
    // message is the only thing that distinguishes "wrong password" from "correct password, must change it".
    private static final String FRAMEWORK_PWDCHG_ERROR =
            "Authenticate failed for user [avnindra.sharma] because account requires password change [PWDCHG]."
    private static final String FRAMEWORK_PWDTIM_ERROR =
            "Authenticate failed for user avnindra.sharma because password was changed 15 weeks ago and must be changed every 12 weeks [PWDTIM]."

    @Test
    void loginSessionReportsPasswordChangeRequiredInsteadOfGenericFailure() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(loginUserResult: false, loginFailureError: FRAMEWORK_PWDCHG_ERROR)
        def ec = executionContext(message: message, user: user)

        Map<String, Object> result = AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "temp-pass")

        assertFalse(result.authenticated as boolean)
        assertTrue(result.passwordChangeRequired as boolean)
        assertEquals(AuthFacadeSupport.PASSWORD_CHANGE_REQUIRED_REASON, result.passwordChangeReason)
        // Reported as a completed call, not a failure: both the JSON-RPC dispatcher and darpan-ui's client
        // discard the payload of anything shaped like a failure, and the reason code has to survive.
        assertTrue(result.ok as boolean)
        assertEquals([], result.errors)
    }

    @Test
    void loginSessionRecognisesExpiredPasswordAsRecoverable() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(loginUserResult: false, loginFailureError: FRAMEWORK_PWDTIM_ERROR)
        def ec = executionContext(message: message, user: user)

        Map<String, Object> result = AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "stale-pass")

        assertTrue(result.passwordChangeRequired as boolean)
        assertEquals(AuthFacadeSupport.PASSWORD_EXPIRED_REASON, result.passwordChangeReason)
    }

    /** The framework message names the account and quotes the internal code, and this response goes to a
     *  caller with no session. Nothing of it may reach darpan-ui — including via the messages list, which is
     *  where clearErrors() would have deposited it. */
    @Test
    void loginSessionStripsFrameworkTextFromPasswordChangeResponse() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(loginUserResult: false, loginFailureError: FRAMEWORK_PWDCHG_ERROR)
        def ec = executionContext(message: message, user: user)

        Map<String, Object> result = AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "temp-pass")

        String rendered = "${result.errors}${result.messages}"
        assertFalse(rendered.contains("avnindra.sharma"), "leaked the account name: ${rendered}")
        assertFalse(rendered.contains("PWDCHG"), "leaked the internal code: ${rendered}")
        assertEquals(["Your password must be changed before you can sign in."], result.messages)
        assertEquals([], result.errors)
    }

    /** Leaving errors on the MessageFacade turns the reply into a JSON-RPC error object with no result
     *  payload (ServiceJsonRpcDispatcher), which would strand the reason code the UI needs to offer the
     *  change form. Proven the hard way: the first cut of this returned ok:false with the text in `errors`,
     *  and darpan-ui's client threw on the envelope before the store could read the reason. */
    @Test
    void loginSessionLeavesNoFacadeErrorSoTheReasonCodeSurvivesTheResponse() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(loginUserResult: false, loginFailureError: FRAMEWORK_PWDCHG_ERROR)
        def ec = executionContext(message: message, user: user)

        AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "temp-pass")

        assertFalse(message.hasError())
    }

    @Test
    void loginSessionStillReportsAnOrdinaryBadPasswordGenerically() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(loginUserResult: false)
        def ec = executionContext(message: message, user: user)

        Map<String, Object> result = AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "wrong")

        assertFalse(result.passwordChangeRequired as boolean)
        assertEquals(null, result.passwordChangeReason)
        assertEquals(["Invalid username or password"], result.errors)
    }

    // Every refusal MoquiShiroRealm can raise before the password is checked. Each one names the account, so
    // each one answers "does this username exist?" for a caller holding no password at all.
    private static final Map<String, String> ACCOUNT_REVEALING_REFUSALS = [
            unknownAccount   : "No account found for username avnindra.sharma",
            wrongPassword    : "Password incorrect for username avnindra.sharma",
            lockedOut        : "Authenticate failed for user avnindra.sharma because account is disabled and will not be re-enabled until 2026-08-08 12:05:00.0 [DISTMP].",
            disabled         : "Authenticate failed for user avnindra.sharma because account is disabled and is not schedule to be automatically re-enabled [DISPRM].",
            terminated       : "User account avnindra.sharma was terminated at 2026-01-31 00:00:00.0 [TERM].",
            ipNotAllowed     : "Authenticate failed for user avnindra.sharma because client IP 203.0.113.7 is not in allowed list for user or group.",
    ]

    /** The whole point: an attacker must not be able to tell these six apart, nor tell any of them from the
     *  others, so probing usernames yields nothing. */
    @Test
    void loginSessionGivesEveryRefusalTheSameAnswer() {
        List<String> distinctReplies = []
        ACCOUNT_REVEALING_REFUSALS.each { String gate, String frameworkText ->
            MessageFacadeStub message = new MessageFacadeStub()
            UserStub user = new UserStub(loginUserResult: false, loginFailureError: frameworkText)
            def ec = executionContext(message: message, user: user)

            Map<String, Object> result = AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "guess")

            String rendered = "${result.errors}${result.messages}"
            assertFalse(rendered.contains("avnindra.sharma"), "${gate} leaked the account name: ${rendered}")
            assertFalse(rendered.contains("DISTMP") || rendered.contains("DISPRM") || rendered.contains("TERM"),
                    "${gate} leaked the internal code: ${rendered}")
            assertFalse(rendered.contains("203.0.113.7"), "${gate} leaked the IP fence: ${rendered}")
            assertFalse(result.passwordChangeRequired as boolean, "${gate} is not recoverable by changing the password")
            distinctReplies.add(rendered)
        }

        assertEquals(1, distinctReplies.toSet().size(),
                "every refusal must be indistinguishable, got: ${distinctReplies.toSet()}")
        assertEquals("[Invalid username or password][]", distinctReplies.first())
    }

    /** An account that exists and one that does not must be answered identically — the narrowest statement
     *  of the leak, kept separate so a regression names itself. */
    @Test
    void loginSessionDoesNotRevealWhetherTheAccountExists() {
        MessageFacadeStub unknownMessage = new MessageFacadeStub()
        Map<String, Object> unknown = AuthFacadeSupport.loginSession(
                executionContext(message: unknownMessage, user: new UserStub(
                        loginUserResult: false, loginFailureError: ACCOUNT_REVEALING_REFUSALS.unknownAccount)),
                "avnindra.sharma", "guess")

        MessageFacadeStub existingMessage = new MessageFacadeStub()
        Map<String, Object> existing = AuthFacadeSupport.loginSession(
                executionContext(message: existingMessage, user: new UserStub(
                        loginUserResult: false, loginFailureError: ACCOUNT_REVEALING_REFUSALS.wrongPassword)),
                "avnindra.sharma", "guess")

        assertEquals(unknown.errors, existing.errors)
        assertEquals(unknown.messages, existing.messages)
        assertEquals(unknown.ok, existing.ok)
        assertEquals(unknown.authenticated, existing.authenticated)
        assertEquals(unknown.passwordChangeRequired, existing.passwordChangeRequired)
    }

    /** Identical wording is no use if one answer is reliably quicker. MoquiShiroRealm decides "no such
     *  account" before it ever reaches the credentials matcher, so that reply skips the password hash and
     *  returns sooner — measurably so. Every refused login must therefore spend exactly one hash. */
    @Test
    void loginSessionSpendsTheHashTheFrameworkSkipped() {
        EcfiStub ecfi = new EcfiStub(credentialsMatch: false)
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(loginUserResult: false,
                loginFailureError: ACCOUNT_REVEALING_REFUSALS.unknownAccount)
        def ec = executionContext(message: message, user: user, ecfi: ecfi)

        AuthFacadeSupport.loginSession(ec, "no.such.person", "guess")

        assertEquals(1, ecfi.credentialChecks.size(),
                "a refusal decided before the password check must still spend a credential check")
    }

    /** ...and exactly one. Doubling up on a path that already hashed would just invert the tell. */
    @Test
    void loginSessionDoesNotSpendASecondHashWhenTheFrameworkAlreadyDidOne() {
        // The IP allow-list gate is raised in loginPostPassword, i.e. after the credentials matcher ran.
        EcfiStub ecfi = new EcfiStub(credentialsMatch: false)
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(loginUserResult: false,
                loginFailureError: ACCOUNT_REVEALING_REFUSALS.ipNotAllowed)
        def ec = executionContext(message: message, user: user, ecfi: ecfi)

        AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "correct-password")

        assertEquals(0, ecfi.credentialChecks.size(),
                "the framework already hashed on this path; a decoy would make it the slow one instead")
    }

    /** A wrong password is refused AFTER the realm hashed it, so a decoy would make it the slow refusal: with the
     *  PBKDF2 hash (DAR-BE-268) two hashes against an unknown username's one is a tell far past the floor. */
    @Test
    void loginSessionDoesNotSpendADecoyOnAWrongPassword() {
        EcfiStub ecfi = new EcfiStub(credentialsMatch: false)
        UserStub user = new UserStub(loginUserResult: false, loginFailureError: ACCOUNT_REVEALING_REFUSALS.wrongPassword)
        AuthFacadeSupport.loginSession(executionContext(user: user, ecfi: ecfi), "avnindra.sharma", "guess")
        assertEquals(0, ecfi.credentialChecks.size(), "the realm already spent the hash on a wrong password")
    }

    /** Review L3: the floor sits above the measured hash cost, and that cost is measured before the first attempt, so
     *  parity holds from the first refusal after start, not only once some refusal has spent a decoy. */
    @Test
    void theFirstRefusalAfterStartIsHeldAboveTheHashCost() {
        AuthFacadeSupport.@passwordHashCostMillis = 0L
        AuthFacadeSupport.@passwordHashCostMeasured = false
        try {
            EcfiStub ecfi = new EcfiStub(credentialsMatch: false, checkMillis: 60L)
            UserStub user = new UserStub(loginUserResult: false, loginFailureError: ACCOUNT_REVEALING_REFUSALS.wrongPassword,
                    loginMillis: 60L)
            def ec = executionContext(user: user, ecfi: ecfi)
            long started = System.nanoTime()
            AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "guess")
            long elapsed = (System.nanoTime() - started).intdiv(1_000_000L)
            assertTrue(AuthFacadeSupport.@passwordHashCostMillis >= 60L, "measured before the attempt")
            // the measurement (60), then the attempt held to 25 + 60 (the realm's own hash is 60 of it)
            assertTrue(elapsed >= 145L, "the first refusal was held above the hash cost, took ${elapsed}ms")
        } finally {
            AuthFacadeSupport.@passwordHashCostMillis = 0L
            AuthFacadeSupport.@passwordHashCostMeasured = false
        }
    }

    /** The refusal reasons are a contract the UIs switch on (DAR-BE-270 spec, API as built): this is the whole set.
     *  DAR-BE-301's passkey-first sign-in added PASSKEY_REFUSED, TOO_MANY_ATTEMPTS and PASSWORD_CHANGE_REQUIRED
     *  (begin/finish#PasskeyFirstSignIn in the API contract). */
    @Test
    void refusalReasonsAreTheDocumentedSet() {
        assertEquals(["CODE", "PASSKEY", "PROOF_NEEDED", "PASSWORD", "CHALLENGE_ENDED", "SETUP_EXPIRED", "PASSKEYS_UNAVAILABLE",
                      "PASSKEY_LIMIT", "PASSKEY_EXISTS", "ACCOUNT_CANNOT_SIGN_IN", "SIGN_IN_FIRST",
                      "PASSKEY_REFUSED", "TOO_MANY_ATTEMPTS", "PASSWORD_CHANGE_REQUIRED"] as Set,
                TwoFactorRefusal.values()*.reason.findAll { it } as Set)
    }

    /** A refusal whose wording this code does not recognise must fall to the safe side — spend the hash.
     *  Framework wording drifting should cost a redundant hash, never reopen the timing channel. */
    @Test
    void loginSessionSpendsAHashForARefusalItDoesNotRecognise() {
        EcfiStub ecfi = new EcfiStub(credentialsMatch: false)
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(loginUserResult: false,
                loginFailureError: "Authenticate failed for some reason invented after this code was written")
        def ec = executionContext(message: message, user: user, ecfi: ecfi)

        AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "guess")

        assertEquals(1, ecfi.credentialChecks.size())
    }

    /** The password-change reasons are reached only after the password matched, so the hash is already spent
     *  and the reply is not part of the anonymous enumeration surface. */
    @Test
    void loginSessionDoesNotSpendADecoyHashOnThePasswordChangePath() {
        EcfiStub ecfi = new EcfiStub(credentialsMatch: false)
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(loginUserResult: false, loginFailureError: FRAMEWORK_PWDCHG_ERROR)
        def ec = executionContext(message: message, user: user, ecfi: ecfi)

        Map<String, Object> result = AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "temp-pass")

        assertTrue(result.passwordChangeRequired as boolean)
        assertEquals(0, ecfi.credentialChecks.size())
    }

    /** Equalising the work only got the two refusals to within ~0.7ms of each other: a wrong password for an
     *  account that EXISTS also writes increment#UserAccountFailedLogins, and there is no honest equivalent
     *  to run for a username with no row to write to. So every refusal is additionally held to a floor. */
    @Test
    void loginSessionHoldsEveryRefusalToTheSameFloor() {
        List<Long> elapsed = [ACCOUNT_REVEALING_REFUSALS.unknownAccount,
                              ACCOUNT_REVEALING_REFUSALS.wrongPassword,
                              ACCOUNT_REVEALING_REFUSALS.disabled].collect { String frameworkText ->
            MessageFacadeStub message = new MessageFacadeStub()
            UserStub user = new UserStub(loginUserResult: false, loginFailureError: frameworkText)
            def ec = executionContext(message: message, user: user)

            long startedNanos = System.nanoTime()
            AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "guess")
            return (System.nanoTime() - startedNanos).intdiv(1_000_000L)
        }

        elapsed.each { Long millis ->
            assertTrue(millis >= 25L, "a refused login returned in ${millis}ms, under the 25ms floor")
        }
    }

    /** The floor is for refusals only. Padding a successful login would tax every real sign-in to hide
     *  something the response announces anyway. */
    @Test
    void loginSessionDoesNotHoldBackASuccessfulSignIn() {
        Closure<Long> signIn = {
            MessageFacadeStub message = new MessageFacadeStub()
            UserStub user = new UserStub(userId: "EX_USER", username: "test.user",
                    loginUserResult: true, loginKey: "issued-token")
            def ec = executionContext(message: message, user: user, factory: new FactoryStub(expireHours: 2.0f))

            long startedNanos = System.nanoTime()
            Map<String, Object> result = AuthFacadeSupport.loginSession(ec, "test.user", "secret")
            assertTrue(result.authenticated as boolean)
            return (System.nanoTime() - startedNanos).intdiv(1_000_000L)
        }

        // Warm the path first: a cold first call spends more than the floor on class loading alone, which
        // would look exactly like padding that is not there.
        3.times { signIn.call() }

        // Take the FASTEST of several samples, not a single one. The bound being asserted is the floor
        // itself, so there is no headroom to absorb a descheduled sample — and the suite now runs several
        // JVMs at once, which makes that routine rather than exceptional. A floor would apply to every
        // call and so would lift the minimum too, which is what keeps this sensitive to the real defect.
        // 20 samples, not 5: CI runs several test JVMs at once, and all of 5 samples over the floor happened there
        // (2026-11-20, shard 1/4) with no padding in the code. A floor would lift every sample, so the minimum stays
        // as sensitive to the real defect.
        long elapsedMillis = (1..20).collect { signIn.call() as Long }.min()

        assertTrue(elapsedMillis < 25L, "a successful sign-in waited ${elapsedMillis}ms behind the refusal floor")
    }

    /** Collapsing the refusals must not also blind support: the reason still has to reach the server log. */
    @Test
    void loginSessionKeepsTheRealReasonOutOfTheReplyButNotOutOfTheLog() {
        MessageFacadeStub message = new MessageFacadeStub()
        UserStub user = new UserStub(loginUserResult: false,
                loginFailureError: ACCOUNT_REVEALING_REFUSALS.disabled)
        def ec = executionContext(message: message, user: user)

        Map<String, Object> result = AuthFacadeSupport.loginSession(ec, "avnindra.sharma", "guess")

        // The MessageFacade — the only channel that reaches the caller — retains nothing but the generic text.
        assertEquals(["Invalid username or password"], message.errors)
        assertEquals([], message.messages)
        assertEquals(["Invalid username or password"], result.errors)
    }

    @Test
    void changeExpiredPasswordUpdatesPasswordAndRevokesEveryOtherSession() {
        MessageFacadeStub message = new MessageFacadeStub()
        ServiceFacadeStub service = new ServiceFacadeStub(message: message, resultsByName: [
                "org.moqui.impl.UserServices.update#Password": [updateSuccessful: true, passwordIssues: false],
        ])
        FinderStub loginKeys = new FinderStub(deleteAllResult: 3)
        FinderStub cliSessions = new FinderStub()
        FinderStub deviceCodes = new FinderStub()
        FinderStub accounts = new FinderStub(oneResult: [userId: "EX_USER", username: "avnindra.sharma", disabled: "N"])
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserAccount": accounts,
                "moqui.security.UserLoginKey": loginKeys,
                "darpan.auth.CliSession": cliSessions,
                "darpan.auth.CliDeviceCode": deviceCodes,
        ])
        def ec = executionContext(message: message, entity: entity, service: service)

        Map<String, Object> result = AuthFacadeSupport.changeExpiredPassword(
                ec, "avnindra.sharma", "temp-pass", "N3w-password!", "N3w-password!")

        assertTrue(result.passwordUpdated as boolean)
        assertTrue(result.ok as boolean)
        assertEquals([], result.errors)
        assertEquals("EX_USER", service.callTo("org.moqui.impl.UserServices.update#Password").parametersMap.userId)
        assertEquals("temp-pass", service.callTo("org.moqui.impl.UserServices.update#Password").parametersMap.oldPassword)
        assertEndsEverySignIn("EX_USER", loginKeys, cliSessions, deviceCodes, accounts)
    }

    /** OC39: a password change whose sign-out fails must fail, so its transaction rolls the new password back. Before,
     *  the key delete was caught and logged: the password changed while every other device kept its key. */
    @Test
    void changeExpiredPasswordFailsClosedWhenItsSignOutFails() {
        MessageFacadeStub message = new MessageFacadeStub()
        ServiceFacadeStub service = new ServiceFacadeStub(message: message, resultsByName: [
                "org.moqui.impl.UserServices.update#Password": [updateSuccessful: true, passwordIssues: false],
        ])
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserAccount": new FinderStub(oneResult: [userId: "EX_USER", username: "avnindra.sharma", disabled: "N"]),
                "moqui.security.UserLoginKey": new FinderStub(failure: new IllegalStateException("database unavailable")),
        ])
        def ec = executionContext(message: message, entity: entity, service: service)

        assertThrows(IllegalStateException) {
            AuthFacadeSupport.changeExpiredPassword(ec, "avnindra.sharma", "temp-pass", "N3w-password!", "N3w-password!")
        }
    }

    /** OC39 + F4 (kept, Aditi): sign out everywhere ends CLI sign-ins too, and refuses rather than reporting a partial
     *  sign-out. */
    @Test
    void logoutAllSessionsEndsEverySignInAndFailsClosed() {
        FinderStub loginKeys = new FinderStub(deleteAllResult: 2)
        FinderStub cliSessions = new FinderStub()
        FinderStub deviceCodes = new FinderStub()
        FinderStub accounts = new FinderStub(oneResult: [userId: "EX_USER", username: "test.user"])
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user")
        def ec = executionContext(user: user, entity: new EntityFacadeStub(finders: [
                "moqui.security.UserLoginKey": loginKeys, "darpan.auth.CliSession": cliSessions, "darpan.auth.CliDeviceCode": deviceCodes,
                "moqui.security.UserAccount": accounts]))

        Map<String, Object> result = AuthFacadeSupport.logoutAllSessions(ec)

        assertEquals(2, result.allSessionsRevoked)
        assertTrue(result.authTokenRevoked as boolean)
        assertEndsEverySignIn("EX_USER", loginKeys, cliSessions, deviceCodes, accounts)

        UserStub failingUser = new UserStub(userId: "EX_USER", username: "test.user")
        def failing = executionContext(user: failingUser, entity: new EntityFacadeStub(finders: [
                "darpan.auth.CliDeviceCode": new FinderStub(failure: new IllegalStateException("database unavailable"))]))
        assertThrows(IllegalStateException) { AuthFacadeSupport.logoutAllSessions(failing) }
    }

    /** OC86 first: the person's sessionsEndedDate moves to now, so every web session older than it, holding no live key,
     *  ends on its next request (AuthSessionSupport.enforceWebSignInLifetime); then every key of the person deleted, every
     *  live CLI session revoked, every approved and uncollected CLI sign-in denied. */
    private static void assertEndsEverySignIn(String userId, FinderStub loginKeys, FinderStub cliSessions, FinderStub deviceCodes,
                                              FinderStub accounts) {
        assertEquals(userId, accounts.conditions.userId)
        assertNotNull(accounts.updatedWith?.sessionsEndedDate, "the person's sessionsEndedDate moves, so their other web sessions end")
        assertEquals([userId: userId], loginKeys.conditions)
        assertEquals([userId: userId, revokedDate: null], cliSessions.conditions)
        assertNotNull(cliSessions.updatedWith?.revokedDate, "live CLI sessions are revoked")
        assertEquals([approvedByUserId: userId, statusId: "APPROVED"], deviceCodes.conditions)
        assertEquals([statusId: "DENIED"], deviceCodes.updatedWith, "an approved CLI sign-in not yet collected is denied")
    }

    /** An unknown username and a wrong current password must be indistinguishable, or this anonymous endpoint
     *  answers "does this account exist?" for anyone who asks. */
    @Test
    void changeExpiredPasswordGivesUnknownAndWrongTheSameAnswer() {
        MessageFacadeStub unknownMessage = new MessageFacadeStub()
        EntityFacadeStub noAccount = new EntityFacadeStub(finders: [
                "moqui.security.UserAccount": new FinderStub(oneResult: null),
        ])
        Map<String, Object> unknownResult = AuthFacadeSupport.changeExpiredPassword(
                executionContext(message: unknownMessage, entity: noAccount),
                "no.such.user", "whatever", "N3w-password!", "N3w-password!")

        MessageFacadeStub wrongMessage = new MessageFacadeStub()
        ServiceFacadeStub service = new ServiceFacadeStub(message: wrongMessage, resultsByName: [
                "org.moqui.impl.UserServices.update#Password": [updateSuccessful: false, passwordIssues: false],
        ], publicMessagesByName: [
                "org.moqui.impl.UserServices.update#Password": "Password incorrect for user avnindra.sharma",
        ])
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserAccount": new FinderStub(oneResult: [userId: "EX_USER", username: "avnindra.sharma", disabled: "N"]),
        ])
        Map<String, Object> wrongResult = AuthFacadeSupport.changeExpiredPassword(
                executionContext(message: wrongMessage, entity: entity, service: service),
                "avnindra.sharma", "wrong-pass", "N3w-password!", "N3w-password!")

        assertFalse(unknownResult.passwordUpdated as boolean)
        assertFalse(wrongResult.passwordUpdated as boolean)
        assertEquals(unknownResult.errors, wrongResult.errors)
        assertEquals(unknownResult.messages, wrongResult.messages)
        assertFalse("${wrongResult.errors}${wrongResult.messages}".contains("avnindra.sharma"))
    }

    /** update#Password never counts a failed attempt, so without this the endpoint is a password-guessing
     *  channel that never trips the max-failures lockout login enforces. DAR-BE-399: counted before the compare. */
    @Test
    void changeExpiredPasswordCountsAWrongCurrentPasswordAgainstTheLockout() {
        MessageFacadeStub message = new MessageFacadeStub()
        ServiceFacadeStub service = new ServiceFacadeStub(message: message, resultsByName: [
                "org.moqui.impl.UserServices.update#Password": [updateSuccessful: false, passwordIssues: false],
        ], publicMessagesByName: [
                "org.moqui.impl.UserServices.update#Password": "Password incorrect for user avnindra.sharma",
        ])
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserAccount": new FinderStub(oneResult: [userId: "EX_USER", username: "avnindra.sharma", disabled: "N"]),
        ])
        def ec = executionContext(message: message, entity: entity, service: service)

        AuthFacadeSupport.changeExpiredPassword(ec, "avnindra.sharma", "wrong-pass", "N3w-password!", "N3w-password!")

        ServiceCallStub increment = service.callTo(INCREMENT)
        assertNotNull(increment, "a wrong current password must count against the account lockout")
        assertEquals("EX_USER", increment.parametersMap.userId)
        assertTrue(service.calls.indexOf(increment) < service.calls.indexOf(service.callTo("org.moqui.impl.UserServices.update#Password")),
                "counted before the current password is compared")
        assertEquals([], entity.finders[ACCOUNT].updates, "a wrong one keeps its count")
    }

    /** A new password the user typed badly is not a credential guess; counting it would let a user lock
     *  themselves out by failing the password policy three times. DAR-BE-399: the attempt is counted before the compare,
     *  and the matched current password takes its count back. */
    @Test
    void changeExpiredPasswordDoesNotCountAPolicyFailureAgainstTheLockout() {
        MessageFacadeStub message = new MessageFacadeStub()
        // Faithful to update#PasswordInternal: the actionable reason goes to the messages list, while the
        // error it fails with is the contentless summary.
        ServiceFacadeStub service = new ServiceFacadeStub(message: message, resultsByName: [
                "org.moqui.impl.UserServices.update#Password": [updateSuccessful: false, passwordIssues: true],
        ], errorsByName: [
                "org.moqui.impl.UserServices.update#Password": "Found issues with password so not updating",
        ], publicMessagesByName: [
                "org.moqui.impl.UserServices.update#Password": "Password shorter than 8 characters",
        ])
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserAccount": new FinderStub(oneResult: [userId: "EX_USER", username: "avnindra.sharma", disabled: "N"]),
        ])
        def ec = executionContext(message: message, entity: entity, service: service)

        Map<String, Object> result = AuthFacadeSupport.changeExpiredPassword(
                ec, "avnindra.sharma", "temp-pass", "short", "short")

        assertFalse(result.passwordUpdated as boolean)
        assertNotNull(service.callTo(INCREMENT))
        assertEquals(["EX_USER"], entity.finders[ACCOUNT].updates*.userId, "the matched current password takes its count back")
        // Policy complaints are only reachable after the current password verified, so they are safe to show
        // — and withholding them would leave the user guessing why the new password was refused. They must
        // arrive as errors, because that is the only field a JSON-RPC error response carries.
        assertEquals(["Password shorter than 8 characters"], result.errors)
        assertFalse(result.errors.contains("Found issues with password so not updating"))
    }

    /** The framework disables an account after too many failed logins. update#Password does not look at that
     *  flag, so without this gate the account could reset its way straight past its own lockout. */
    @Test
    void changeExpiredPasswordRefusesADisabledAccount() {
        MessageFacadeStub message = new MessageFacadeStub()
        ServiceFacadeStub service = new ServiceFacadeStub(message: message)
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserAccount": new FinderStub(oneResult: [userId: "EX_USER", username: "avnindra.sharma", disabled: "Y"]),
        ])
        def ec = executionContext(message: message, entity: entity, service: service)

        Map<String, Object> result = AuthFacadeSupport.changeExpiredPassword(
                ec, "avnindra.sharma", "temp-pass", "N3w-password!", "N3w-password!")

        assertFalse(result.passwordUpdated as boolean)
        assertEquals(null, service.callTo("org.moqui.impl.UserServices.update#Password"),
                "a disabled account must not reach the framework password change at all")
    }

    /** OC208b: a burst of wrong guesses can lock the account between change#ExpiredPassword's count and its compare. The
     *  right password then changes nothing: no new password, no sign-in ended, and its count is not taken back
     *  (DAR-BE-399: the refund is written on the row the change already holds, so it is refused there). */
    @Test
    void changeExpiredPasswordRefusesWhenTheAccountLockedWhileItsPasswordWasChecked() {
        MessageFacadeStub message = new MessageFacadeStub()
        ServiceFacadeStub service = new ServiceFacadeStub(message: message, resultsByName: [
                "org.moqui.impl.UserServices.update#Password": [updateSuccessful: true, passwordIssues: false],
        ])
        Map open = [userId: "EX_USER", username: "avnindra.sharma", disabled: "N"]
        Map locked = [userId: "EX_USER", username: "avnindra.sharma", disabled: "Y", disabledDateTime: null]
        FinderStub loginKeys = new FinderStub(deleteAllResult: 3)
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                // The account read, the count's reads before and after, then the row under the change's lock.
                "moqui.security.UserAccount": new SequenceFinderStub(results: [open, open, open, locked]),
                "moqui.security.UserLoginKey": loginKeys,
        ])
        def ec = executionContext(message: message, entity: entity, service: service)

        Map<String, Object> result = AuthFacadeSupport.changeExpiredPassword(
                ec, "avnindra.sharma", "temp-pass", "N3w-password!", "N3w-password!")

        assertFalse(result.passwordUpdated as boolean)
        assertEquals(["Unable to change the password. Check the username and current password."], result.errors,
                "the same answer as a wrong password; the error rolls the framework's password change back")
        assertNotNull(service.callTo(INCREMENT))
        assertEquals([], entity.finders[ACCOUNT].updates, "the count stays: another attempt's lockout is in effect")
        assertFalse(loginKeys.conditions.containsKey("userId"), "no sign-in is ended for a refused change")
    }

    /** OC208b: a refusal the realm raises AFTER the password matched (the account locked while it was hashed) spent the
     *  hash already. It reads exactly like a lockout found before the hash (no client may tell them apart); the realm's
     *  shared-map flag is what says so. A decoy on top would make the right-but-refused password the one slow reply. */
    @Test
    void loginSessionDoesNotSpendADecoyWhenTheAccountLockedWhileItsPasswordWasChecked() {
        String lockedText = "Authenticate failed for user avnindra.sharma because account is disabled and will not be re-enabled until 2026-11-28 23:10:00.0 [DISTMP]."
        ContextStack context = new ContextStack()
        context.getSharedMap().put(AuthFacadeSupport.REFUSED_AFTER_PASSWORD_MATCHED, Boolean.TRUE) // a stale flag: cleared first
        EcfiStub before = new EcfiStub(credentialsMatch: false)
        UserStub beforeHash = new UserStub(loginUserResult: false, loginFailureError: lockedText)
        AuthFacadeSupport.loginSession(executionContext(user: beforeHash, ecfi: before, context: context), "avnindra.sharma", "a-guess")
        assertEquals(1, before.credentialChecks.size(), "a lockout found before the hash spends the decoy (the flag left by an earlier attempt is cleared)")

        EcfiStub after = new EcfiStub(credentialsMatch: false)
        UserStub afterMatch = new UserStub(loginUserResult: false, loginFailureError: lockedText,
                onLoginRefused: { context.getSharedMap().put(AuthFacadeSupport.REFUSED_AFTER_PASSWORD_MATCHED, Boolean.TRUE) })
        AuthFacadeSupport.loginSession(executionContext(user: afterMatch, ecfi: after, context: context), "avnindra.sharma", "right-password")
        assertEquals(0, after.credentialChecks.size(), "the realm already spent the hash on the right password")
    }

    /** A current password that matched while a burst locked the account answers no, and keeps its count (DAR-BE-399:
     *  counted before the compare, not taken back while another attempt's lockout is in effect). */
    @Test
    void ownPasswordCountsARightPasswordRefusedBecauseTheAccountLockedMeanwhile() {
        MessageFacadeStub message = new MessageFacadeStub()
        ServiceFacadeStub service = new ServiceFacadeStub(message: message)
        Map open = [userId: "EX_USER", username: "test.user", currentPassword: "hashed-password", passwordSalt: "salt",
                    passwordHashType: "SHA-256", passwordBase64: "N", disabled: "N"]
        Map locked = open + [disabled: "Y", disabledDateTime: null]
        UserStub user = new UserStub(userId: "EX_USER", username: "test.user")
        def ec = executionContext(message: message, user: user, service: service, ecfi: new EcfiStub(credentialsMatch: true),
                // The account read, the count's reads before and after, then the refund's read.
                entity: new EntityFacadeStub(finders: ["moqui.security.UserAccount": new SequenceFinderStub(results: [open, open, open, locked])]))

        assertFalse(AuthFacadeSupport.verifyOwnPassword(ec, "old-password").passwordVerified as boolean)
        assertNotNull(service.callTo(INCREMENT))
        assertEquals([], ec.entity.finders[ACCOUNT].updates)
    }

    /** A finder whose one() answers its results in turn: a row read again after something changed it. */
    static class SequenceFinderStub extends FinderStub {
        List results = []
        int reads = 0
        @Override
        Object one() { return row(results[Math.min(reads++, results.size() - 1)]) }
    }

    /** Login resolves an account case-insensitively, so a user who signed in as "Avnindra.Sharma" and was
     *  told to change their password must not hit a dead end on the very next step. */
    @Test
    void changeExpiredPasswordResolvesTheAccountTheSameWayLoginDoes() {
        MessageFacadeStub message = new MessageFacadeStub()
        ServiceFacadeStub service = new ServiceFacadeStub(message: message, resultsByName: [
                "org.moqui.impl.UserServices.update#Password": [updateSuccessful: true, passwordIssues: false],
        ])
        EntityFacadeStub entity = new EntityFacadeStub(finders: [
                "moqui.security.UserAccount": new FinderStub(oneResult: [userId: "EX_USER", username: "avnindra.sharma", disabled: "N"]),
        ])
        def ec = executionContext(message: message, entity: entity, service: service)

        Map<String, Object> result = AuthFacadeSupport.changeExpiredPassword(
                ec, "Avnindra.Sharma", "temp-pass", "N3w-password!", "N3w-password!")

        assertTrue(result.passwordUpdated as boolean)
    }

    @Test
    void changeExpiredPasswordRequiresEveryField() {
        MessageFacadeStub message = new MessageFacadeStub()
        ServiceFacadeStub service = new ServiceFacadeStub(message: message)
        def ec = executionContext(message: message, service: service)

        Map<String, Object> result = AuthFacadeSupport.changeExpiredPassword(ec, "avnindra.sharma", "", "", "")

        assertFalse(result.ok as boolean)
        assertFalse(result.passwordUpdated as boolean)
        assertEquals(null, service.callTo("org.moqui.impl.UserServices.update#Password"))
    }

    private static Expando executionContext(Map overrides = [:]) {
        RequestStub request = overrides.request ?: new RequestStub()
        MessageFacadeStub message = overrides.message ?: new MessageFacadeStub()
        FactoryStub factory = overrides.factory ?: new FactoryStub()
        EntityFacadeStub entity = overrides.entity ?: new EntityFacadeStub()
        UserStub user = overrides.user ?: new UserStub()
        ResponseStub response = overrides.response ?: new ResponseStub()

        user.message = user.message ?: message

        return new Expando(
                message: message,
                user: user,
                web: new Expando(request: request, response: response),
                factory: factory,
                ecfi: overrides.ecfi ?: new EcfiStub(credentialsMatch: true),
                entity: entity,
                service: overrides.service ?: new ServiceFacadeStub(message: message),
                transaction: overrides.transaction ?: new TransactionStub(),
                l10n: new Expando(locale: Locale.forLanguageTag("en-US"), timeZone: "Asia/Kolkata"),
                context: overrides.context
        )
    }

    static class MessageFacadeStub {
        final List<String> messages = []
        final List<String> errors = []

        void addError(String message) {
            errors.add(message)
        }

        void addMessage(String message) {
            messages.add(message)
        }

        /** Mirrors MessageFacadeImpl.addPublic: a plain message, NOT an error. update#Password reports
         *  "user not found" and "password incorrect" this way, which is why they survive an ok:true envelope
         *  unless the facade sanitizes them. */
        void addPublic(String message, String type) {
            messages.add(message)
        }

        /** Mirrors MessageFacadeImpl.clearAll: genuinely discards. Deliberately NOT clearErrors(), which
         *  moves errors into the messages list instead of dropping them. */
        void clearAll() {
            messages.clear()
            errors.clear()
        }

        boolean hasError() {
            return !errors.isEmpty()
        }

        List<String> getMessages() {
            return messages
        }

        List<String> getErrors() {
            return errors
        }

        List<Object> getValidationErrors() {
            return []
        }

        // OC40': AuthPrimitives.countAttempt isolates the counter's errors as ErrorLogCapture.flush does.
        private final LinkedList<List<String>> savedErrors = new LinkedList<>()

        void pushErrors() {
            savedErrors.addFirst(new ArrayList<>(errors))
            errors.clear()
        }

        void popErrors() {
            if (savedErrors) errors.addAll(0, savedErrors.removeFirst())
        }

        List<Object> getMessageInfos() {
            return messages.collect { new Expando(message: it, type: "info") }
        }

        List<Object> getPublicMessageInfos() {
            return []
        }

        void addMessage(String message, Object type) {
            messages.add(message)
        }
    }

    static class UserStub {
        String userId
        String username
        String loginKey
        MessageFacadeStub message
        /** Text MoquiShiroRealm would have left in the MessageFacade when loginUser rejects the attempt.
         *  loginUser itself returns a bare false for every rejection reason, so this is the only channel
         *  that carries which one. */
        String loginFailureError
        /** OC208b: what the realm does on the way to the refusal (sets REFUSED_AFTER_PASSWORD_MATCHED). */
        Closure onLoginRefused
        boolean loginUserResult = false
        boolean loggedOut = false
        boolean loggedOutLocally = false
        Map<String, Object> preferences = [:]
        Map<String, Object> context = [:]
        Timestamp nowTimestamp = new Timestamp(System.currentTimeMillis())
        Object userAccount = new Expando(timeZone: "Asia/Kolkata")

        /** How long the realm's own password check takes here (a slow hash), for the timing tests. */
        long loginMillis = 0L

        boolean loginUser(String loginUsername, String password) {
            if (loginMillis) Thread.sleep(loginMillis)
            if (loginUserResult) {
                userId = userId ?: "EX_USER"
                username = username ?: loginUsername
            } else if (loginFailureError) {
                onLoginRefused?.call()
                message?.addError(loginFailureError)
            }
            return loginUserResult
        }

        Float loginKeyHours

        String getLoginKey() {
            return loginKey
        }

        String getLoginKey(float expireHours) {
            loginKeyHours = expireHours
            return loginKey
        }

        Object getPreference(String preferenceKey) {
            return preferences[preferenceKey]
        }

        void setPreference(String preferenceKey, Object preferenceValue) {
            preferences[preferenceKey] = preferenceValue
        }

        void logoutUser() {
            loggedOut = true
            userId = null
            username = null
        }

        void logoutLocal() {
            loggedOutLocally = true
            userId = null
            username = null
        }
    }

    static class EcfiStub {
        boolean credentialsMatch
        Object requestedHashType
        boolean requestedBase64
        String passwordHashType = "SHA-256"
        /** One entry per credential check actually spent on this request. UserStub fakes the framework's own
         *  check, so in these tests this counts decoys only — exactly what the timing parity depends on. */
        List<String> credentialChecks = []
        /** How long one credential check takes (a slow hash), for the timing tests. */
        long checkMillis = 0L

        Object getCredentialsMatcher(Object hashType, boolean base64) {
            requestedHashType = hashType
            requestedBase64 = base64
            return new CredentialsMatcherStub(credentialsMatch: credentialsMatch, ecfi: this)
        }

        String getPasswordHashType() {
            return passwordHashType
        }

        String getSimpleHash(String source, String salt) {
            return "hash:${source}:${salt}"
        }
    }

    static class CredentialsMatcherStub {
        boolean credentialsMatch
        EcfiStub ecfi

        boolean doCredentialsMatch(Object token, Object info) {
            if (ecfi?.checkMillis) Thread.sleep(ecfi.checkMillis)
            ecfi?.credentialChecks?.add(info?.toString())
            return credentialsMatch
        }
    }

    static class EntityValueLikeUserAccountStub extends GroovyObjectSupport {
        String timeZone
        boolean updated = false

        @Override
        Object getProperty(String propertyName) {
            if (propertyName == "metaClass") {
                throw new IllegalArgumentException("The name [metaClass] is not a valid field name or relationship name for entity moqui.security.UserAccount")
            }
            if (propertyName == "timeZone") return timeZone
            if (propertyName == "updated") return updated
            return super.getProperty(propertyName)
        }

        @Override
        void setProperty(String propertyName, Object newValue) {
            if (propertyName == "timeZone") {
                timeZone = newValue?.toString()
                return
            }
            if (propertyName == "updated") {
                updated = newValue == true
                return
            }
            super.setProperty(propertyName, newValue)
        }

        void update() {
            updated = true
        }
    }

    static class RequestStub {
        Map<String, String> headers = [:]
        Map<String, String> parameters = [:]
        SessionStub session = new SessionStub()
        // Audit W5 #39 — AuthSessionSupport reads request.getCookies() for persistent-login restore.
        List<CookieStub> cookies = []
        boolean secure = false
        String serverName = "darpan.example.com"

        String getHeader(String name) {
            return headers[name]
        }

        String getParameter(String name) {
            return parameters[name]
        }

        SessionStub getSession(boolean create) {
            return session
        }

        CookieStub[] getCookies() {
            return cookies ? cookies.toArray(new CookieStub[0]) : null
        }

        boolean isSecure() {
            return secure
        }

        String getServerName() {
            return serverName
        }
    }

    // Audit W5 #39 — captures Set-Cookie headers so tests can assert SameSite/Secure/Max-Age.
    static class ResponseStub {
        List<Map<String, String>> headers = []

        void addHeader(String name, String value) {
            headers.add([name: name, value: value])
        }

        List<String> setCookieHeaders() {
            return headers.findAll { it.name == "Set-Cookie" }*.value
        }
    }

    static class CookieStub {
        String name
        String value
    }

    static class SessionStub {
        boolean invalidated = false

        void invalidate() {
            invalidated = true
        }
    }

    static class FactoryStub {
        float expireHours = 144.0f

        float getLoginKeyExpireHours() {
            return expireHours
        }

        String getLoginKeyHashType() {
            return "SHA-256"
        }

        String getSimpleHash(String input, String salt, Object hashType, boolean base64) {
            return "hash:${input}"
        }
    }

    /** OC207: ownPasswordMatches reads the person's account fresh (and again after the hash) for its lockout. */
    private static EntityFacadeStub accountRow(def account) {
        return new EntityFacadeStub(finders: ["moqui.security.UserAccount": new FinderStub(oneResult: account)])
    }

    static class EntityFacadeStub {
        Map<String, FinderStub> finders = [:]
        ConditionFactoryStub conditionFactory = new ConditionFactoryStub()

        FinderStub find(String entityName) {
            FinderStub finder = finders[entityName]
            if (finder == null) {
                finder = new FinderStub()
                finders[entityName] = finder
            }
            return finder
        }

        ConditionFactoryStub getConditionFactory() {
            return conditionFactory
        }
    }

    static class ConditionFactoryStub {
        ConditionStub makeCondition(String field, Object operator, Object value) {
            return new ConditionStub(field: field, value: value)
        }
    }

    static class ConditionStub {
        String field
        Object value
        boolean ignoreCaseApplied = false

        ConditionStub ignoreCase() {
            ignoreCaseApplied = true
            return this
        }
    }

    /** Stands in for the framework ServiceFacade so the anonymous password-change path can be driven without
     *  a running Moqui. Adds requireNewTransaction for the failed-login
     *  counter, which must survive the rollback of the enclosing transaction. */
    static class ServiceFacadeStub {
        List<ServiceCallStub> calls = []
        Map<String, Map> resultsByName = [:]
        Map<String, String> errorsByName = [:]
        MessageFacadeStub message
        /** Messages a stubbed service adds via addPublic — how update#Password reports identity failures. */
        Map<String, String> publicMessagesByName = [:]
        /** Services whose call throws, as a lock wait or database error would. */
        Map<String, RuntimeException> failuresByName = [:]

        ServiceCallStub sync() {
            ServiceCallStub call = new ServiceCallStub(facade: this)
            calls << call
            return call
        }

        ServiceCallStub callTo(String serviceName) {
            return calls.find { it.serviceName == serviceName }
        }
    }

    static class ServiceCallStub {
        ServiceFacadeStub facade
        String serviceName
        Map<String, Object> parametersMap = [:]
        boolean newTransactionRequired = false

        ServiceCallStub name(String serviceName) {
            this.serviceName = serviceName
            return this
        }

        ServiceCallStub parameters(Map<String, Object> parametersMap) {
            this.parametersMap = parametersMap
            return this
        }

        ServiceCallStub requireNewTransaction(boolean requireNewTransaction) {
            this.newTransactionRequired = requireNewTransaction
            return this
        }

        ServiceCallStub disableAuthz() {
            return this
        }

        Map<String, Object> call() {
            RuntimeException failure = facade?.failuresByName?.get(serviceName)
            if (failure) throw failure
            String error = facade?.errorsByName?.get(serviceName)
            if (error) facade?.message?.addError(error)
            String publicMessage = facade?.publicMessagesByName?.get(serviceName)
            if (publicMessage) facade?.message?.addPublic(publicMessage, "danger")
            return facade?.resultsByName?.get(serviceName) ?: [:]
        }
    }

    /** A Map row standing in for an entity value: update() records a copy of what was written. */
    static class RowStub extends LinkedHashMap<String, Object> {
        private final List<Map> log

        RowStub(Map values, List<Map> log) {
            super(values)
            this.log = log
        }

        void update() {
            log << new LinkedHashMap(this)
        }
    }

    /** DAR-BE-399: an attempt's count and refund run in transactions of their own (runRequireNew): here, in place. */
    static class TransactionStub {
        int requireNewCalls = 0

        Object runRequireNew(Integer timeout, String rollbackMessage, Closure work) {
            requireNewCalls++
            return work.call()
        }
    }

    static class FinderStub {
        Map<String, Object> conditions = [:]
        ConditionStub appliedCondition
        Object oneResult
        List listResult = []
        int deleteAllResult = 0

        FinderStub condition(String field, Object value) {
            conditions[field] = value
            return this
        }

        FinderStub condition(ConditionStub condition) {
            appliedCondition = condition
            return this
        }

        FinderStub disableAuthz() {
            return this
        }

        FinderStub conditionDate(String fromField, String thruField, Object moment) {
            return this
        }

        FinderStub useCache(boolean useCache) {
            return this
        }

        /** OC78: login#Session takes the person lock (TwoFactorRecords.lockPerson) after the password matched. */
        boolean lockedForUpdate = false

        FinderStub forUpdate(boolean forUpdate) {
            lockedForUpdate = forUpdate
            return this
        }

        FinderStub orderBy(String orderBy) {
            return this
        }

        Object one() {
            if (appliedCondition != null) {
                if (!(oneResult instanceof Map)) return row(oneResult)
                Object actual = oneResult[appliedCondition.field]
                return actual?.toString()?.equalsIgnoreCase(appliedCondition.value?.toString()) ? row(oneResult) : null
            }
            if (oneResult instanceof Map && !conditions.every { String field, Object value -> oneResult[field] == value }) {
                return null
            }
            return row(oneResult)
        }

        /** DAR-BE-399: each value.update() of a row this finder handed out (a matched guess taking its count back), as written. */
        List<Map> updates = []

        /** A row as an entity value: update() records what was written. */
        protected Object row(Object result) {
            if (result instanceof Map && !(result instanceof RowStub)) return new RowStub(result as Map, updates)
            if (result instanceof Expando && !((Expando) result).getProperties().containsKey("update")) {
                Expando value = (Expando) result
                value.setProperty("update", { -> updates << new LinkedHashMap(value.getProperties().findAll { it.key != "update" }) })
            }
            return result
        }

        List list() {
            return listResult.findAll { Object row ->
                if (!(row instanceof Map)) return true
                conditions.every { String field, Object value -> row[field] == value }
            }
        }

        /** The two-factor reads after a right password (TwoFactorRecords.enabled) count rows: none here, so no factor. */
        long count() {
            return list().size()
        }

        int deleteAll() {
            if (failure) throw failure
            return deleteAllResult
        }

        /** OC39: what an updateAll wrote, for the session-ending helper's revoke and deny. */
        Map<String, Object> updatedWith
        /** Set to make every write on this finder fail, as a database error would. */
        RuntimeException failure

        int updateAll(Map<String, Object> values) {
            if (failure) throw failure
            updatedWith = values
            return 1
        }
    }
}
