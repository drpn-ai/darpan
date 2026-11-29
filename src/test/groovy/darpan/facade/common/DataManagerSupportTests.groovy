package darpan.facade.common

import org.junit.jupiter.api.Test

import java.nio.file.Files

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

class DataManagerSupportTests {

    private static def ecReturningFile(File targetFile) {
        return new Expando(resource: new Expando(
                getLocationReference: { String location -> new Expando(getFile: { -> targetFile }) }))
    }

    @Test
    void writeTextCreatesMissingParentDirectoriesAndWrites() {
        File tempRoot = Files.createTempDirectory("dm-support-test").toFile()
        try {
            File target = new File(tempRoot, "reconciliation-runs/RunId/20260702-000000000/file1-api/RunId_file1.jsonl")
            DataManagerSupport.writeText(ecReturningFile(target), "runtime://datamanager/ignored", "line1")
            assertEquals("line1", target.text)
        } finally {
            tempRoot.deleteDir()
        }
    }

    @Test
    void writeTextSurfacesRealCauseWhenParentDirectoryCannotBeCreated() {
        File tempRoot = Files.createTempDirectory("dm-support-test").toFile()
        try {
            File blocker = new File(tempRoot, "file1-api")
            blocker.text = "occupies the directory path segment"
            File target = new File(blocker, "RunId_file1.jsonl")
            IllegalStateException thrown = assertThrows(IllegalStateException, {
                DataManagerSupport.writeText(ecReturningFile(target), "runtime://datamanager/ignored", "line1")
            })
            assertTrue(thrown.message.contains(blocker.absolutePath),
                    "expected failing directory path in message but got: ${thrown.message}")
            assertTrue(thrown.cause instanceof IOException,
                    "expected underlying IOException as cause but got: ${thrown.cause}")
        } finally {
            tempRoot.deleteDir()
        }
    }

    @Test
    void moveIntoLocationMovesWorkFileIntoFileBackedTargetWithoutRereading() {
        File tempRoot = Files.createTempDirectory("dm-support-test").toFile()
        try {
            File workFile = new File(tempRoot, "extract.partial")
            workFile.text = '{"records":[],"metadata":{}}'
            File target = new File(tempRoot, "reconciliation-runs/RunId/20260725-000000000/oms-orders.json")

            DataManagerSupport.moveIntoLocation(ecReturningFile(target), workFile, "runtime://datamanager/ignored")

            assertEquals('{"records":[],"metadata":{}}', target.text)
            assertTrue(!workFile.exists(), "work file must be gone after the move")
        } finally {
            tempRoot.deleteDir()
        }
    }

    @Test
    void moveIntoLocationStreamsToPutStreamForNonFileTargetsAndDeletesWorkFile() {
        File tempRoot = Files.createTempDirectory("dm-support-test").toFile()
        try {
            File workFile = new File(tempRoot, "extract.partial")
            workFile.text = "streamed-content"
            String received = null
            def ec = new Expando(resource: new Expando(
                    getLocationReference: { String location ->
                        new Expando(getFile: { -> null }, putStream: { InputStream stream -> received = stream.text })
                    }))

            DataManagerSupport.moveIntoLocation(ec, workFile, "s3://bucket/oms-orders.json")

            assertEquals("streamed-content", received)
            assertTrue(!workFile.exists(), "work file must be deleted after streaming")
        } finally {
            tempRoot.deleteDir()
        }
    }

    @Test
    void resolveDirectoryFileFailsLoudlyWhenCreationIsBlocked() {
        File tempRoot = Files.createTempDirectory("dm-support-test").toFile()
        try {
            File blocker = new File(tempRoot, "datamanager")
            blocker.text = "occupies the directory path segment"
            def ec = new Expando(
                    resource: new Expando(getLocationReference: { String location -> null }),
                    factory: new Expando(getRuntimePath: { -> tempRoot.absolutePath }))
            IllegalStateException thrown = assertThrows(IllegalStateException, {
                DataManagerSupport.resolveDirectoryFile(ec, "runtime://datamanager/reconciliation-runs/RunId", true)
            })
            assertTrue(thrown.message.contains("datamanager"),
                    "expected failing directory path in message but got: ${thrown.message}")
        } finally {
            tempRoot.deleteDir()
        }
    }

    @Test
    void dataManagerLocationDefaultsToRuntimeDataManager() {
        def ec = new Expando(resource: new Expando(properties: [:]))

        assertEquals("runtime://datamanager", DataManagerSupport.resolveDataManagerLocation(ec))
    }

    @Test
    void runArtifactNamesUseRunIdAndOriginalExtension() {
        assertEquals("Order_Id_Run_file1.csv",
                DataManagerSupport.runArtifactFileName("Order Id Run", "file1", "orders.csv"))
        assertEquals("Order_Id_Run_result.json",
                DataManagerSupport.runArtifactFileName("Order Id Run", "result", "result.json"))
    }

    @Test
    void schemaFileNamesStayInsideDataManagerSchemaFolder() {
        assertEquals("Order_Payload.json", DataManagerSupport.schemaFileName("Order Payload"))
        assertEquals("orders.schema.json", DataManagerSupport.schemaFileName("orders.schema.json"))
    }

    @Test
    void relativePathsRejectTraversalAndAbsoluteLocations() {
        assertEquals("reconciliation-runs/OrderId/20260428-120000000/OrderId_result.json",
                DataManagerSupport.normalizeRelativePath("reconciliation-runs/OrderId/20260428-120000000/OrderId_result.json"))
        assertNull(DataManagerSupport.normalizeRelativePath("../OrderId_result.json"))
        assertNull(DataManagerSupport.normalizeRelativePath("/tmp/OrderId_result.json"))
        assertNull(DataManagerSupport.normalizeRelativePath("runtime://datamanager/reconciliation-runs/OrderId_result.json"))
    }

    /**
     * DAR-BE-409: every shape a landed-path stamp may hold in an existing row (relative, a location under the data manager by
     * either spelling, the legacy /datamanager/ prefix, an absolute path under the root) reads as the one stamp, the
     * data-manager relative path, and resolves to its file. Anything outside the data manager reads as no stamp.
     */
    @Test
    void everyOldStampShapeReadsAsOneRelativePathAndItsFile() {
        File root = Files.createTempDirectory("dm-stamp").toFile()
        try {
            String dm = "runtime://datamanager"
            String rel = "reconciliation-runs/101793/20261027-152223914/oms.json"
            File file = new File(root, rel)
            file.parentFile.mkdirs()
            file.text = "[]"
            [rel, "runtime://datamanager/${rel}", "runtime://data-manager/${rel}", "/datamanager/${rel}", "/data-manager/${rel}",
             file.absolutePath, file.canonicalPath].collect { it.toString() }.each { String stamped ->
                assertEquals(rel, DataManagerSupport.relativeStamp(stamped, dm, { root }), stamped)
                Map landed = DataManagerSupport.landedFile(stamped, dm, root)
                assertEquals([rel, "${dm}/${rel}".toString(), file.canonicalFile],
                        [landed?.dataManagerPath, landed?.fileLocation, (landed?.file as File)?.canonicalFile], stamped)
            }
            // a configured data manager location reads too
            assertEquals(rel, DataManagerSupport.relativeStamp("dbresource://dm/${rel}".toString(), "dbresource://dm", { root }))
            ["../outside.json", "runtime://elsewhere/x.json", "component://darpan/x.json", "/etc/passwd", " ", null,
             new File(root.parentFile, "beside-the-root.json").absolutePath, "${rel}/../../../../escape.json".toString()].each { Object stamped ->
                assertNull(DataManagerSupport.relativeStamp(stamped, dm, { root }), String.valueOf(stamped))
                assertNull(DataManagerSupport.landedFile(stamped, dm, root), String.valueOf(stamped))
            }
        } finally {
            root.deleteDir()
        }
    }

    /** DAR-BE-409: only an absolute path needs the data manager's root on disk; the other shapes read without it. */
    @Test
    void aStampReadsTheRootOnlyForAnAbsolutePath() {
        assertEquals("a/b.json", DataManagerSupport.relativeStamp("runtime://datamanager/a/b.json", "runtime://datamanager",
                { throw new AssertionError("the root was read") }))
        assertEquals("a/b.json", DataManagerSupport.relativeStamp("a/b.json", "runtime://datamanager", { throw new AssertionError("the root was read") }))
        assertNull(DataManagerSupport.relativeStamp("/srv/a/b.json", "runtime://datamanager", { null }))
        assertNull(DataManagerSupport.landedFile("a/b.json", "runtime://datamanager", null))
    }

    /**
     * DAR-BE-409: a file outside the data-manager root has no relative path. Its bare name used to be stamped, and a reader
     * then opened datamanager/<name>, another file.
     */
    @Test
    void aFileOutsideTheDataManagerRootHasNoRelativePath() {
        File base = Files.createTempDirectory("dm-outside").toFile()
        try {
            File root = new File(base, "datamanager")
            File inside = new File(root, "reconciliation-runs/r1/a.json")
            inside.parentFile.mkdirs()
            inside.text = "{}"
            File outside = new File(base, "elsewhere/a.json")
            outside.parentFile.mkdirs()
            outside.text = "{}"
            def ec = new Expando(resource: new Expando(properties: [:],
                    getLocationReference: { String location -> new Expando(getFile: { -> location == "runtime://datamanager" ? root : null }) }))
            assertEquals("reconciliation-runs/r1/a.json", DataManagerSupport.relativeDataManagerPath(ec, inside))
            assertNull(DataManagerSupport.relativeDataManagerPath(ec, outside))
            assertEquals("reconciliation-runs/r1/a.json", DataManagerSupport.relativeStamp(ec, inside.absolutePath))
            assertNull(DataManagerSupport.relativeStamp(ec, outside.absolutePath))
            assertEquals(inside.canonicalFile, (DataManagerSupport.landedFile(ec, inside.absolutePath).file as File).canonicalFile)
        } finally {
            base.deleteDir()
        }
    }
}
