package org.fedoraflow.core.runtime

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.SecureRandom
import java.util.regex.Pattern
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.fedoraflow.core.model.DesktopEnvironment
import org.fedoraflow.core.model.FedoraCatalog
import org.fedoraflow.core.model.FedoraReleaseAsset
import org.json.JSONObject

/**
 * Manages the Fedora ARM64 rootfs lifecycle:
 * - Resumable HTTP download with mirror & Fedora 44 -> 43 fallback
 * - SHA-256 verification before extraction (never extracts unverified archives)
 * - Safe OCI / plain rootfs extraction into staging directory with atomic swap
 * - DNS (`/etc/resolv.conf`), `/etc/hosts`, and `/etc/machine-id` sync
 * - Bootstrap script deployment into `/usr/local/bin/fedoraflow/`
 */
class FedoraRootfsManager(
    private val paths: RuntimePaths,
    private val extractor: OciTarExtractor = OciTarExtractor(),
    private val fsOps: OciTarExtractor.PosixFsOps = OciTarExtractor.DefaultPosixFsOps(),
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
) {
    data class DownloadProgress(
        val asset: FedoraReleaseAsset,
        val mirrorUrl: String,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) {
        val fraction: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }

    data class ProvisionResult(
        val asset: FedoraReleaseAsset,
        val archiveFile: File,
        val sha256Hex: String,
        val extractionReport: OciTarExtractor.ExtractionReport
    )

    data class InstallStatus(
        val rootfsInstalled: Boolean,
        val bootstrapComplete: Boolean,
        val xfceInstalled: Boolean,
        val lxqtInstalled: Boolean,
        val fedoraVersion: String?
    )

    fun getInstallStatus(): InstallStatus {
        val version = runCatching {
            if (paths.installedMarkerFile.isFile) {
                JSONObject(paths.installedMarkerFile.readText(Charsets.UTF_8)).optString("fedoraVersion").ifBlank { null }
            } else {
                null
            }
        }.getOrNull()
        return InstallStatus(
            rootfsInstalled = isRootfsInstalled(),
            bootstrapComplete = isBootstrapComplete(),
            xfceInstalled = isDesktopInstalled(DesktopEnvironment.XFCE4),
            lxqtInstalled = isDesktopInstalled(DesktopEnvironment.LXQT),
            fedoraVersion = version
        )
    }

    fun isRootfsInstalled(): Boolean {
        val envBin = File(paths.rootfsDir, "usr/bin/env")
        val osRelease = File(paths.rootfsDir, "etc/os-release")
        return envBin.exists() && osRelease.exists()
    }

    fun isBootstrapComplete(): Boolean = paths.guestBootstrapMarker.isFile

    fun isDesktopInstalled(desktop: DesktopEnvironment): Boolean {
        if (!paths.guestDesktopMarker(desktop).isFile) return false
        val startBin = when (desktop) {
            DesktopEnvironment.XFCE4 -> "usr/bin/startxfce4"
            DesktopEnvironment.LXQT -> "usr/bin/startlxqt"
        }
        return File(paths.rootfsDir, startBin).exists()
    }

    /**
     * Downloads, verifies, atomically extracts, and configures the rootfs using
     * [FedoraCatalog.FEDORA_44_ARM64] as primary and [FedoraCatalog.FEDORA_43_ARM64] as fallback.
     */
    suspend fun downloadVerifyAndInstall(
        candidates: List<FedoraReleaseAsset> = DEFAULT_ASSETS,
        dnsServers: List<String> = DEFAULT_DNS_SERVERS,
        bootstrapScripts: Map<String, ByteArray> = emptyMap(),
        onLog: (String) -> Unit = {},
        onDownloadProgress: (DownloadProgress) -> Unit = {},
        onVerifyProgress: (Long, Long) -> Unit = { _, _ -> },
        onExtractProgress: (OciTarExtractor.ExtractionProgress) -> Unit = {}
    ): ProvisionResult = withContext(Dispatchers.IO) {
        paths.ensureDirectories()
        val errors = mutableListOf<String>()

        for (asset in candidates) {
            val urls = listOf(asset.url) + asset.mirrorUrls.filter { it != asset.url }
            val archiveFile = paths.downloadArchiveFile(asset.name)

            // Reuse already-downloaded file if its SHA-256 already matches.
            if (archiveFile.isFile && archiveFile.length() > 0L) {
                onLog("Checking cached archive ${asset.name}")
                val existing = Sha256Verifier.verify(archiveFile, asset.sha256)
                if (existing.valid) {
                    onLog("Cached archive SHA-256 verified for Fedora ${asset.fedoraVersion}")
                    val report = extractAtomically(asset, archiveFile, dnsServers, bootstrapScripts, onExtractProgress)
                    return@withContext ProvisionResult(asset, archiveFile, existing.actualHex, report)
                } else {
                    onLog("Cached archive checksum mismatch; removing partial/stale file")
                    archiveFile.delete()
                }
            }

            for (mirrorUrl in urls) {
                currentCoroutineContext().ensureActive()
                try {
                    onLog("Downloading Fedora ${asset.fedoraVersion} from $mirrorUrl")
                    downloadResumable(
                        urlString = mirrorUrl,
                        destination = archiveFile,
                        expectedSizeBytes = asset.sizeBytes,
                        asset = asset,
                        onProgress = onDownloadProgress
                    )

                    onLog("Verifying SHA-256 checksum for ${asset.name}")
                    val totalSize = archiveFile.length()
                    val verification = Sha256Verifier.verify(archiveFile, asset.sha256) { readBytes ->
                        onVerifyProgress(readBytes, totalSize)
                    }
                    if (!verification.valid) {
                        archiveFile.delete()
                        throw SecurityException(
                            "SHA-256 mismatch for ${asset.name}: expected=${verification.expectedHex}, actual=${verification.actualHex}"
                        )
                    }
                    onLog("SHA-256 verified: ${verification.actualHex}")

                    val report = extractAtomically(asset, archiveFile, dnsServers, bootstrapScripts, onExtractProgress)
                    onLog(
                        "Extracted Fedora ${asset.fedoraVersion} (${report.format}, " +
                            "${report.layersApplied} layer(s), ${report.filesExtracted} files, " +
                            "${report.patchedSudoFixes.size} sudo fix(es))"
                    )
                    return@withContext ProvisionResult(asset, archiveFile, verification.actualHex, report)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val msg = "Mirror failed ($mirrorUrl): ${e.message ?: e::class.java.simpleName}"
                    errors += msg
                    onLog(msg)
                }
            }
        }

        throw IOException("All Fedora rootfs downloads failed:\n${errors.joinToString("\n")}")
    }

    /**
     * Atomically extracts [archiveFile] into `paths.rootfsStagingDir`, applies DNS/hosts/machine-id
     * and bootstrap scripts, then swaps `staging -> fedora` with rollback on failure.
     */
    fun extractAtomically(
        asset: FedoraReleaseAsset,
        archiveFile: File,
        dnsServers: List<String> = DEFAULT_DNS_SERVERS,
        bootstrapScripts: Map<String, ByteArray> = emptyMap(),
        onExtractProgress: (OciTarExtractor.ExtractionProgress) -> Unit = {}
    ): OciTarExtractor.ExtractionReport {
        paths.ensureDirectories()
        OciTarExtractor.deleteRecursivelyNoFollow(paths.rootfsStagingDir)
        if (!paths.rootfsStagingDir.mkdirs()) {
            throw IOException("Failed to create staging directory: ${paths.rootfsStagingDir.absolutePath}")
        }

        val archiveFormat = when (asset.format) {
            "oci-tar-xz" -> OciTarExtractor.ArchiveFormat.OCI_LAYOUT
            "rootfs-tar-xz" -> OciTarExtractor.ArchiveFormat.PLAIN_ROOTFS
            else -> OciTarExtractor.ArchiveFormat.AUTO
        }

        val report = try {
            extractor.extract(
                archiveFile = archiveFile,
                targetRootfsDir = paths.rootfsStagingDir,
                workDir = paths.ociWorkDir,
                format = archiveFormat,
                onProgress = onExtractProgress
            )
        } catch (t: Throwable) {
            OciTarExtractor.deleteRecursivelyNoFollow(paths.rootfsStagingDir)
            throw t
        }

        // Prepare mount points and guest configs inside staging before committing swap.
        ensureMountPoints(paths.rootfsStagingDir)
        syncNetworkConfig(paths.rootfsStagingDir, dnsServers)
        ensureMachineId(paths.rootfsStagingDir)
        if (bootstrapScripts.isNotEmpty()) {
            copyBootstrapScripts(paths.rootfsStagingDir, bootstrapScripts)
        }

        swapDirectoryAtomically(
            stagingDir = paths.rootfsStagingDir,
            targetDir = paths.rootfsDir,
            backupDir = paths.rootfsBackupDir
        )

        writeInstallMetadata(asset, report)
        return report
    }

    /**
     * Synchronizes `/etc/resolv.conf` and `/etc/hosts` inside [rootfsDir].
     * Replaces dangling Fedora symlinks (e.g. systemd-resolved stub link) with a real file.
     */
    fun syncNetworkConfig(
        rootfsDir: File,
        dnsServers: List<String> = DEFAULT_DNS_SERVERS
    ) {
        val etcDir = File(rootfsDir, "etc")
        if (!etcDir.exists() && !etcDir.mkdirs()) {
            throw IOException("Failed to create guest /etc directory: ${etcDir.absolutePath}")
        }

        val validatedServers = dnsServers
            .map { it.trim() }
            .filter { isSafeDnsAddress(it) }
            .distinct()
            .ifEmpty { DEFAULT_DNS_SERVERS }

        val resolvFile = File(etcDir, "resolv.conf")
        replaceSymlinkIfNeeded(resolvFile)
        val resolvContent = buildString {
            appendLine("# Managed by FedoraFlow-Android")
            for (server in validatedServers) {
                appendLine("nameserver $server")
            }
            appendLine("options timeout:2 attempts:3")
        }
        writeFileAtomic(resolvFile, resolvContent.toByteArray(Charsets.UTF_8), mode = MODE_0644)

        val hostsFile = File(etcDir, "hosts")
        replaceSymlinkIfNeeded(hostsFile)
        if (!hostsFile.exists() || hostsFile.length() == 0L) {
            val hostsContent = buildString {
                appendLine("127.0.0.1 localhost localhost.localdomain fedoraflow")
                appendLine("::1 localhost ip6-localhost ip6-loopback fedoraflow")
            }
            writeFileAtomic(hostsFile, hostsContent.toByteArray(Charsets.UTF_8), mode = MODE_0644)
        }
    }

    /**
     * Ensures `/etc/machine-id` exists with a valid 32-character lowercase hex identifier
     * required by D-Bus and desktop session utilities.
     */
    fun ensureMachineId(rootfsDir: File): String {
        val etcDir = File(rootfsDir, "etc")
        if (!etcDir.exists()) etcDir.mkdirs()
        val machineIdFile = File(etcDir, "machine-id")
        replaceSymlinkIfNeeded(machineIdFile)
        if (machineIdFile.isFile) {
            val existing = runCatching { machineIdFile.readText(Charsets.UTF_8).trim().lowercase() }.getOrNull()
            if (existing != null && MACHINE_ID_PATTERN.matcher(existing).matches()) {
                return existing
            }
        }
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val id = bytes.joinToString("") { "%02x".format(it) }
        writeFileAtomic(machineIdFile, "$id\n".toByteArray(Charsets.UTF_8), mode = MODE_0444)
        return id
    }

    /**
     * Copies guest bootstrap scripts into `<rootfsDir>/usr/local/bin/fedoraflow/`, normalizing CRLF
     * line endings to LF and marking scripts executable (`0755`).
     */
    fun copyBootstrapScripts(
        rootfsDir: File,
        scripts: Map<String, ByteArray>
    ): List<File> {
        val destDir = File(rootfsDir, RuntimePaths.GUEST_BOOTSTRAP_REL_PATH)
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IOException("Failed to create guest bootstrap dir: ${destDir.absolutePath}")
        }
        val written = mutableListOf<File>()
        for ((name, rawBytes) in scripts) {
            require(!name.contains('/') && !name.contains('\\') && !name.contains("..")) {
                "Unsafe bootstrap script name: $name"
            }
            val normalized = normalizeLineEndings(rawBytes)
            val target = File(destDir, name)
            writeFileAtomic(target, normalized, mode = MODE_0755)
            written += target
        }
        return written
    }

    /**
     * Loads bundled bootstrap scripts from Android APK assets (e.g. `assets/bootstrap/`)
     * and installs them into [rootfsDir].
     */
    fun copyBootstrapScriptsFromAssets(
        context: Context,
        rootfsDir: File = paths.rootfsDir,
        assetDir: String = "bootstrap"
    ): List<File> {
        val names = context.assets.list(assetDir) ?: return emptyList()
        val map = linkedMapOf<String, ByteArray>()
        for (name in names) {
            if (name.endsWith(".sh") || name.endsWith(".py")) {
                context.assets.open("$assetDir/$name").use { input ->
                    map[name] = input.readBytes()
                }
            }
        }
        return copyBootstrapScripts(rootfsDir, map)
    }

    fun ensureMountPoints(rootfsDir: File) {
        listOf(
            "tmp",
            "dev",
            "dev/pts",
            "dev/shm",
            "proc",
            "sys",
            "mnt/android-downloads",
            "mnt/android-documents",
            "var/lib/fedoraflow",
            RuntimePaths.GUEST_BOOTSTRAP_REL_PATH
        ).forEach { rel ->
            val dir = File(rootfsDir, rel)
            if (!dir.exists()) {
                dir.mkdirs()
            }
        }
        val guestTmp = File(rootfsDir, "tmp")
        runCatching { fsOps.chmod(guestTmp, MODE_1777) }
    }

    private suspend fun downloadResumable(
        urlString: String,
        destination: File,
        expectedSizeBytes: Long,
        asset: FedoraReleaseAsset,
        onProgress: (DownloadProgress) -> Unit
    ) {
        destination.parentFile?.mkdirs()
        var existingBytes = if (destination.isFile) destination.length() else 0L
        if (expectedSizeBytes > 0L && existingBytes > expectedSizeBytes) {
            destination.delete()
            existingBytes = 0L
        }

        val connection = openFollowingRedirects(urlString, existingBytes)
        try {
            val code = connection.responseCode
            when {
                code == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L -> {
                    val contentRangeTotal = parseContentRangeTotal(connection.getHeaderField("Content-Range"))
                    val total = contentRangeTotal ?: expectedSizeBytes
                    RandomAccessFile(destination, "rw").use { raf ->
                        raf.seek(existingBytes)
                        copyStreamWithProgress(
                            connection.inputStream,
                            initialBytes = existingBytes,
                            totalBytes = total,
                            asset = asset,
                            mirrorUrl = urlString,
                            onProgress = onProgress
                        ) { buf, len -> raf.write(buf, 0, len) }
                    }
                }

                code == HttpURLConnection.HTTP_OK -> {
                    val contentLen = connection.contentLengthLong
                    val total = if (contentLen > 0L) contentLen else expectedSizeBytes
                    FileOutputStream(destination, false).use { out ->
                        copyStreamWithProgress(
                            connection.inputStream,
                            initialBytes = 0L,
                            totalBytes = total,
                            asset = asset,
                            mirrorUrl = urlString,
                            onProgress = onProgress
                        ) { buf, len -> out.write(buf, 0, len) }
                    }
                }

                code == HTTP_RANGE_NOT_SATISFIABLE && existingBytes > 0L -> {
                    // Caller will immediately verify SHA-256 and delete if incomplete/corrupt.
                    onProgress(DownloadProgress(asset, urlString, existingBytes, existingBytes))
                }

                else -> throw IOException("HTTP $code downloading $urlString")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun openFollowingRedirects(initialUrl: String, resumeOffset: Long): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS) {
            val parsed = URL(currentUrl)
            val protocol = parsed.protocol.lowercase()
            if (protocol != "https" && protocol != "http") {
                throw SecurityException("Disallowed redirect protocol: $protocol")
            }
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                if (resumeOffset > 0L) {
                    setRequestProperty("Range", "bytes=$resumeOffset-")
                }
            }
            val code = conn.responseCode
            if (code in REDIRECT_CODES) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect without Location header from $currentUrl")
                }
                currentUrl = URL(parsed, location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects downloading $initialUrl")
    }

    private suspend fun copyStreamWithProgress(
        input: java.io.InputStream,
        initialBytes: Long,
        totalBytes: Long,
        asset: FedoraReleaseAsset,
        mirrorUrl: String,
        onProgress: (DownloadProgress) -> Unit,
        writeChunk: (ByteArray, Int) -> Unit
    ) {
        val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
        var downloaded = initialBytes
        var lastReportedMs = 0L
        input.use { stream ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = stream.read(buffer)
                if (read <= 0) break
                writeChunk(buffer, read)
                downloaded += read
                val now = System.currentTimeMillis()
                if (now - lastReportedMs >= PROGRESS_THROTTLE_MS || (totalBytes > 0L && downloaded >= totalBytes)) {
                    lastReportedMs = now
                    onProgress(DownloadProgress(asset, mirrorUrl, downloaded, totalBytes))
                }
            }
        }
    }

    private fun swapDirectoryAtomically(stagingDir: File, targetDir: File, backupDir: File) {
        OciTarExtractor.deleteRecursivelyNoFollow(backupDir)
        val hadExisting = targetDir.exists()
        if (hadExisting && !targetDir.renameTo(backupDir)) {
            throw IOException("Failed to move existing rootfs to backup: ${targetDir.absolutePath}")
        }
        if (!stagingDir.renameTo(targetDir)) {
            if (hadExisting) {
                backupDir.renameTo(targetDir)
            }
            throw IOException("Failed to promote staging rootfs to active location: ${targetDir.absolutePath}")
        }
        if (hadExisting) {
            OciTarExtractor.deleteRecursivelyNoFollow(backupDir)
        }
    }

    private fun writeInstallMetadata(asset: FedoraReleaseAsset, report: OciTarExtractor.ExtractionReport) {
        val json = JSONObject()
            .put("fedoraVersion", asset.fedoraVersion)
            .put("archiveName", asset.name)
            .put("sha256", asset.sha256)
            .put("format", report.format)
            .put("layersApplied", report.layersApplied)
            .put("filesExtracted", report.filesExtracted)
            .put("patchedSudoCount", report.patchedSudoFixes.size)
            .put("installedAtEpochMs", System.currentTimeMillis())
        writeFileAtomic(paths.installedMarkerFile, json.toString(2).toByteArray(Charsets.UTF_8), mode = MODE_0644)
    }

    private fun writeFileAtomic(target: File, content: ByteArray, mode: Int) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, ".${target.name}.tmp")
        FileOutputStream(temp).use { out ->
            out.write(content)
            out.flush()
            runCatching { out.fd.sync() }
        }
        runCatching { fsOps.chmod(temp, mode) }
        if (!temp.renameTo(target)) {
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.delete()
                throw IOException("Atomic write failed for ${target.absolutePath}")
            }
        }
        runCatching { fsOps.chmod(target, mode) }
    }

    private fun replaceSymlinkIfNeeded(file: File) {
        val path = file.toPath()
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
        } else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            OciTarExtractor.deleteRecursivelyNoFollow(file)
        }
    }

    private fun normalizeLineEndings(bytes: ByteArray): ByteArray {
        val hasCr = bytes.any { it == '\r'.code.toByte() }
        if (!hasCr) return bytes
        val out = ByteArray(bytes.size)
        var len = 0
        for (i in bytes.indices) {
            val b = bytes[i]
            if (b == '\r'.code.toByte() && i + 1 < bytes.size && bytes[i + 1] == '\n'.code.toByte()) {
                continue
            }
            out[len++] = b
        }
        return out.copyOf(len)
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= header.length) return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }

    private fun isSafeDnsAddress(value: String): Boolean =
        IPV4_PATTERN.matcher(value).matches() || IPV6_SIMPLE_PATTERN.matcher(value).matches()

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 20_000
        const val DEFAULT_READ_TIMEOUT_MS = 60_000
        private const val DOWNLOAD_BUFFER_SIZE = 64 * 1024
        private const val MAX_REDIRECTS = 6
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private const val PROGRESS_THROTTLE_MS = 200L
        private const val USER_AGENT = "FedoraFlow-Android/1.0"
        private const val MODE_0444 = 0x124
        private const val MODE_0644 = 0x1A4
        private const val MODE_0755 = 0x1ED
        private const val MODE_1777 = 0x3FF

        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val MACHINE_ID_PATTERN = Pattern.compile("^[0-9a-f]{32}$")
        private val IPV4_PATTERN = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$")
        private val IPV6_SIMPLE_PATTERN = Pattern.compile("^[0-9a-fA-F:]+$")

        val DEFAULT_DNS_SERVERS: List<String> = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")

        val DEFAULT_ASSETS: List<FedoraReleaseAsset> = listOf(
            FedoraCatalog.FEDORA_44_ARM64,
            FedoraCatalog.FEDORA_43_ARM64
        )
    }
}
