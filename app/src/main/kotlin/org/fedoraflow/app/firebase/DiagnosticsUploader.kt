package org.fedoraflow.app.firebase

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.firestore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.fedoraflow.app.BuildConfig
import org.fedoraflow.core.model.DeviceProfile
import java.io.File
import java.time.Instant

@Serializable
data class DiagnosticReport(
    val timestampIso: String,
    val timestampEpochMs: Long,
    val appVersion: String,
    val versionCode: Int,
    val failureCategory: String,
    val summary: String,
    val autoHealAttempts: Int,
    val deviceHardware: Map<String, String>,
    val activeRenderer: String,
    val scriptHashesText: String,
    val x11SocketStatus: String,
    val x11Phase: String,
    val stackTrace: String,
    val logsText: String
)

/**
 * Persists structured diagnostic snapshots locally in `filesDir/logs/diagnostics/` and uploads
 * them to Cloud Firestore collection `fedoraflow_diagnostics` using Firebase Anonymous Auth
 * whenever Firebase is configured.
 *
 * Uses bounded scalar strings (`logsText`, `scriptHashesText`) and a closed 9-key `deviceHardware`
 * map so `firebase/firestore.rules` can strictly validate every byte server-side without CEL gaps.
 */
class DiagnosticsUploader(
    private val context: Context,
    private val diagnosticsDir: File
) {
    private val json = Json { prettyPrint = false; encodeDefaults = true; ignoreUnknownKeys = true }

    val isFirebaseReady: Boolean
        get() = runCatching { FirebaseApp.getApps(context).isNotEmpty() }.getOrDefault(false)

    fun buildReport(
        failureCategory: String,
        summary: String,
        deviceProfile: DeviceProfile?,
        activeRenderer: String,
        activeScriptHashes: Map<String, String>,
        x11SocketStatus: String,
        x11Phase: String,
        autoHealAttempts: Int,
        logs: List<String>,
        throwable: Throwable? = null
    ): DiagnosticReport {
        val now = System.currentTimeMillis()
        val socRaw = deviceProfile?.soc?.model
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.orEmpty() else ""
        val hw = linkedMapOf(
            "manufacturer" to Build.MANUFACTURER.orEmpty().take(MAX_HW_MED),
            "model" to Build.MODEL.orEmpty().take(MAX_HW_MED),
            "soc" to socRaw.take(MAX_HW_MED),
            "gpuVendor" to (deviceProfile?.gpu?.vendor?.name ?: "UNKNOWN").take(MAX_HW_SHORT),
            "gpuRenderer" to deviceProfile?.gpu?.renderer.orEmpty().take(MAX_HW_RENDERER),
            "vulkanApi" to deviceProfile?.gpu?.vulkanApiVersion.orEmpty().take(MAX_HW_SHORT),
            "androidRelease" to Build.VERSION.RELEASE.orEmpty().take(MAX_HW_TINY),
            "sdkInt" to Build.VERSION.SDK_INT.toString().take(16),
            "refreshRateHz" to (deviceProfile?.display?.refreshRateHz?.toString() ?: "60").take(MAX_HW_TINY)
        )
        val normalizedPhase = x11Phase.trim().uppercase().let {
            if (it in ALLOWED_X11_PHASES) it else "STANDBY"
        }
        val scriptHashesText = activeScriptHashes.entries
            .sortedBy { it.key }
            .take(32)
            .joinToString("\n") { (k, v) -> "${k.take(64)}=${v.take(64)}" }
            .take(MAX_SCRIPT_HASHES_BYTES)

        val logsText = logs.takeLast(200)
            .joinToString("\n") { it.take(512) }
            .take(MAX_LOGS_TEXT_BYTES)

        return DiagnosticReport(
            timestampIso = Instant.ofEpochMilli(now).toString().take(64),
            timestampEpochMs = now,
            appVersion = BuildConfig.VERSION_NAME.ifBlank { "0.0.0" }.take(32),
            versionCode = BuildConfig.VERSION_CODE.coerceAtLeast(1),
            failureCategory = failureCategory.ifBlank { "unknown" }.take(128),
            summary = summary.take(1024),
            autoHealAttempts = autoHealAttempts.coerceIn(0, 5),
            deviceHardware = hw,
            activeRenderer = activeRenderer.ifBlank { "UNKNOWN" }.take(64),
            scriptHashesText = scriptHashesText,
            x11SocketStatus = x11SocketStatus.ifBlank { "unknown" }.take(256),
            x11Phase = normalizedPhase,
            stackTrace = throwable?.stackTraceToString()?.take(8_000).orEmpty(),
            logsText = logsText
        )
    }

    /**
     * Writes report locally first so data is never lost offline, then attempts authenticated
     * Firestore upload. Returns true when upload dispatch succeeds.
     */
    fun recordAndUpload(report: DiagnosticReport): Boolean {
        val docId = "diag_${report.timestampEpochMs}"
        val encoded = serializeReport(report)
        val localFile = saveLocal(docId, encoded)

        if (!isFirebaseReady) {
            Log.i(TAG, "Firebase not configured; saved diagnostic report locally at ${localFile?.absolutePath}")
            return false
        }

        return uploadWithAnonymousAuth(docId, report, localFile)
    }

    fun flushPendingReports() {
        if (!isFirebaseReady || !diagnosticsDir.isDirectory) return
        val pending = diagnosticsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            ?.take(10)
            .orEmpty()
        for (file in pending) {
            runCatching {
                val report = json.decodeFromString(DiagnosticReport.serializer(), file.readText(Charsets.UTF_8))
                uploadWithAnonymousAuth("diag_${report.timestampEpochMs}", report, file)
            }.onFailure {
                quarantineFile(file)
            }
        }
    }

    fun serializeReport(report: DiagnosticReport): String =
        json.encodeToString(DiagnosticReport.serializer(), report)

    private fun toFirestoreMap(report: DiagnosticReport, uploaderUid: String): Map<String, Any> = mapOf(
        "uploaderUid" to uploaderUid,
        "timestampIso" to report.timestampIso,
        "timestampEpochMs" to report.timestampEpochMs,
        "appVersion" to report.appVersion,
        "versionCode" to report.versionCode,
        "failureCategory" to report.failureCategory,
        "summary" to report.summary,
        "autoHealAttempts" to report.autoHealAttempts,
        "deviceHardware" to report.deviceHardware,
        "activeRenderer" to report.activeRenderer,
        "scriptHashesText" to report.scriptHashesText,
        "x11SocketStatus" to report.x11SocketStatus,
        "x11Phase" to report.x11Phase,
        "stackTrace" to report.stackTrace,
        "logsText" to report.logsText
    )

    private fun uploadWithAnonymousAuth(
        docId: String,
        report: DiagnosticReport,
        localFile: File?
    ): Boolean = runCatching {
        val auth = Firebase.auth
        val currentUser = auth.currentUser
        if (currentUser != null) {
            uploadMapToFirestore(docId, toFirestoreMap(report, currentUser.uid), localFile)
        } else {
            auth.signInAnonymously()
                .addOnSuccessListener { result ->
                    val uid = result.user?.uid
                    if (!uid.isNullOrBlank()) {
                        uploadMapToFirestore(docId, toFirestoreMap(report, uid), localFile)
                    }
                }
                .addOnFailureListener { err ->
                    Log.w(TAG, "Anonymous auth unavailable for diagnostic upload ($docId): ${err.message}")
                }
            true
        }
    }.getOrElse { err ->
        Log.w(TAG, "Firebase Auth/Firestore unavailable: ${err.message}")
        false
    }

    private fun saveLocal(docId: String, encoded: String): File? = runCatching {
        diagnosticsDir.mkdirs()
        val file = File(diagnosticsDir, "$docId.json")
        file.writeText(encoded, Charsets.UTF_8)
        // Retain at most 20 local snapshots.
        diagnosticsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(20)
            ?.forEach { runCatching { it.delete() } }
        file
    }.getOrNull()

    private fun quarantineFile(file: File?) {
        if (file == null || !file.isFile) return
        runCatching {
            val dead = File(file.parentFile, "${file.name}.dead")
            file.renameTo(dead)
            file.parentFile?.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".dead") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(5)
                ?.forEach { runCatching { it.delete() } }
        }
    }

    private fun uploadMapToFirestore(
        docId: String,
        payload: Map<String, Any>,
        localFile: File?
    ): Boolean = runCatching {
        Firebase.firestore
            .collection(COLLECTION_NAME)
            .document(docId)
            .set(payload)
            .addOnSuccessListener {
                Log.i(TAG, "Uploaded diagnostic report $docId to Firestore/$COLLECTION_NAME")
                runCatching { localFile?.delete() }
            }
            .addOnFailureListener { err ->
                Log.w(TAG, "Firestore diagnostic upload failed for $docId: ${err.message}")
                val code = (err as? FirebaseFirestoreException)?.code
                if (code == FirebaseFirestoreException.Code.ALREADY_EXISTS ||
                    code == FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                    code == FirebaseFirestoreException.Code.INVALID_ARGUMENT
                ) {
                    quarantineFile(localFile)
                }
            }
        true
    }.getOrElse { err ->
        Log.w(TAG, "Firestore unavailable: ${err.message}")
        false
    }

    companion object {
        const val COLLECTION_NAME = "fedoraflow_diagnostics"
        private const val MAX_HW_MED = 128
        private const val MAX_HW_SHORT = 64
        private const val MAX_HW_TINY = 32
        private const val MAX_HW_RENDERER = 256
        private const val MAX_SCRIPT_HASHES_BYTES = 4_096
        private const val MAX_LOGS_TEXT_BYTES = 65_536
        private val ALLOWED_X11_PHASES = setOf("STANDBY", "STARTING_X11", "CONNECTING", "CONNECTED", "ERROR")
        private const val TAG = "DiagnosticsUploader"
    }
}
