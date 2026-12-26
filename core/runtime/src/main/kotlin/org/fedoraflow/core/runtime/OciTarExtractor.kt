package org.fedoraflow.core.runtime

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.Method
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONObject
import org.tukaani.xz.XZInputStream

/**
 * Safely extracts both:
 * 1. OCI image layout `.oci.tar.xz` archives (`oci-layout` + `index.json` + `blobs/sha256/<digest>`)
 *    with full `.wh.<name>` whiteout and `.wh..wh..opq` opaque directory semantics.
 * 2. Plain Linux rootfs `.tar.xz` archives.
 *
 * Security invariants:
 * - Strict zip-slip / path traversal blocking (rejects NUL bytes, backslashes, leading `/`, `..` segments,
 *   and any symlink resolution that escapes `targetRootfsDir`).
 * - Allows legitimate Fedora UsrMerge symlinks (`bin -> usr/bin`, `lib64 -> usr/lib64`, etc.) when their
 *   targets resolve strictly inside `targetRootfsDir`.
 * - Replaces existing symlinks when extracting regular files rather than writing through them.
 * - Restores readable permissions on Fedora's execute-only `usr/bin/sudo` (`04755`, falling back to `0755`
 *   on rootless filesystems) so PRoot's loader can read the binary.
 */
class OciTarExtractor(
    private val fsOps: PosixFsOps = DefaultPosixFsOps(),
    private val verifyBlobDigests: Boolean = true
) {
    enum class ArchiveFormat {
        AUTO,
        OCI_LAYOUT,
        PLAIN_ROOTFS
    }

    data class SudoPermissionFix(
        val relativePath: String,
        val originalMode: Int,
        val appliedMode: Int
    )

    data class ExtractionReport(
        val format: String,
        val layersApplied: Int,
        val filesExtracted: Int,
        val directoriesCreated: Int,
        val symlinksCreated: Int,
        val hardLinksCreated: Int,
        val whiteoutsApplied: Int,
        val opaqueDirsCleared: Int,
        val skippedSpecialEntries: Int,
        val patchedSudoFixes: List<SudoPermissionFix>
    )

    data class ExtractionProgress(
        val phase: String,
        val currentLayer: Int,
        val totalLayers: Int,
        val entriesProcessed: Int
    )

    interface PosixFsOps {
        fun chmod(path: File, mode: Int)
        fun symlink(target: String, linkPath: File)
        fun hardLink(target: File, linkPath: File)
        fun isSymbolicLink(path: File): Boolean
        fun readLink(path: File): String?
    }

    class DefaultPosixFsOps : PosixFsOps {
        private val androidOsChmod: Method? = runCatching {
            val osClass = Class.forName("android.system.Os")
            osClass.getMethod("chmod", String::class.java, Int::class.javaPrimitiveType)
        }.getOrNull()

        override fun chmod(path: File, mode: Int) {
            val method = androidOsChmod
            if (method != null) {
                try {
                    method.invoke(null, path.absolutePath, mode and MODE_MASK_ALL)
                    return
                } catch (_: Throwable) {
                    // Fall through to java.nio POSIX permissions when Os.chmod rejects special bits.
                }
            }
            try {
                Files.setPosixFilePermissions(path.toPath(), modeToPosixPermissions(mode))
            } catch (_: UnsupportedOperationException) {
                path.setReadable((mode and 0x100) != 0, (mode and 0x024) == 0)
                path.setWritable((mode and 0x080) != 0, (mode and 0x012) == 0)
                path.setExecutable((mode and 0x040) != 0, (mode and 0x009) == 0)
            }
        }

        override fun symlink(target: String, linkPath: File) {
            val path = linkPath.toPath()
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                deleteRecursivelyNoFollow(linkPath)
            }
            linkPath.parentFile?.mkdirs()
            Files.createSymbolicLink(path, Paths.get(target))
        }

        override fun hardLink(target: File, linkPath: File) {
            val linkNio = linkPath.toPath()
            if (Files.exists(linkNio, LinkOption.NOFOLLOW_LINKS)) {
                deleteRecursivelyNoFollow(linkPath)
            }
            linkPath.parentFile?.mkdirs()
            try {
                Files.createLink(linkNio, target.toPath())
            } catch (_: IOException) {
                // Fallback to regular copy on filesystems/FUSE layers that forbid hard links.
                target.inputStream().use { input ->
                    FileOutputStream(linkPath).use { output ->
                        input.copyTo(output, bufferSize = COPY_BUFFER_SIZE)
                    }
                }
            } catch (_: UnsupportedOperationException) {
                target.inputStream().use { input ->
                    FileOutputStream(linkPath).use { output ->
                        input.copyTo(output, bufferSize = COPY_BUFFER_SIZE)
                    }
                }
            }
        }

        override fun isSymbolicLink(path: File): Boolean =
            Files.isSymbolicLink(path.toPath())

        override fun readLink(path: File): String? =
            if (isSymbolicLink(path)) {
                runCatching { Files.readSymbolicLink(path.toPath()).toString() }.getOrNull()
            } else {
                null
            }
    }

    private class MutableStats {
        var filesExtracted = 0
        var directoriesCreated = 0
        var symlinksCreated = 0
        var hardLinksCreated = 0
        var whiteoutsApplied = 0
        var opaqueDirsCleared = 0
        var skippedSpecialEntries = 0
        val patchedSudoFixes = mutableListOf<SudoPermissionFix>()
    }

    fun extract(
        archiveFile: File,
        targetRootfsDir: File,
        workDir: File,
        format: ArchiveFormat = ArchiveFormat.AUTO,
        onProgress: ((ExtractionProgress) -> Unit)? = null
    ): ExtractionReport {
        require(archiveFile.isFile) { "Archive file not found: ${archiveFile.absolutePath}" }
        if (!targetRootfsDir.exists() && !targetRootfsDir.mkdirs()) {
            throw IOException("Failed to create target rootfs dir: ${targetRootfsDir.absolutePath}")
        }
        val rootCanonical = targetRootfsDir.canonicalFile

        if (format == ArchiveFormat.PLAIN_ROOTFS) {
            return extractPlainRootfsTarXz(archiveFile, rootCanonical, onProgress)
        }

        deleteRecursivelyNoFollow(workDir)
        if (!workDir.mkdirs()) {
            throw IOException("Failed to create OCI work dir: ${workDir.absolutePath}")
        }

        return try {
            unpackOuterOciArchive(archiveFile, workDir)
            val ociLayout = File(workDir, "oci-layout")
            val indexFile = File(workDir, "index.json")

            if (ociLayout.isFile && indexFile.isFile) {
                extractFromUnpackedOci(workDir, rootCanonical, onProgress)
            } else if (format == ArchiveFormat.OCI_LAYOUT) {
                throw IOException("Archive is missing oci-layout or index.json: ${archiveFile.name}")
            } else {
                deleteRecursivelyNoFollow(workDir)
                extractPlainRootfsTarXz(archiveFile, rootCanonical, onProgress)
            }
        } finally {
            deleteRecursivelyNoFollow(workDir)
        }
    }

    /**
     * Extracts an already-unpacked OCI layout directory (exposed for direct unit testing).
     */
    internal fun extractFromUnpackedOci(
        ociDir: File,
        targetRootfsDir: File,
        onProgress: ((ExtractionProgress) -> Unit)? = null
    ): ExtractionReport {
        val rootCanonical = targetRootfsDir.canonicalFile
        val indexFile = File(ociDir, "index.json")
        if (!indexFile.isFile) {
            throw IOException("Missing index.json in OCI directory: ${ociDir.absolutePath}")
        }
        val indexJson = JSONObject(indexFile.readText(Charsets.UTF_8))
        val manifests = indexJson.optJSONArray("manifests")
            ?: throw IOException("OCI index.json contains no manifests array")
        if (manifests.length() == 0) {
            throw IOException("OCI index.json manifests array is empty")
        }

        val selectedDescriptor = selectPreferredManifest(manifests)
        val manifestDigest = selectedDescriptor.getString("digest")
        val layerDescriptors = resolveLayerDescriptors(ociDir, manifestDigest, depth = 0)

        val stats = MutableStats()
        val totalLayers = layerDescriptors.size
        for ((idx, layerDigest) in layerDescriptors.withIndex()) {
            val layerFile = resolveBlobFile(ociDir, layerDigest)
            if (!layerFile.isFile) {
                throw IOException("Missing OCI layer blob: $layerDigest")
            }
            if (verifyBlobDigests) {
                val expectedHex = parseSha256Digest(layerDigest)
                val verification = Sha256Verifier.verify(layerFile, expectedHex)
                if (!verification.valid) {
                    throw SecurityException(
                        "OCI layer digest mismatch for $layerDigest (actual=${verification.actualHex})"
                    )
                }
            }

            onProgress?.invoke(
                ExtractionProgress(
                    phase = "Applying OCI layer ${idx + 1}/$totalLayers",
                    currentLayer = idx + 1,
                    totalLayers = totalLayers,
                    entriesProcessed = stats.filesExtracted + stats.symlinksCreated
                )
            )
            applyOciLayer(layerFile, rootCanonical, stats, idx + 1, totalLayers, onProgress)
        }

        return ExtractionReport(
            format = "oci-tar-xz",
            layersApplied = totalLayers,
            filesExtracted = stats.filesExtracted,
            directoriesCreated = stats.directoriesCreated,
            symlinksCreated = stats.symlinksCreated,
            hardLinksCreated = stats.hardLinksCreated,
            whiteoutsApplied = stats.whiteoutsApplied,
            opaqueDirsCleared = stats.opaqueDirsCleared,
            skippedSpecialEntries = stats.skippedSpecialEntries,
            patchedSudoFixes = stats.patchedSudoFixes.toList()
        )
    }

    private fun extractPlainRootfsTarXz(
        archiveFile: File,
        rootCanonical: File,
        onProgress: ((ExtractionProgress) -> Unit)?
    ): ExtractionReport {
        val stats = MutableStats()
        val deferredDirModes = linkedMapOf<File, Int>()
        openTarXzStream(archiveFile).use { tar ->
            extractTarEntries(
                tar = tar,
                rootCanonical = rootCanonical,
                stats = stats,
                deferredDirModes = deferredDirModes,
                skipWhiteouts = false,
                currentLayer = 1,
                totalLayers = 1,
                onProgress = onProgress
            )
        }
        applyDeferredDirModes(deferredDirModes)

        return ExtractionReport(
            format = "rootfs-tar-xz",
            layersApplied = 1,
            filesExtracted = stats.filesExtracted,
            directoriesCreated = stats.directoriesCreated,
            symlinksCreated = stats.symlinksCreated,
            hardLinksCreated = stats.hardLinksCreated,
            whiteoutsApplied = 0,
            opaqueDirsCleared = 0,
            skippedSpecialEntries = stats.skippedSpecialEntries,
            patchedSudoFixes = stats.patchedSudoFixes.toList()
        )
    }

    private fun unpackOuterOciArchive(archiveFile: File, workDir: File) {
        val workCanonical = workDir.canonicalFile
        openTarXzStream(archiveFile).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                val relPath = normalizeRelativePath(entry.name)
                if (relPath != null) {
                    if (entry.isSymbolicLink || entry.isLink) {
                        throw SecurityException("Disallowed link entry in outer OCI archive: ${entry.name}")
                    }
                    val dest = resolveChildStrict(workCanonical, relPath)
                    if (entry.isDirectory) {
                        if (!dest.exists() && !dest.mkdirs()) {
                            throw IOException("Failed to create OCI dir: ${dest.absolutePath}")
                        }
                    } else if (entry.isFile) {
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { out ->
                            tar.copyTo(out, bufferSize = COPY_BUFFER_SIZE)
                        }
                    }
                }
                entry = tar.nextEntry
            }
        }
    }

    private fun applyOciLayer(
        layerFile: File,
        rootCanonical: File,
        stats: MutableStats,
        currentLayer: Int,
        totalLayers: Int,
        onProgress: ((ExtractionProgress) -> Unit)?
    ) {
        // OCI spec requires whiteouts in a layer to take effect before new entries in the same layer,
        // regardless of tar entry ordering.
        val opaqueDirs = linkedSetOf<String>()
        val deletedEntries = linkedSetOf<String>()
        openLayerTarStream(layerFile).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                val relPath = normalizeRelativePath(entry.name)
                if (relPath != null) {
                    val lastSlash = relPath.lastIndexOf('/')
                    val parentRel = if (lastSlash >= 0) relPath.substring(0, lastSlash) else ""
                    val baseName = if (lastSlash >= 0) relPath.substring(lastSlash + 1) else relPath
                    when {
                        baseName == OPAQUE_WHITEOUT -> opaqueDirs += parentRel
                        baseName.startsWith(WHITEOUT_PREFIX) && !baseName.startsWith(AUFS_META_PREFIX) -> {
                            val targetName = baseName.removePrefix(WHITEOUT_PREFIX)
                            if (targetName.isEmpty() || targetName == "." || targetName == ".." || targetName.contains('/')) {
                                throw SecurityException("Unsafe OCI whiteout entry: ${entry.name}")
                            }
                            val targetRel = if (parentRel.isEmpty()) targetName else "$parentRel/$targetName"
                            deletedEntries += targetRel
                        }
                    }
                }
                entry = tar.nextEntry
            }
        }

        for (parentRel in opaqueDirs) {
            val dir = resolvePathInsideRoot(rootCanonical, parentRel, followFinalSymlink = false)
            if (dir.isDirectory && !fsOps.isSymbolicLink(dir)) {
                dir.listFiles()?.forEach { child ->
                    deleteRecursivelyNoFollow(child)
                }
                stats.opaqueDirsCleared++
            }
        }
        for (targetRel in deletedEntries) {
            val target = resolvePathInsideRoot(rootCanonical, targetRel, followFinalSymlink = false)
            if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                deleteRecursivelyNoFollow(target)
                stats.whiteoutsApplied++
            }
        }

        val deferredDirModes = linkedMapOf<File, Int>()
        openLayerTarStream(layerFile).use { tar ->
            extractTarEntries(
                tar = tar,
                rootCanonical = rootCanonical,
                stats = stats,
                deferredDirModes = deferredDirModes,
                skipWhiteouts = true,
                currentLayer = currentLayer,
                totalLayers = totalLayers,
                onProgress = onProgress
            )
        }
        applyDeferredDirModes(deferredDirModes)
    }

    private fun extractTarEntries(
        tar: TarArchiveInputStream,
        rootCanonical: File,
        stats: MutableStats,
        deferredDirModes: MutableMap<File, Int>,
        skipWhiteouts: Boolean,
        currentLayer: Int,
        totalLayers: Int,
        onProgress: ((ExtractionProgress) -> Unit)?
    ) {
        var entryCount = 0
        var entry: TarArchiveEntry? = tar.nextEntry
        while (entry != null) {
            val relPath = normalizeRelativePath(entry.name)
            if (relPath != null) {
                val baseName = relPath.substringAfterLast('/')
                if (skipWhiteouts && baseName.startsWith(WHITEOUT_PREFIX)) {
                    entry = tar.nextEntry
                    continue
                }

                val mode = entry.mode and MODE_MASK_ALL
                when {
                    entry.isDirectory -> {
                        val dest = resolvePathInsideRoot(rootCanonical, relPath, followFinalSymlink = true)
                        if (!dest.exists()) {
                            if (!dest.mkdirs()) {
                                throw IOException("Failed to create directory: ${dest.absolutePath}")
                            }
                            stats.directoriesCreated++
                        } else if (!dest.isDirectory) {
                            deleteRecursivelyNoFollow(dest)
                            if (!dest.mkdirs()) {
                                throw IOException("Failed to replace file with directory: ${dest.absolutePath}")
                            }
                            stats.directoriesCreated++
                        }
                        // Ensure writable/searchable during extraction; restore final mode afterwards.
                        runCatching { fsOps.chmod(dest, mode or DIR_EXTRACT_MIN_MODE) }
                        deferredDirModes[dest] = mode
                    }

                    entry.isSymbolicLink -> {
                        val dest = resolvePathInsideRoot(rootCanonical, relPath, followFinalSymlink = false)
                        dest.parentFile?.let { ensureDirectoryWritable(it) }
                        fsOps.symlink(entry.linkName, dest)
                        stats.symlinksCreated++
                    }

                    entry.isLink -> {
                        val targetRel = normalizeRelativePath(entry.linkName)
                            ?: throw SecurityException("Unsafe hardlink target: ${entry.linkName}")
                        val targetFile = resolvePathInsideRoot(rootCanonical, targetRel, followFinalSymlink = false)
                        val dest = resolvePathInsideRoot(rootCanonical, relPath, followFinalSymlink = false)
                        dest.parentFile?.let { ensureDirectoryWritable(it) }
                        fsOps.hardLink(targetFile, dest)
                        stats.hardLinksCreated++
                    }

                    entry.isFile -> {
                        val dest = resolvePathInsideRoot(rootCanonical, relPath, followFinalSymlink = false)
                        dest.parentFile?.let { ensureDirectoryWritable(it) }
                        if (fsOps.isSymbolicLink(dest) || dest.isDirectory) {
                            deleteRecursivelyNoFollow(dest)
                        }
                        FileOutputStream(dest).use { out ->
                            tar.copyTo(out, bufferSize = COPY_BUFFER_SIZE)
                        }
                        applyFileModeWithSudoFix(relPath, dest, mode, stats)
                        stats.filesExtracted++
                    }

                    else -> {
                        // Skip device nodes, FIFOs, and sockets on rootless Android.
                        stats.skippedSpecialEntries++
                    }
                }

                entryCount++
                if (entryCount % PROGRESS_INTERVAL_ENTRIES == 0) {
                    onProgress?.invoke(
                        ExtractionProgress(
                            phase = "Extracting files",
                            currentLayer = currentLayer,
                            totalLayers = totalLayers,
                            entriesProcessed = entryCount
                        )
                    )
                }
            }
            entry = tar.nextEntry
        }
    }

    private fun applyFileModeWithSudoFix(
        relPath: String,
        dest: File,
        mode: Int,
        stats: MutableStats
    ) {
        val isSudo = relPath == "usr/bin/sudo" || relPath == "bin/sudo"
        if (isSudo && (mode and OWNER_READ_BIT) == 0) {
            // Fedora ships /usr/bin/sudo as execute-only (04111), which PRoot's non-root loader cannot read.
            val applied = try {
                fsOps.chmod(dest, SUDO_SETUID_READABLE_MODE)
                SUDO_SETUID_READABLE_MODE
            } catch (_: Throwable) {
                runCatching { fsOps.chmod(dest, SUDO_FALLBACK_READABLE_MODE) }
                SUDO_FALLBACK_READABLE_MODE
            }
            stats.patchedSudoFixes += SudoPermissionFix(
                relativePath = relPath,
                originalMode = mode,
                appliedMode = applied
            )
            return
        }

        val effectiveMode = if (mode == 0) DEFAULT_FILE_MODE else mode
        runCatching { fsOps.chmod(dest, effectiveMode) }.onFailure {
            // Fallback without setuid/setgid/sticky bits if rootless storage rejects special bits.
            runCatching { fsOps.chmod(dest, effectiveMode and MODE_MASK_RWX) }
        }
    }

    private fun applyDeferredDirModes(deferredDirModes: Map<File, Int>) {
        // Apply deepest paths first so parent permissions never lock out children.
        deferredDirModes.entries
            .sortedByDescending { it.key.path.length }
            .forEach { (dir, mode) ->
                if (dir.isDirectory && !fsOps.isSymbolicLink(dir)) {
                    val effectiveMode = if (mode == 0) DEFAULT_DIR_MODE else mode
                    runCatching { fsOps.chmod(dir, effectiveMode) }.onFailure {
                        runCatching { fsOps.chmod(dir, effectiveMode and MODE_MASK_RWX) }
                    }
                }
            }
    }

    private fun ensureDirectoryWritable(dir: File) {
        if (!dir.exists()) {
            dir.mkdirs()
        }
        runCatching {
            if (!dir.canWrite() || !dir.canExecute()) {
                fsOps.chmod(dir, DEFAULT_DIR_MODE)
            }
        }
    }

    private fun selectPreferredManifest(manifests: org.json.JSONArray): JSONObject {
        for (i in 0 until manifests.length()) {
            val candidate = manifests.getJSONObject(i)
            val platform = candidate.optJSONObject("platform")
            if (platform != null) {
                val os = platform.optString("os", "")
                val arch = platform.optString("architecture", "")
                if (os == "linux" && (arch == "arm64" || arch == "aarch64")) {
                    return candidate
                }
            }
        }
        return manifests.getJSONObject(0)
    }

    private fun resolveLayerDescriptors(ociDir: File, manifestDigest: String, depth: Int): List<String> {
        if (depth > MAX_MANIFEST_DEPTH) {
            throw IOException("OCI manifest nesting exceeded maximum depth ($MAX_MANIFEST_DEPTH)")
        }
        val manifestFile = resolveBlobFile(ociDir, manifestDigest)
        if (!manifestFile.isFile) {
            throw IOException("Missing OCI manifest blob: $manifestDigest")
        }
        if (verifyBlobDigests) {
            val expectedHex = parseSha256Digest(manifestDigest)
            val verification = Sha256Verifier.verify(manifestFile, expectedHex)
            if (!verification.valid) {
                throw SecurityException("OCI manifest digest mismatch for $manifestDigest")
            }
        }
        val manifestJson = JSONObject(manifestFile.readText(Charsets.UTF_8))
        val layers = manifestJson.optJSONArray("layers")
        if (layers != null) {
            val result = mutableListOf<String>()
            for (i in 0 until layers.length()) {
                result += layers.getJSONObject(i).getString("digest")
            }
            return result
        }
        val nestedManifests = manifestJson.optJSONArray("manifests")
        if (nestedManifests != null && nestedManifests.length() > 0) {
            val selected = selectPreferredManifest(nestedManifests)
            return resolveLayerDescriptors(ociDir, selected.getString("digest"), depth + 1)
        }
        throw IOException("OCI manifest contains neither layers nor nested manifests: $manifestDigest")
    }

    private fun resolveBlobFile(ociDir: File, digest: String): File {
        val hex = parseSha256Digest(digest)
        val blobsRoot = File(ociDir, "blobs/sha256").canonicalFile
        return resolveChildStrict(blobsRoot, hex)
    }

    private fun parseSha256Digest(digest: String): String {
        val prefix = "sha256:"
        if (!digest.startsWith(prefix)) {
            throw SecurityException("Unsupported OCI digest algorithm: $digest")
        }
        val hex = digest.removePrefix(prefix)
        if (!Sha256Verifier.isValidSha256Hex(hex)) {
            throw SecurityException("Invalid SHA-256 digest: $digest")
        }
        return hex.lowercase()
    }

    private fun normalizeRelativePath(rawName: String): String? {
        if (rawName.indexOf('\u0000') >= 0) {
            throw SecurityException("Archive entry contains NUL byte")
        }
        if (rawName.contains('\\')) {
            throw SecurityException("Archive entry contains disallowed backslash: $rawName")
        }
        if (rawName.startsWith('/')) {
            throw SecurityException("Archive entry uses disallowed absolute path: $rawName")
        }
        val segments = rawName.split('/')
        val clean = mutableListOf<String>()
        for (segment in segments) {
            when (segment) {
                "", "." -> Unit
                ".." -> throw SecurityException("Zip-slip path traversal detected in entry: $rawName")
                else -> clean += segment
            }
        }
        return if (clean.isEmpty()) null else clean.joinToString("/")
    }

    private fun resolveChildStrict(rootCanonical: File, relPath: String): File {
        val rootPath = rootCanonical.toPath().normalize()
        val candidate = rootPath.resolve(relPath).normalize()
        if (!candidate.startsWith(rootPath)) {
            throw SecurityException("Path traversal detected: $relPath escapes ${rootCanonical.absolutePath}")
        }
        return candidate.toFile()
    }

    /**
     * Resolves a relative path inside [rootCanonical] while verifying that every existing symlink
     * traversed along the way stays strictly inside [rootCanonical] (interpreting absolute guest
     * symlink targets relative to [rootCanonical] so Fedora UsrMerge works securely).
     */
    private fun resolvePathInsideRoot(
        rootCanonical: File,
        relPath: String,
        followFinalSymlink: Boolean
    ): File {
        if (relPath.isEmpty()) return rootCanonical
        val rootPath = rootCanonical.toPath().normalize()
        val pending = ArrayDeque(relPath.split('/').filter { it.isNotEmpty() && it != "." })
        var current = rootCanonical
        var symlinkHops = 0

        while (pending.isNotEmpty()) {
            val segment = pending.removeFirst()
            if (segment == "..") {
                throw SecurityException("Path traversal detected in segment '..' for: $relPath")
            }
            val next = File(current, segment)
            val nextNormalized = next.toPath().normalize()
            if (!nextNormalized.startsWith(rootPath)) {
                throw SecurityException("Resolved path escapes rootfs: $relPath")
            }

            val isLast = pending.isEmpty()
            val shouldFollow = (!isLast || followFinalSymlink) && fsOps.isSymbolicLink(next)
            if (shouldFollow) {
                symlinkHops++
                if (symlinkHops > MAX_SYMLINK_HOPS) {
                    throw SecurityException("Too many symlink hops while resolving: $relPath")
                }
                val linkTarget = fsOps.readLink(next)
                    ?: throw SecurityException("Unreadable symlink during extraction: ${next.path}")
                if (linkTarget.indexOf('\u0000') >= 0 || linkTarget.contains('\\')) {
                    throw SecurityException("Unsafe symlink target: $linkTarget")
                }
                // Interpret absolute targets as guest-root relative inside rootCanonical.
                val baseDir = if (linkTarget.startsWith('/')) rootCanonical else current
                val targetParts = linkTarget.split('/').filter { it.isNotEmpty() && it != "." }
                val combined = resolveLogicalParts(rootCanonical, baseDir, targetParts)
                current = combined
            } else {
                current = nextNormalized.toFile()
            }
        }
        return current
    }

    private fun resolveLogicalParts(rootCanonical: File, startDir: File, parts: List<String>): File {
        val rootPath = rootCanonical.toPath().normalize()
        var current = startDir.toPath().normalize()
        for (part in parts) {
            if (part == "..") {
                if (current == rootPath) {
                    throw SecurityException("Symlink escapes rootfs boundary")
                }
                current = current.parent ?: throw SecurityException("Symlink escapes rootfs boundary")
            } else {
                current = current.resolve(part).normalize()
            }
            if (!current.startsWith(rootPath)) {
                throw SecurityException("Symlink target escapes rootfs boundary")
            }
        }
        return current.toFile()
    }

    private fun openTarXzStream(file: File): TarArchiveInputStream {
        val buffered = BufferedInputStream(FileInputStream(file), COPY_BUFFER_SIZE)
        val xz = XZInputStream(buffered)
        return TarArchiveInputStream(xz)
    }

    private fun openLayerTarStream(file: File): TarArchiveInputStream {
        val buffered = BufferedInputStream(FileInputStream(file), COPY_BUFFER_SIZE)
        buffered.mark(8)
        val header = ByteArray(6)
        val read = buffered.read(header)
        buffered.reset()

        val inner: InputStream = when {
            read >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte() ->
                GzipCompressorInputStream(buffered)

            read >= 6 &&
                header[0] == 0xFD.toByte() &&
                header[1] == '7'.code.toByte() &&
                header[2] == 'z'.code.toByte() &&
                header[3] == 'X'.code.toByte() &&
                header[4] == 'Z'.code.toByte() &&
                header[5] == 0x00.toByte() ->
                XZInputStream(buffered)

            read >= 4 &&
                header[0] == 0x28.toByte() &&
                header[1] == 0xB5.toByte() &&
                header[2] == 0x2F.toByte() &&
                header[3] == 0xFD.toByte() ->
                throw UnsupportedOperationException("Unsupported zstd-compressed OCI layer: ${file.name}")

            else -> buffered
        }
        return TarArchiveInputStream(inner)
    }

    companion object {
        private const val COPY_BUFFER_SIZE = 64 * 1024
        private const val MAX_MANIFEST_DEPTH = 3
        private const val MAX_SYMLINK_HOPS = 16
        private const val PROGRESS_INTERVAL_ENTRIES = 250
        private const val WHITEOUT_PREFIX = ".wh."
        private const val OPAQUE_WHITEOUT = ".wh..wh..opq"
        private const val AUFS_META_PREFIX = ".wh..wh."

        private const val MODE_MASK_ALL = 0xFFF // 07777
        private const val MODE_MASK_RWX = 0x1FF // 0777
        private const val OWNER_READ_BIT = 0x100 // 0400
        private const val DIR_EXTRACT_MIN_MODE = 0x1C0 // 0700
        private const val DEFAULT_DIR_MODE = 0x1ED // 0755
        private const val DEFAULT_FILE_MODE = 0x1A4 // 0644

        const val SUDO_SETUID_READABLE_MODE = 0x9ED // 04755
        const val SUDO_FALLBACK_READABLE_MODE = 0x1ED // 0755

        fun modeToPosixPermissions(mode: Int): Set<PosixFilePermission> {
            val perms = mutableSetOf<PosixFilePermission>()
            if ((mode and 0x100) != 0) perms += PosixFilePermission.OWNER_READ
            if ((mode and 0x080) != 0) perms += PosixFilePermission.OWNER_WRITE
            if ((mode and 0x040) != 0) perms += PosixFilePermission.OWNER_EXECUTE
            if ((mode and 0x020) != 0) perms += PosixFilePermission.GROUP_READ
            if ((mode and 0x010) != 0) perms += PosixFilePermission.GROUP_WRITE
            if ((mode and 0x008) != 0) perms += PosixFilePermission.GROUP_EXECUTE
            if ((mode and 0x004) != 0) perms += PosixFilePermission.OTHERS_READ
            if ((mode and 0x002) != 0) perms += PosixFilePermission.OTHERS_WRITE
            if ((mode and 0x001) != 0) perms += PosixFilePermission.OTHERS_EXECUTE
            return perms
        }

        fun deleteRecursivelyNoFollow(target: File) {
            val path = target.toPath()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
            if (!Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                target.listFiles()?.forEach { child ->
                    deleteRecursivelyNoFollow(child)
                }
            }
            Files.deleteIfExists(path)
        }
    }
}
