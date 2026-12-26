package org.fedoraflow.core.runtime

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Result returned after safely updating a runtime bootstrap script.
 */
data class ScriptUpdateResult(
    val scriptName: String,
    val scriptPath: String,
    val backupPath: String?,
    val sha256: String,
    val syncedToRootfs: Boolean
)

/**
 * Strictly sandboxed manager for FedoraFlow's editable shell/bootstrap scripts inside
 * `filesDir/scripts/`, with automatic versioned backups in `filesDir/scripts/.backups/` and
 * atomic synchronization into `<rootfsDir>/usr/local/bin/fedoraflow/`.
 */
class RuntimeScriptStore(
    private val paths: RuntimePaths,
    private val fsOps: OciTarExtractor.PosixFsOps = OciTarExtractor.DefaultPosixFsOps()
) {
    /**
     * Seeds `filesDir/scripts/` from bundled assets (without clobbering AI-patched overrides
     * unless [overwriteExisting] is true), then mirrors all scripts into guest rootfs.
     */
    fun seedFromDefaults(
        defaults: Map<String, ByteArray>,
        overwriteExisting: Boolean = false
    ): List<String> {
        paths.scriptsDir.mkdirs()
        paths.scriptsBackupDir.mkdirs()
        val seeded = mutableListOf<String>()
        for ((name, bytes) in defaults) {
            if (!isAllowedScriptName(name)) continue
            val target = File(paths.scriptsDir, name)
            if (!target.exists() || overwriteExisting) {
                writeNormalized(target, bytes)
                seeded += name
            }
        }
        return seeded
    }

    fun listScripts(): List<String> {
        if (!paths.scriptsDir.isDirectory) return emptyList()
        return paths.scriptsDir.listFiles()
            ?.filter { it.isFile && isAllowedScriptName(it.name) }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
    }

    fun readScript(scriptName: String): Result<String> = runCatching {
        val file = resolveSafeScript(scriptName)
        if (!file.isFile) {
            throw IOException("Script not found in sandbox: $scriptName")
        }
        file.readText(Charsets.UTF_8)
    }

    fun updateScript(
        scriptName: String,
        content: String,
        rootfsDir: File = paths.rootfsDir
    ): Result<ScriptUpdateResult> = runCatching {
        val target = resolveSafeScript(scriptName)
        require(content.length <= MAX_SCRIPT_BYTES) {
            "Script content exceeds safe cap ($MAX_SCRIPT_BYTES bytes)"
        }
        paths.scriptsDir.mkdirs()
        paths.scriptsBackupDir.mkdirs()

        var backupPath: String? = null
        if (target.isFile) {
            val backupFile = File(paths.scriptsBackupDir, "${scriptName}.${System.currentTimeMillis()}.bak")
            target.copyTo(backupFile, overwrite = true)
            backupPath = backupFile.absolutePath
            pruneOldBackups(scriptName, keepCount = 5)
        }

        val normalized = normalizeLf(content.toByteArray(Charsets.UTF_8))
        writeNormalized(target, normalized)
        val synced = syncScriptToRootfs(target, rootfsDir)

        ScriptUpdateResult(
            scriptName = scriptName,
            scriptPath = target.absolutePath,
            backupPath = backupPath,
            sha256 = sha256Hex(normalized),
            syncedToRootfs = synced
        )
    }

    /**
     * Mirrors all scripts from `filesDir/scripts/` into `<rootfsDir>/usr/local/bin/fedoraflow/`.
     */
    fun syncAllToRootfs(rootfsDir: File = paths.rootfsDir): Int {
        if (!rootfsDir.isDirectory || !paths.scriptsDir.isDirectory) return 0
        var count = 0
        paths.scriptsDir.listFiles()?.forEach { file ->
            if (file.isFile && isAllowedScriptName(file.name)) {
                if (syncScriptToRootfs(file, rootfsDir)) count++
            }
        }
        return count
    }

    /**
     * Computes SHA-256 digests for all active scripts (attached to Firestore diagnostics).
     */
    fun computeScriptHashes(): Map<String, String> {
        if (!paths.scriptsDir.isDirectory) return emptyMap()
        val hashes = linkedMapOf<String, String>()
        paths.scriptsDir.listFiles()
            ?.filter { it.isFile && isAllowedScriptName(it.name) }
            ?.sortedBy { it.name }
            ?.forEach { file ->
                runCatching {
                    hashes[file.name] = sha256Hex(file.readBytes()).take(16)
                }
            }
        return hashes
    }

    private fun syncScriptToRootfs(hostFile: File, rootfsDir: File): Boolean {
        if (!rootfsDir.isDirectory) return false
        val guestDir = File(rootfsDir, RuntimePaths.GUEST_BOOTSTRAP_REL_PATH)
        if (!guestDir.exists() && !guestDir.mkdirs()) return false
        val guestTarget = File(guestDir, hostFile.name)
        return runCatching {
            writeNormalized(guestTarget, hostFile.readBytes())
            true
        }.getOrDefault(false)
    }

    private fun resolveSafeScript(scriptName: String): File {
        require(isAllowedScriptName(scriptName)) {
            "Rejected unsafe or disallowed script name: $scriptName"
        }
        val canonicalBase = paths.scriptsDir.canonicalFile
        val candidate = File(canonicalBase, scriptName).canonicalFile
        require(candidate.parentFile == canonicalBase) {
            "Path traversal blocked for script: $scriptName"
        }
        return candidate
    }

    private fun writeNormalized(dest: File, raw: ByteArray) {
        dest.parentFile?.mkdirs()
        val lf = normalizeLf(raw)
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        tmp.writeBytes(lf)
        if (!tmp.renameTo(dest)) {
            dest.writeBytes(lf)
            tmp.delete()
        }
        runCatching { fsOps.chmod(dest, MODE_0755) }
    }

    private fun pruneOldBackups(scriptName: String, keepCount: Int) {
        val prefix = "$scriptName."
        val backups = paths.scriptsBackupDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".bak") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        backups.drop(keepCount).forEach { runCatching { it.delete() } }
    }

    companion object {
        private const val MODE_0755 = 0x1ED
        private const val MAX_SCRIPT_BYTES = 128 * 1024
        private val SAFE_NAME_REGEX = Regex("""^[A-Za-z0-9._-]+\.(sh|py)$""")

        fun isAllowedScriptName(name: String): Boolean {
            if (name.isBlank() || name.contains('/') || name.contains('\\') || name.contains("..")) {
                return false
            }
            return SAFE_NAME_REGEX.matches(name)
        }

        private fun normalizeLf(bytes: ByteArray): ByteArray =
            String(bytes, Charsets.UTF_8).replace("\r\n", "\n").toByteArray(Charsets.UTF_8)

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
