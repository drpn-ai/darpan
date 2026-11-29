import darpan.common.DarpanEntityConstants
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.TenantScopedFinder
import darpan.facade.reconciliation.ReconciliationOutputSupport
import darpan.reconciliation.core.ReconciliationServices
import org.slf4j.LoggerFactory

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

import static darpan.common.ValueSupport.normalize

def logger = LoggerFactory.getLogger("darpan.reconciliation.generic.GenericReconciliation")

// Audit M5.4 — reconciliation file uploads (JSON/CSV/JSONL) were size-unbounded; a multi-GB upload
// would fill the runtime data-manager volume. Cap defensively. Schema files / order extracts are
// well under 500 MB in normal operation. Override via the darpan.upload.reconciliation.maxBytes
// resource property if a tenant legitimately needs more.
def __MAX_UPLOAD_BYTES_DEFAULT = 500L * 1024L * 1024L
def __maxUploadBytesProp = ec?.resource?.properties?.get("darpan.upload.reconciliation.maxBytes")?.toString()?.trim()
def maxUploadBytes = (__maxUploadBytesProp && __maxUploadBytesProp.isLong()) ?
        Long.parseLong(__maxUploadBytesProp) : __MAX_UPLOAD_BYTES_DEFAULT

def saveFileItem = { fileItem, targetRef ->
    // A size that cannot be read is an error, never a skipped cap (DAR-OPS-029 S02).
    long incomingSize = (fileItem.getSize() ?: 0L) as long
    if (incomingSize > maxUploadBytes) {
        throw new IllegalArgumentException("Uploaded reconciliation file exceeds the ${maxUploadBytes >> 20} MB limit.")
    }
    File targetFile = targetRef.getFile()
    if (targetFile != null) {
        try {
            fileItem.write(targetFile)
            return
        } catch (Exception e) {
            logger.warn("Failed to write directly to file, fallback to stream: ${e.message}")
        }
    }
    targetRef.putStream(fileItem.getInputStream())
}
def saveTextPayload = { String payload, targetRef ->
    byte[] bytes = (payload ?: "").getBytes(StandardCharsets.UTF_8)
    // Security (HIGH gap 4): file1Text/file2Text are caller-supplied strings already materialized in the
    // heap. Enforce the same byte cap as saveFileItem so a multi-GB payload cannot OOM the shared JVM or
    // fill the data-manager volume. Normal text/CSV/JSON payloads are far under the 500 MB default.
    if (bytes.length > maxUploadBytes) {
        throw new IllegalArgumentException("Reconciliation text payload exceeds the ${maxUploadBytes >> 20} MB limit.")
    }
    File targetFile = targetRef.getFile()
    if (targetFile != null) {
        targetFile.parentFile?.mkdirs()
        targetFile.withOutputStream { outputStream ->
            outputStream.write(bytes)
        }
        return
    }
    targetRef.putStream(new ByteArrayInputStream(bytes))
}
def resolveMappingName = { String mappingId ->
    String normalized = normalize(mappingId)
    if (!normalized) return null
    // Directly-owned: gate via findTenantScopedByIdQuiet (null on denial, no ec.message error).
    def mapping = TenantScopedFinder.findTenantScopedByIdQuiet(
            ec, DarpanEntityConstants.RECONCILIATION_MAPPING, "reconciliationMappingId", normalized)
    return normalize(mapping?.mappingName)
}
// DAR-OPS-029 S99-046: the run-result writer is ReconciliationOutputSupport's, shared with runSavedRunDiff; a foreign or
// missing pre-created id fails closed (P0 #4), and every call here states its status.
def persistRunResult = { Map<String, Object> fields -> ReconciliationOutputSupport.persistRunResult(ec, fields) }

String providedFile1Name = normalize(file1Name)
String providedFile2Name = normalize(file2Name)
String file1TextValue = file1Text?.toString()
String file2TextValue = file2Text?.toString()
String mappingIdValue = normalize(reconciliationMappingId)
String requestedRunResultId = normalize(reconciliationRunResultId)
String requestedFile1SystemEnumId = normalize(file1SystemEnumId)
String requestedFile2SystemEnumId = normalize(file2SystemEnumId)

if (!file1 && !file1TextValue) {
    throw new IllegalArgumentException("Either file1 or file1Text is required")
}
if (!file2 && !file2TextValue) {
    throw new IllegalArgumentException("Either file2 or file2Text is required")
}
// DAR-BE-400b: the rule-set mode is gone (a rule-set run of uploads takes runSavedRunDiff's staged pipeline); only the
// legacy mapping bridge is left here, and DAR-BE-421 retires it.
if (!mappingIdValue) {
    throw new IllegalArgumentException("reconciliationMappingId is required")
}
if (!requestedFile1SystemEnumId || !requestedFile2SystemEnumId) {
    throw new IllegalArgumentException("file1SystemEnumId and file2SystemEnumId are required when using reconciliationMappingId")
}

String runIdValue = mappingIdValue
String runToken = DataManagerSupport.safeToken(runIdValue, "run")
String timestamp = DataManagerSupport.formatRunTimestamp(ec)
String runArtifactLocation = DataManagerSupport.resolveReconciliationRunLocation(ec, runToken, timestamp)
File runArtifactDir = DataManagerSupport.resolveDirectoryFile(ec, runArtifactLocation, true)
if (runArtifactDir == null) {
    throw new IllegalStateException("Unable to resolve reconciliation run data-manager directory: ${runArtifactLocation}")
}

String file1SafeName = (providedFile1Name ?: file1?.getName())?.replaceAll("[^A-Za-z0-9._-]", "_") ?: "file1"
String file2SafeName = (providedFile2Name ?: file2?.getName())?.replaceAll("[^A-Za-z0-9._-]", "_") ?: "file2"
String resultFileName = DataManagerSupport.runArtifactFileName(runToken, "result", "result.json")

def file1Ref = ec.resource.getLocationReference(DataManagerSupport.childLocation(runArtifactLocation,
        DataManagerSupport.runArtifactFileName(runToken, "file1", file1SafeName)))
def file2Ref = ec.resource.getLocationReference(DataManagerSupport.childLocation(runArtifactLocation,
        DataManagerSupport.runArtifactFileName(runToken, "file2", file2SafeName)))
if (file1Ref == null || file2Ref == null) {
    throw new IllegalStateException("Unable to resolve reconciliation input artifact files under ${runArtifactLocation}")
}

if (file1) saveFileItem(file1, file1Ref)
else saveTextPayload(file1TextValue, file1Ref)

if (file2) saveFileItem(file2, file2Ref)
else saveTextPayload(file2TextValue, file2Ref)

String file1Location = file1Ref.getFile()?.getAbsolutePath() ?: file1Ref.getLocation()
String file2Location = file2Ref.getFile()?.getAbsolutePath() ?: file2Ref.getLocation()
String file1DataManagerPath = DataManagerSupport.relativeDataManagerPath(ec, file1Ref.getFile())
String file2DataManagerPath = DataManagerSupport.relativeDataManagerPath(ec, file2Ref.getFile())
String outputLocationValue = runArtifactLocation
// Security (HIGH gaps 3,5): IGNORE any caller-supplied sparkMaster. Resolving it server-side only
// prevents an authenticated API caller (Postman) from redirecting the tenant's Spark job — and the
// staged file1/file2 financial data — to an attacker-controlled cluster. Operators set spark.master
// via the server property; the PWA never sends this field, so no legitimate input is rejected.
String sparkMasterToUse = (ec.resource.properties["spark.master"] ?: "local[*]")
String sparkAppNameToUse = sparkAppName ?: "GenericReconciliation"
String mappingNameValue = resolveMappingName(mappingIdValue)
String system1Label = ReconciliationServices.resolveEnumLabel(ec, requestedFile1SystemEnumId, requestedFile1SystemEnumId)
String system2Label = ReconciliationServices.resolveEnumLabel(ec, requestedFile2SystemEnumId, requestedFile2SystemEnumId)
String activeMappingRunResultId = persistRunResult([
        reconciliationRunResultId: requestedRunResultId,
        savedRunId               : mappingIdValue,
        savedRunType             : "mapping",
        reconciliationMappingId  : mappingIdValue,
        file1Name                : file1SafeName,
        file1DataManagerPath     : file1DataManagerPath,
        file2Name                : file2SafeName,
        file2DataManagerPath     : file2DataManagerPath,
        statusEnumId             : ReconciliationOutputSupport.STATUS_RUNNING,
        createdDate              : ec.user.nowTimestamp,
        startedDate              : ec.user.nowTimestamp,
])

try {
    Map reconcileResult = ec.service.sync()
            .name("reconciliation.ReconciliationCoreServices.reconcile#FilesByMapping")
            .parameters([
                    reconciliationMappingId: mappingIdValue,
                    file1Location          : file1Location,
                    file2Location          : file2Location,
                    file1Name              : file1SafeName,
                    file2Name              : file2SafeName,
                    file1SystemEnumId      : requestedFile1SystemEnumId,
                    file2SystemEnumId      : requestedFile2SystemEnumId,
                    file1Label             : system1Label,
                    file2Label             : system2Label,
                    hasHeader              : hasHeader,
                    outputLocation         : outputLocationValue,
                    outputFileName         : resultFileName,
                    sparkMaster            : sparkMasterToUse,
                    sparkAppName           : sparkAppNameToUse
            ])
            .call()

    file1Type = reconcileResult.file1Type
    file2Type = reconcileResult.file2Type
    reconciliationType = reconcileResult.reconciliationType
    diffLocation = reconcileResult.diffLocation
    diffFileName = diffLocation ? (DataManagerSupport.relativeDataManagerPath(ec, new File(diffLocation as String)) ?: reconcileResult.diffFileName) : reconcileResult.diffFileName
    differenceCount = reconcileResult.differenceCount
    onlyInFile1Count = reconcileResult.onlyInFile1Count
    onlyInFile2Count = reconcileResult.onlyInFile2Count
    validationErrors = reconcileResult.validationErrors ?: []
    processingWarnings = reconcileResult.processingWarnings ?: []
    reconciliationRunResultId = persistRunResult([
            reconciliationRunResultId: activeMappingRunResultId,
            savedRunId               : mappingIdValue,
            savedRunType             : "mapping",
            reconciliationMappingId  : mappingIdValue,
            file1Name                : file1SafeName,
            file1DataManagerPath     : file1DataManagerPath,
            file2Name                : file2SafeName,
            file2DataManagerPath     : file2DataManagerPath,
            resultDataManagerPath    : diffFileName,
            statusEnumId             : ReconciliationOutputSupport.STATUS_SUCCEEDED,
            completedDate            : ec.user.nowTimestamp,
            reconciliationType       : reconciliationType,
            differenceCount          : differenceCount,
            onlyInFile1Count         : onlyInFile1Count,
            onlyInFile2Count         : onlyInFile2Count,
    ])
} catch (Throwable t) {
    if (activeMappingRunResultId) {
        persistRunResult([
                reconciliationRunResultId: activeMappingRunResultId,
                statusEnumId             : ReconciliationOutputSupport.STATUS_FAILED,
                completedDate            : ec.user.nowTimestamp,
        ])
    }
    throw t
}

logger.info("Generic reconciliation complete via mapping bridge: mapping={} diff={} differences={}",
        mappingIdValue, diffFileName, differenceCount)
