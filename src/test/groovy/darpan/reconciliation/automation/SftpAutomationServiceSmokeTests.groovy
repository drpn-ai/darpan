package darpan.reconciliation.automation

import darpan.config.DarpanSettings
import darpan.facade.common.TenantAccessSupport
import darpan.ops.ErrorChatSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SftpAutomationServiceSmokeTests {
    private static final JsonSlurper JSON_SLURPER = new JsonSlurper()

    private ExecutionContext ec
    private Path backendRoot
    private FakeSftpEnvironment sftpEnvironment

    @BeforeAll
    void setup() {
        backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "sftp-automation-smoke")
        ReconciliationSmokeTestSupport.seedCompareScopeFixtures(ec)
        ReconciliationSmokeTestSupport.seedSchemaBackedCsvMappingFixtures(ec)
        ReconciliationSmokeTestSupport.seedSftpServerFixtures(ec)
    }

    @AfterAll
    void cleanup() {
        SftpAutomationSupport.resetClientFactory()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void prepare() {
        ec.message.clearErrors()
        sftpEnvironment = new FakeSftpEnvironment()
        SftpAutomationSupport.setClientFactory { String host, String user, Integer port ->
            new FakeSftpClient(host, user, port, sftpEnvironment)
        }
    }

    @AfterEach
    void resetFactory() {
        SftpAutomationSupport.resetClientFactory()
    }

    @Test
    void sftpAutomationRoutesRuleSetCompareScopeAndUploadsUnifiedDiff() {
        sftpEnvironment.putFile("shopify.test", 22, "/incoming/products-1.json",
                readFixtureText("data/test/test-products-1.json"), 2000L)
        sftpEnvironment.putFile("oms.test", 22, "/incoming/products-2.json",
                readFixtureText("data/test/test-products-2.json"), 1000L)

        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationAutomationServices.poll#SftpAndReconcile")
                .parameters([
                        ruleSetId         : "DARPAN_TEST_PRODUCT_COMPARE_RS",
                        file1SftpServerId : "SHOPIFY_TEST_SFTP",
                        file2SftpServerId : "OMS_TEST_SFTP",
                        file1RemotePath   : "/incoming",
                        file2RemotePath   : "/incoming",
                        stageLocation     : "runtime://tmp/reconciliation/automation/input/smoke-ruleset",
                        outputLocation    : "runtime://tmp/reconciliation/automation/output/smoke-ruleset",
                        sparkMaster       : "local[1]",
                        sparkAppName      : "SftpAutomationServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertTrue(result.dataAvailable as Boolean)
        assertEquals("JSON", result.reconciliationType)
        assertEquals(4L, result.differenceCount)
        assertEquals(1L, result.onlyInFile1Count)
        assertEquals(1L, result.onlyInFile2Count)
        // DAR-OPS-029 S99-231: the rule differences reach the automation (and so its completion notice) as on the API path.
        assertEquals(2L, result.ruleDifferenceCount as Long, "the poll result carries the rule difference count")
        assertEquals(["price = price", "sku = sku"], ((List<Map>) result.ruleDifferenceFields)*.field.sort(),
                "and the fields the rules found differing")
        assertTrue(((List) result.validationErrors).isEmpty())
        assertTrue(((List) result.processingWarnings).isEmpty())
        assertNotNull(result.file1StagedLocation)
        assertNotNull(result.file2StagedLocation)
        assertNotNull(result.diffLocation)
        assertNotNull(result.diffFileName)
        assertTrue(new File(result.file1StagedLocation as String).exists())
        assertTrue(new File(result.file2StagedLocation as String).exists())

        Map<String, Object> diffDocument = parseOutputFile(result.diffLocation as String)
        assertEquals("DARPAN_TEST_PRODUCT_COMPARE_RS", diffDocument.metadata.ruleSetId)
        assertEquals("DARPAN_TEST_PRODUCT_JSON_SCOPE", diffDocument.metadata.compareScopeId)
        assertEquals("Smoke-test compare scope for product field mismatches.", diffDocument.metadata.compareScopeDescription)
        assertEquals("PRODUCT", diffDocument.metadata.objectType)
        assertEquals("JSON", diffDocument.metadata.reconciliation)
        assertEquals(4, diffDocument.summary.totalDifferences)
        assertEquals(1, diffDocument.summary.onlyInFile1Count)
        assertEquals(1, diffDocument.summary.onlyInFile2Count)
        assertEquals(2, diffDocument.summary.missingObjectDifferenceCount)
        assertEquals(2, diffDocument.summary.ruleDifferenceCount)
        assertEquals(0, diffDocument.summary.duplicateDifferenceCount, "OC118: the summary carries the duplicate count, so the total is checkable")

        List<Map<String, Object>> differences = ((List) diffDocument.differences).collect { it as Map<String, Object> }
        assertTrue(differences.any { Map<String, Object> row -> row.diffType == "MISSING_IN_FILE_2" && row.primaryId == "P300" })
        assertTrue(differences.any { Map<String, Object> row -> row.diffType == "MISSING_IN_FILE_1" && row.primaryId == "P500" })
        assertTrue(differences.any { Map<String, Object> row -> row.diffType == "FIELD_MISMATCH" && row.primaryId == "P200" && row.field == "sku = sku" })
        assertTrue(differences.any { Map<String, Object> row -> row.diffType == "FIELD_MISMATCH" && row.primaryId == "P400" && row.field == "price = price" })

        assertTrue(sftpEnvironment.hasFile("shopify.test", 22, "/incoming/archive/products-1.json"))
        assertTrue(sftpEnvironment.hasFile("oms.test", 22, "/incoming/archive/products-2.json"))
        assertTrue(sftpEnvironment.hasFile("shopify.test", 22, "/incoming/${result.diffFileName}"))
        String uploadedDiff = sftpEnvironment.readFile("shopify.test", 22, "/incoming/${result.diffFileName}")
        assertTrue(uploadedDiff.contains("\"ruleSetId\":\"DARPAN_TEST_PRODUCT_COMPARE_RS\""))
        assertTrue(uploadedDiff.contains("\"compareScopeId\":\"DARPAN_TEST_PRODUCT_JSON_SCOPE\""))
        assertTrue(uploadedDiff.contains("\"compareScopeDescription\":\"Smoke-test compare scope for product field mismatches.\""))
    }

    /**
     * OC116 (DAR-OPS-029 S07b). A side found while the other has not arrived stays where it is, so a later poll can still
     * reconcile the pair. It used to be archived at once, and every retry then found nothing on that side.
     */
    @Test
    void aSideFoundBeforeTheOtherArrivesIsLeftInPlaceSoTheNextPollReconcilesThePair() {
        sftpEnvironment.putFile("shopify.test", 22, "/incoming/products-1.json", readFixtureText("data/test/test-products-1.json"), 2000L)
        Map<String, Object> first = pollProducts("smoke-wait")
        assertFalse(first.dataAvailable as Boolean)
        assertTrue(sftpEnvironment.hasFile("shopify.test", 22, "/incoming/products-1.json"), "the file found first stays in place")
        assertFalse(sftpEnvironment.hasFile("shopify.test", 22, "/incoming/archive/products-1.json"), "and is not archived")

        sftpEnvironment.putFile("oms.test", 22, "/incoming/products-2.json", readFixtureText("data/test/test-products-2.json"), 1000L)
        Map<String, Object> second = pollProducts("smoke-wait")
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertTrue(second.dataAvailable as Boolean, "the next poll reconciles the pair")
        assertEquals(4L, second.differenceCount)
        assertTrue(sftpEnvironment.hasFile("shopify.test", 22, "/incoming/archive/products-1.json"))
        assertTrue(sftpEnvironment.hasFile("oms.test", 22, "/incoming/archive/products-2.json"))
    }

    /**
     * OC116. Both sides are archived before anything is reconciled; one that cannot be archived fails the poll with nothing
     * reconciled (no duplicate result next time), naming the file, its side, and the file already archived to move back.
     */
    @Test
    void anArchiveFailureFailsThePollBeforeReconcilingAndSaysWhatToMoveBack() {
        sftpEnvironment.putFile("shopify.test", 22, "/incoming/products-1.json", readFixtureText("data/test/test-products-1.json"), 2000L)
        sftpEnvironment.putFile("oms.test", 22, "/incoming/products-2.json", readFixtureText("data/test/test-products-2.json"), 1000L)
        sftpEnvironment.archiveFailsOn << "oms.test"
        Map<String, Object> result = pollProducts("smoke-archive")
        try {
            assertTrue(ec.message.hasError(), "an archive failure is a failed poll")
            String error = ec.message.errors.join("\n")
            assertTrue(error.contains("/incoming/products-2.json") && error.contains("file2"), error)
            assertTrue(error.contains("/incoming/archive/products-1.json") && error.contains("/incoming/products-1.json"),
                    "it says which file was already archived, and where to move it back: ${error}")
            assertFalse(result.dataAvailable as Boolean)
            assertEquals(null, result.diffFileName, "nothing is reconciled")
            assertTrue(sftpEnvironment.hasFile("oms.test", 22, "/incoming/products-2.json"), "the unarchived file stays in place")
            assertFalse(sftpEnvironment.readFile("shopify.test", 22, "/incoming/products-1.json") != null, "file1 was archived first")
        } finally {
            ec.message.clearErrors()
        }
    }

    /** OC119 (DAR-OPS-029 S07b). A result that cannot be uploaded says so in Darpan's alerts room; the run still ran. */
    @Test
    void aFailedResultUploadPostsOneAlertLineAndTheRunStillReadsComplete() {
        sftpEnvironment.putFile("shopify.test", 22, "/incoming/products-1.json", readFixtureText("data/test/test-products-1.json"), 2000L)
        sftpEnvironment.putFile("oms.test", 22, "/incoming/products-2.json", readFixtureText("data/test/test-products-2.json"), 1000L)
        sftpEnvironment.uploadFailsOn << "shopify.test"
        List<String> alerts = []
        DarpanSettings.resetForTests()
        DarpanSettings.rowLoader = { -> [(ErrorChatSupport.WEBHOOK_SETTING): [settingValue: "https://chat.googleapis.com/v1/spaces/ALERTS/messages"]] as Map<String, Map> }
        ErrorChatSupport.postHook = { String url, Map payload -> alerts << (payload.text as String); return [ok: true, statusCode: 200] }
        try {
            Map<String, Object> result = pollProducts("smoke-upload")
            assertFalse(ec.message.hasError(), ec.message.errorsString)
            assertTrue(result.dataAvailable as Boolean, "the reconciliation ran")
            assertNotNull(result.diffFileName)
            assertEquals(1, alerts.size(), "one alerts-room line: ${alerts}")
            assertTrue(alerts[0].contains(result.diffFileName as String) && alerts[0].contains("shopify.test"), alerts[0])
            assertFalse(sftpEnvironment.hasFile("shopify.test", 22, "/incoming/${result.diffFileName}"))
        } finally {
            DarpanSettings.resetForTests()
            ErrorChatSupport.resetForTests()
        }
    }

    private Map<String, Object> pollProducts(String folder) {
        return ec.service.sync().name("reconciliation.ReconciliationAutomationServices.poll#SftpAndReconcile")
                .parameters([ruleSetId: "DARPAN_TEST_PRODUCT_COMPARE_RS", file1SftpServerId: "SHOPIFY_TEST_SFTP", file2SftpServerId: "OMS_TEST_SFTP",
                             file1RemotePath: "/incoming", file2RemotePath: "/incoming",
                             stageLocation: "runtime://tmp/reconciliation/automation/input/${folder}".toString(),
                             outputLocation: "runtime://tmp/reconciliation/automation/output/${folder}".toString(),
                             sparkAppName: "SftpAutomationServiceSmokeTests"])
                .disableAuthz().call() as Map<String, Object>
    }

    /** DAR-BE-082: the first successful poll saves each server's key (trust on first use). */
    @Test
    void theFirstPollSavesEachServersKey() {
        pinnedKeys(null)
        runProductPoll()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(["SHA256:fake-shopify.test-22", "SHA256:fake-oms.test-22"], ["SHOPIFY_TEST_SFTP", "OMS_TEST_SFTP"].collect { serverRow(it).hostKeyFingerprint })
        assertNotNull(serverRow("SHOPIFY_TEST_SFTP").hostKeyPinnedDate)
    }

    /** DAR-BE-082: a server presenting another key than the saved one gets nothing, and the run says why. */
    @Test
    void aServerPresentingAnotherKeyIsRefused() {
        pinnedKeys("SHA256:the-old-server")
        runProductPoll()
        assertTrue(ec.message.errors.any { it.contains("presented a different key") && it.contains("reset its saved key") }, ec.message.errorsString)
        assertEquals("SHA256:the-old-server", serverRow("SHOPIFY_TEST_SFTP").hostKeyFingerprint, "the saved key is not replaced")
        ec.message.clearErrors()
        pinnedKeys(null)
    }

    /** Review of DAR-BE-082: a second connection in the same run, holding the server row read before the key was saved,
     *  must still be held to the saved key (it used to trust on first use again). */
    @Test
    void aLaterConnectionInTheSameRunIsHeldToTheKeyJustSaved() {
        pinnedKeys(null)
        def staleServer = serverRow("SHOPIFY_TEST_SFTP")      // read before the first connection saves the key
        def first = new FakeSftpClient("shopify.test", "u", 22, sftpEnvironment)
        SftpAutomationSupport.connectPinned(ec, first, staleServer)
        assertEquals("SHA256:fake-shopify.test-22", serverRow("SHOPIFY_TEST_SFTP").hostKeyFingerprint)

        def swapped = new FakeSftpClient("evil.test", "u", 22, sftpEnvironment)   // presents another key
        IllegalStateException refused = assertThrows(IllegalStateException) { SftpAutomationSupport.connectPinned(ec, swapped, staleServer) }
        assertTrue(refused.message.contains("presented a different key"), refused.message)
        pinnedKeys(null)
    }

    /** Review of DAR-BE-082: when another run saved a key between this run's read and its save, the two must agree. */
    @Test
    void aKeySavedMeanwhileByAnotherRunMustMatch() {
        pinnedKeys(null)
        def client = new FakeSftpClient("shopify.test", "u", 22, sftpEnvironment) {
            @Override void connect() {
                super.connect()
                pinnedKeys("SHA256:saved-by-another-run")   // another run pins a different key while this one connects
            }
        }
        IllegalStateException refused = assertThrows(IllegalStateException) { SftpAutomationSupport.connectPinned(ec, client, serverRow("SHOPIFY_TEST_SFTP")) }
        assertTrue(refused.message.contains("presented a different key"), refused.message)
        assertEquals("SHA256:saved-by-another-run", serverRow("SHOPIFY_TEST_SFTP").hostKeyFingerprint, "the first saved key stands")
        pinnedKeys(null)
    }

    private void pinnedKeys(String fingerprint) {
        boolean was = ec.artifactExecution.disableAuthz()
        try {
            ["SHOPIFY_TEST_SFTP", "OMS_TEST_SFTP"].each {
                ec.entity.find("darpan.reconciliation.SftpServer").condition("sftpServerId", it).useCache(false).one()
                        .setAll([hostKeyFingerprint: fingerprint, hostKeyPinnedDate: null]).update()
            }
        } finally { if (!was) ec.artifactExecution.enableAuthz() }
    }

    private def serverRow(String id) {
        boolean was = ec.artifactExecution.disableAuthz()
        try { return ec.entity.find("darpan.reconciliation.SftpServer").condition("sftpServerId", id).useCache(false).one() }
        finally { if (!was) ec.artifactExecution.enableAuthz() }
    }

    private void runProductPoll() {
        sftpEnvironment.putFile("shopify.test", 22, "/incoming/products-1.json", readFixtureText("data/test/test-products-1.json"), 2000L)
        sftpEnvironment.putFile("oms.test", 22, "/incoming/products-2.json", readFixtureText("data/test/test-products-2.json"), 1000L)
        ec.service.sync().name("reconciliation.ReconciliationAutomationServices.poll#SftpAndReconcile")
                .parameters([ruleSetId: "DARPAN_TEST_PRODUCT_COMPARE_RS", file1SftpServerId: "SHOPIFY_TEST_SFTP", file2SftpServerId: "OMS_TEST_SFTP",
                             file1RemotePath: "/incoming", file2RemotePath: "/incoming",
                             stageLocation: "runtime://tmp/reconciliation/automation/input/smoke-pin",
                             outputLocation: "runtime://tmp/reconciliation/automation/output/smoke-pin",
                             sparkAppName: "SftpAutomationServiceSmokeTests"])
                .disableAuthz().call()
    }

    @Test
    void sftpAutomationRetainsMappingBridgeForExistingJobs() {
        List<Map<String, Object>> companyMemberships = ec.entity.find("moqui.security.UserGroupAndMember")
                .condition("userId", "TEST_CUSTOMER_USER")
                .disableAuthz()
                .list()
                .collect { it as Map<String, Object> }
        assertEquals("TEST_CUSTOMER_USER", ec.user.userId)
        assertEquals("KREWE", ec.user.getPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY))
        assertTrue(!companyMemberships.isEmpty(), companyMemberships.toString())
        assertTrue(companyMemberships.any { Map<String, Object> row ->
            row.userGroupId == "KREWE" && row.groupTypeEnumId == TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID
        }, companyMemberships.toString())
        assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        assertEquals("KREWE", ec.entity.find("darpan.reconciliation.JsonSchema")
                .condition("jsonSchemaId", "TestOmsOrderSchema")
                .disableAuthz()
                .one()
                .companyUserGroupId)
        assertEquals("KREWE", ec.entity.find("darpan.reconciliation.JsonSchema")
                .condition("jsonSchemaId", "TestShopifyOrderSchema")
                .disableAuthz()
                .one()
                .companyUserGroupId)

        sftpEnvironment.putFile("shopify.test", 22, "/incoming/orders-1.csv",
                "order_id\nA100\nA200\nA300\n", 2000L)
        sftpEnvironment.putFile("oms.test", 22, "/incoming/orders-2.csv",
                "order_id\nA200\nA300\nA400\n", 1000L)

        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationAutomationServices.poll#SftpAndReconcile")
                .parameters([
                        reconciliationMappingId: "OrderIdSchemaMap",
                        file1SystemEnumId      : "SHOPIFY",
                        file2SystemEnumId      : "OMS",
                        file1SftpServerId      : "SHOPIFY_TEST_SFTP",
                        file2SftpServerId      : "OMS_TEST_SFTP",
                        file1RemotePath        : "/incoming",
                        file2RemotePath        : "/incoming",
                        stageLocation          : "runtime://tmp/reconciliation/automation/input/smoke-mapping",
                        outputLocation         : "runtime://tmp/reconciliation/automation/output/smoke-mapping",
                        sparkMaster            : "local[1]",
                        sparkAppName           : "SftpAutomationServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertTrue(result.dataAvailable as Boolean)
        assertEquals("CSV", result.reconciliationType)
        assertEquals(2L, result.differenceCount)
        assertEquals(1L, result.onlyInFile1Count)
        assertEquals(1L, result.onlyInFile2Count)
        assertTrue(((List) result.validationErrors).isEmpty())
        assertTrue(((List) result.processingWarnings).isEmpty())
        assertNotNull(result.diffLocation)
        assertNotNull(result.diffFileName)

        Map<String, Object> diffDocument = parseOutputFile(result.diffLocation as String)
        assertEquals("OrderIdSchemaMap", diffDocument.metadata.reconciliationMappingId)
        assertEquals("CSV", diffDocument.metadata.reconciliation)
        assertEquals(2, diffDocument.summary.totalDifferences)
        assertEquals(1, diffDocument.summary.onlyInFile1Count)
        assertEquals(1, diffDocument.summary.onlyInFile2Count)

        List<Map<String, Object>> differences = ((List) diffDocument.differences).collect { it as Map<String, Object> }
        assertEquals(2, differences.size())
        assertTrue(differences.any { Map<String, Object> row -> row.id == "A100" })
        assertTrue(differences.any { Map<String, Object> row -> row.id == "A400" })

        assertTrue(sftpEnvironment.hasFile("shopify.test", 22, "/incoming/archive/orders-1.csv"))
        assertTrue(sftpEnvironment.hasFile("oms.test", 22, "/incoming/archive/orders-2.csv"))
        assertTrue(sftpEnvironment.hasFile("shopify.test", 22, "/incoming/${result.diffFileName}"))
    }

    @Test
    void tenantScopedAutomationRejectsCrossTenantSftpServer() {
        def server = findSftpServer("GORJANA_TEST_SFTP")

        IllegalArgumentException error = assertThrows(IllegalArgumentException) {
            SftpAutomationSupport.requireSftpServerAccess(ec, server, [runTenantUserGroupId: "KREWE"], "file1")
        }

        assertTrue(error.message.contains("GORJANA_TEST_SFTP"), error.message)
        assertTrue(error.message.contains("not available to tenant KREWE"), error.message)
    }

    @Test
    void tenantScopedAutomationRejectsAdminSftpServer() {
        def server = findSftpServer("ADMIN_TEST_SFTP")

        IllegalArgumentException error = assertThrows(IllegalArgumentException) {
            SftpAutomationSupport.requireSftpServerAccess(ec, server, [runTenantUserGroupId: "KREWE"], "file1")
        }

        assertTrue(error.message.contains("Admin SFTP Server ADMIN_TEST_SFTP"), error.message)
        assertTrue(error.message.contains("not available to tenant-scoped automation"), error.message)
    }

    @Test
    void tenantScopedAutomationAllowsTenantGroupSftpServer() {
        def server = findSftpServer("SHARED_TEST_SFTP")

        SftpAutomationSupport.requireSftpServerAccess(ec, server, [runTenantUserGroupId: "KREWE"], "file1")

        assertFalse(ec.message.hasError(), ec.message.errorsString)
    }

    private Object findSftpServer(String sftpServerId) {
        return ec.entity.find("darpan.reconciliation.SftpServer")
                .condition("sftpServerId", sftpServerId)
                .disableAuthz()
                .useCache(false)
                .one()
    }

    private String readFixtureText(String relativePath) {
        return Files.readString(backendRoot.resolve("runtime/component/darpan").resolve(relativePath))
    }

    private static Map<String, Object> parseOutputFile(String diffLocation) {
        File outputFile = new File(diffLocation)
        assertTrue(outputFile.exists())
        return (Map<String, Object>) JSON_SLURPER.parseText(outputFile.getText("UTF-8"))
    }

    private static final class FakeSftpEnvironment {
        String hostKey(String host, int port) { return "SHA256:fake-${host}-${port}".toString() }
        /** Hosts whose archive folder refuses writes (rename into it and put into it both fail). */
        Set<String> archiveFailsOn = [] as Set<String>
        /** Hosts that refuse any write outside the archive folder (the result upload). */
        Set<String> uploadFailsOn = [] as Set<String>

        private final Map<String, Map<String, FakeSftpFile>> filesByServer = [:].withDefault { [:] }

        void putFile(String host, int port, String path, String text, long lastModified) {
            filesByServer[serverKey(host, port)][normalizePath(path)] = new FakeSftpFile(
                    bytes: text.getBytes(StandardCharsets.UTF_8),
                    lastModified: lastModified
            )
        }

        boolean hasFile(String host, int port, String path) {
            return filesByServer[serverKey(host, port)].containsKey(normalizePath(path))
        }

        String readFile(String host, int port, String path) {
            FakeSftpFile file = filesByServer[serverKey(host, port)][normalizePath(path)]
            return file == null ? null : new String(file.bytes, StandardCharsets.UTF_8)
        }

        List<Map<String, Object>> list(String host, int port, String basePath) {
            String normalizedBasePath = normalizePath(basePath)
            String prefix = normalizedBasePath == "/" ? "/" : normalizedBasePath + "/"
            Map<String, FakeSftpFile> serverFiles = filesByServer[serverKey(host, port)]
            Map<String, Map<String, Object>> entriesByPath = [:]

            serverFiles.each { String path, FakeSftpFile file ->
                if (!path.startsWith(prefix)) return
                String remainder = path.substring(prefix.length())
                if (!remainder) return
                String firstSegment = remainder.tokenize("/")[0]
                String childPath = normalizedBasePath == "/" ? "/${firstSegment}" : "${normalizedBasePath}/${firstSegment}"
                if (remainder.contains("/")) {
                    entriesByPath[childPath] = [name: firstSegment, path: childPath, isFile: false, isDir: true, isDirectory: true, lastModified: 0L]
                } else {
                    entriesByPath[childPath] = [name: firstSegment, path: childPath, isFile: true, isDir: false, isDirectory: false, lastModified: file.lastModified]
                }
            }

            return entriesByPath.values() as List<Map<String, Object>>
        }

        InputStream openStream(String host, int port, String path) {
            FakeSftpFile file = filesByServer[serverKey(host, port)][normalizePath(path)]
            if (file == null) throw new FileNotFoundException(path)
            return new ByteArrayInputStream(file.bytes)
        }

        void rename(String host, int port, String fromPath, String toPath) {
            if (host in archiveFailsOn && toPath.contains("/archive/")) throw new IOException("permission denied: ${toPath}")
            Map<String, FakeSftpFile> serverFiles = filesByServer[serverKey(host, port)]
            FakeSftpFile file = serverFiles.remove(normalizePath(fromPath))
            if (file == null) throw new FileNotFoundException(fromPath)
            serverFiles[normalizePath(toPath)] = file
        }

        void put(String host, int port, String remoteDir, String fileName, InputStream inputStream) {
            boolean archive = remoteDir.endsWith("/archive") || remoteDir.contains("/archive/")
            if (archive && host in archiveFailsOn) throw new IOException("permission denied: ${remoteDir}")
            if (!archive && host in uploadFailsOn) throw new IOException("permission denied: ${remoteDir}")
            byte[] bytes = inputStream.bytes
            String normalizedDir = normalizePath(remoteDir)
            String targetPath = normalizedDir == "/" ? "/${fileName}" : "${normalizedDir}/${fileName}"
            filesByServer[serverKey(host, port)][targetPath] = new FakeSftpFile(
                    bytes: bytes,
                    lastModified: System.currentTimeMillis()
            )
        }

        void rm(String host, int port, String path) {
            filesByServer[serverKey(host, port)].remove(normalizePath(path))
        }

        void mkdirs(String host, int port, String path) {
            filesByServer[serverKey(host, port)]
        }

        private static String serverKey(String host, int port) {
            return "${host}:${port}"
        }

        private static String normalizePath(String path) {
            String cleaned = path?.trim()
            if (!cleaned) return "/"
            cleaned = cleaned.replaceAll(/\\+/, "/")
            cleaned = cleaned.replaceAll(/\/+$/, "")
            if (!cleaned) return "/"
            if (!cleaned.startsWith("/")) cleaned = "/" + cleaned
            return cleaned
        }
    }

    private static class FakeSftpClient {
        private final String host
        private final int port
        private final FakeSftpEnvironment environment

        FakeSftpClient(String host, String user, int port, FakeSftpEnvironment environment) {
            this.host = host
            this.port = port
            this.environment = environment
        }

        FakeSftpClient password(String password) { return this }

        FakeSftpClient privateKey(String privateKey) { return this }

        FakeSftpClient preserveAttributes(boolean preserveAttributes) { return this }

        // DAR-BE-082: the fake server has a key; a saved key that differs is refused before anything is sent.
        private String expectedHostKey
        String seenHostKey
        FakeSftpClient expectedHostKey(String fingerprint) { expectedHostKey = fingerprint ?: null; return this }

        void connect() {
            seenHostKey = environment.hostKey(host, port)
            if (expectedHostKey && expectedHostKey != seenHostKey) {
                throw new IllegalStateException(DarpanSftpClient.mismatchMessage(host, port, expectedHostKey, seenHostKey))
            }
        }

        List<Map<String, Object>> ls(String basePath) {
            return environment.list(host, port, basePath)
        }

        InputStream openStream(String path) {
            return environment.openStream(host, port, path)
        }

        void mkdirs(String path) {
            environment.mkdirs(host, port, path)
        }

        void rename(String fromPath, String toPath) {
            environment.rename(host, port, fromPath, toPath)
        }

        void put(String remoteDir, String fileName, InputStream inputStream) {
            environment.put(host, port, remoteDir, fileName, inputStream)
        }

        void rm(String path) {
            environment.rm(host, port, path)
        }

        void close() { }
    }

    private static final class FakeSftpFile {
        byte[] bytes
        long lastModified
    }
}
