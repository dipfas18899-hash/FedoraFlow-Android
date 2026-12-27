package org.fedoraflow.core.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.fedoraflow.core.model.AudioBridgeConfig
import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.GpuStack
import org.fedoraflow.core.model.RuntimeMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

class RuntimeCommandBuilderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleManifest(
        runtimeMode: RuntimeMode = RuntimeMode.PROOT,
        gpuStack: GpuStack = GpuStack.TURNIP_ZINK,
        vmMemoryMiB: Int = 6144,
        extraEnv: Map<String, String> = mapOf(
            "GALLIUM_DRIVER" to "zink",
            "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
            "container" to "oci"
        )
    ): DriverManifest = DriverManifest(
        runtimeMode = runtimeMode,
        runtimeReason = "Unit test manifest",
        gpuStack = gpuStack,
        gpuReason = "Test GPU",
        preferredThreads = 4,
        envVars = extraEnv,
        x11Args = listOf("-legacy-drawing"),
        audioConfig = AudioBridgeConfig(pulseServer = "tcp:127.0.0.1:4713"),
        vmMemoryMiB = vmMemoryMiB,
        chromiumSandboxDisabled = true
    )

    @Test
    fun prootCommandBuilder_setsRequiredEnvBindMountsAndIsolation() {
        val filesDir = tempFolder.newFolder("files")
        val nativeLibDir = tempFolder.newFolder("nativeLib")
        val downloadsDir = tempFolder.newFolder("downloads")
        val documentsDir = tempFolder.newFolder("documents")
        val paths = RuntimePaths.fromFilesDir(filesDir)
        val manifest = sampleManifest()

        val command = ProotCommandBuilder.build(
            ProotCommandBuilder.ProotLaunchSpec(
                nativeLibraryDir = nativeLibDir,
                paths = paths,
                driverManifest = manifest,
                guestCommand = listOf("/bin/bash", "-l"),
                androidDownloadsDir = downloadsDir,
                androidDocumentsDir = documentsDir
            )
        )

        // Executable and host PRoot environment
        val expectedProot = File(nativeLibDir, "libproot.so").absolutePath
        assertEquals(expectedProot, command.executable)
        assertEquals(expectedProot, command.argv.first())
        assertEquals(File(nativeLibDir, "libproot-loader.so").absolutePath, command.environment["PROOT_LOADER"])
        assertEquals(paths.tmpDir.absolutePath, command.environment["PROOT_TMP_DIR"])
        assertEquals(
            "${paths.runtimeLibDir.absolutePath}:${nativeLibDir.absolutePath}",
            command.environment["LD_LIBRARY_PATH"]
        )

        // Host & guest env overrides
        assertEquals(File(filesDir, "usr/tmp").absolutePath, paths.tmpDir.absolutePath)
        assertEquals("proot-distro", command.guestEnvironment["container"])
        assertEquals("/tmp", command.guestEnvironment["TMPDIR"])
        assertEquals("/tmp", command.guestEnvironment["XDG_RUNTIME_DIR"])
        assertEquals("/root", command.guestEnvironment["HOME"])
        assertEquals("xterm-256color", command.guestEnvironment["TERM"])
        assertEquals("C.UTF-8", command.guestEnvironment["LANG"])
        assertEquals(":0", command.guestEnvironment["DISPLAY"])
        assertEquals("tcp:127.0.0.1:4713", command.guestEnvironment["PULSE_SERVER"])
        assertEquals("1", command.guestEnvironment["ELECTRON_DISABLE_SANDBOX"])
        assertEquals("1", command.guestEnvironment["CHROME_NO_SANDBOX"])
        assertEquals("--no-sandbox", command.guestEnvironment["CHROMIUM_FLAGS"])
        assertEquals("1", command.guestEnvironment["QTWEBENGINE_DISABLE_SANDBOX"])
        assertEquals("zink", command.guestEnvironment["GALLIUM_DRIVER"])

        // Ensure Android host bionic variables never leak into /usr/bin/env -i guest args
        val envIndex = command.argv.indexOf("/usr/bin/env")
        assertTrue(envIndex > 0)
        assertEquals("-i", command.argv[envIndex + 1])
        val guestArgs = command.argv.subList(envIndex + 2, command.argv.size)
        assertFalse(guestArgs.any { it.startsWith("LD_LIBRARY_PATH=") })
        assertFalse(guestArgs.any { it.startsWith("PROOT_LOADER=") })
        assertFalse(guestArgs.any { it.startsWith("PROOT_TMP_DIR=") })
        assertTrue(guestArgs.contains("container=proot-distro"))
        assertTrue(guestArgs.contains("CHROMIUM_FLAGS=--no-sandbox"))
        assertEquals(listOf("/bin/bash", "-l"), guestArgs.takeLast(2))

        // Core flags & bind mounts
        assertTrue(command.argv.contains("--link2symlink"))
        assertTrue(command.argv.contains("-0"))
        assertTrue(command.argv.contains("--kill-on-exit"))
        assertTrue(hasFlagPair(command.argv, "-r", paths.rootfsDir.absolutePath))
        assertTrue(hasFlagPair(command.argv, "-w", "/root"))
        assertTrue(hasFlagPair(command.argv, "-b", "/dev"))
        assertTrue(hasFlagPair(command.argv, "-b", "/dev/pts"))
        assertTrue(hasFlagPair(command.argv, "-b", "/dev/shm"))
        assertTrue(hasFlagPair(command.argv, "-b", "/proc"))
        assertTrue(hasFlagPair(command.argv, "-b", "/sys"))
        assertTrue(hasFlagPair(command.argv, "-b", "${paths.tmpDir.absolutePath}:/tmp"))
        assertTrue(hasFlagPair(command.argv, "-b", "${downloadsDir.absolutePath}:/mnt/android-downloads"))
        assertTrue(hasFlagPair(command.argv, "-b", "${documentsDir.absolutePath}:/mnt/android-documents"))
    }

    @Test
    fun prootCommandBuilder_supportsNonRootUidGid() {
        val paths = RuntimePaths.fromFilesDir(tempFolder.newFolder("nonroot_files"))
        val nativeLibDir = tempFolder.newFolder("nonroot_libs")
        val command = ProotCommandBuilder.build(
            ProotCommandBuilder.ProotLaunchSpec(
                nativeLibraryDir = nativeLibDir,
                paths = paths,
                driverManifest = sampleManifest(),
                guestCommand = listOf("/bin/sh"),
                guestUser = "fedora",
                guestHome = "/home/fedora",
                uid = 1000,
                gid = 1000,
                workingDir = "/home/fedora"
            )
        )
        assertFalse(command.argv.contains("-0"))
        assertTrue(hasFlagPair(command.argv, "-i", "1000:1000"))
        assertEquals("/home/fedora", command.guestEnvironment["HOME"])
        assertEquals("fedora", command.guestEnvironment["USER"])
    }

    @Test
    fun avfVmConfigGenerator_matchesExpectedSchema() {
        val manifest = sampleManifest(runtimeMode = RuntimeMode.AVF_VM, vmMemoryMiB = 8192)
        val spec = AvfVmConfigGenerator.fromDriverManifest(
            manifest = manifest,
            bootloaderPath = "/data/user/0/org.fedoraflow.app/files/avf/u-boot.bin",
            diskImagePath = "/data/user/0/org.fedoraflow.app/files/avf/fedora.img"
        )
        val json = JSONObject(AvfVmConfigGenerator.generateJsonString(spec))

        assertEquals("fedoraflow", json.getString("name"))
        assertEquals("/data/user/0/org.fedoraflow.app/files/avf/u-boot.bin", json.getString("bootloader"))
        assertFalse(json.getBoolean("protected"))
        assertEquals("match_host", json.getString("cpu_topology"))
        assertEquals("~1.0", json.getString("platform_version"))
        assertEquals(8192, json.getInt("memory_mib"))
        assertTrue(json.getBoolean("connect_console"))
        assertTrue(json.getBoolean("console_out"))
        assertEquals("hvc0", json.getString("console_input_device"))
        assertTrue(json.getBoolean("auto_memory_balloon"))
        assertEquals("user", json.getJSONObject("network").getString("backend"))

        val gpu = json.getJSONObject("gpu")
        assertEquals("virglrenderer", gpu.getString("backend"))
        assertEquals("virgl2", gpu.getJSONArray("context_types").getString(0))

        val disks = json.getJSONArray("disks")
        assertEquals(1, disks.length())
        assertEquals("/data/user/0/org.fedoraflow.app/files/avf/fedora.img", disks.getJSONObject(0).getString("image"))
        assertTrue(disks.getJSONObject(0).getBoolean("writable"))

        val shared = json.getJSONArray("sharedPath")
        assertEquals(1, shared.length())
        assertEquals("/sdcard", shared.getJSONObject(0).getString("sharedPath"))
        assertEquals("sdcard", shared.getJSONObject(0).getString("tag"))
    }

    @Test
    fun avfVmConfigGenerator_clampsMinimumMemory() {
        val manifest = sampleManifest(runtimeMode = RuntimeMode.AVF_VM, vmMemoryMiB = 64)
        val spec = AvfVmConfigGenerator.fromDriverManifest(manifest, "/boot.bin", "/disk.img")
        val json = AvfVmConfigGenerator.generateJson(spec)
        assertEquals(AvfVmConfigGenerator.MIN_VM_MEMORY_MIB, json.getInt("memory_mib"))
    }

    @Test
    fun sha256Verifier_verifiesKnownDigestAndRejectsBadInputs() {
        val file = tempFolder.newFile("abc.txt")
        file.writeText("abc", Charsets.UTF_8)
        val expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

        val ok = Sha256Verifier.verify(file, expected.uppercase())
        assertTrue(ok.valid)
        assertEquals(expected, ok.actualHex)

        val mismatch = Sha256Verifier.verify(file, "0".repeat(64))
        assertFalse(mismatch.valid)

        assertFalse(Sha256Verifier.constantTimeEqualsHex(expected, "not-a-hex-digest"))
        assertFalse(Sha256Verifier.constantTimeEqualsHex(expected, expected.dropLast(1)))
    }

    @Test
    fun phantomProcessMonitor_detectsSigkillBurstsAndProvidesAdbGuidance() {
        var nowMs = 1_000L
        val monitor = PhantomProcessMonitor(windowMs = 60_000L, burstThreshold = 2) { nowMs }

        val clean = monitor.recordExit(exitCode = 0, sdkInt = 34, shizukuInstalled = true)
        assertFalse(clean.detected)
        assertFalse(clean.isBurst)

        val firstKill = monitor.recordExit(
            exitCode = 137,
            recentLogLines = listOf("I/ActivityManager: Process killed by PhantomProcessKiller"),
            sdkInt = 34,
            shizukuInstalled = true
        )
        assertTrue(firstKill.detected)
        assertTrue(firstKill.affectedByPpk)
        assertFalse(firstKill.isBurst)
        assertEquals(1, firstKill.killCountInWindow)
        assertEquals("phantomprocess", firstKill.matchedLogHint)
        assertTrue(firstKill.adbCommands.any { it.contains("max_phantom_processes 2147483647") })
        assertTrue(firstKill.adbCommands.any { it.contains("set_sync_disabled_for_tests persistent") })

        nowMs += 10_000L
        val burstKill = monitor.recordExit(exitCode = 9, sdkInt = 34, shizukuInstalled = false)
        assertTrue(burstKill.detected)
        assertTrue(burstKill.isBurst)
        assertEquals(2, burstKill.killCountInWindow)

        // Advance past window — count should reset to 1
        nowMs += 65_000L
        val afterWindow = monitor.recordExit(exitCode = 137, sdkInt = 30)
        assertTrue(afterWindow.detected)
        assertFalse(afterWindow.affectedByPpk)
        assertFalse(afterWindow.isBurst)
        assertEquals(1, afterWindow.killCountInWindow)
        assertTrue(afterWindow.adbCommands.isEmpty())
    }

    @Test
    fun ociTarExtractor_handlesWhiteoutsOpaqueDirsUsrMergeAndSudoFix() {
        val layer1Bytes = buildGzippedTar(
            listOf(
                TarEntrySpec.dir("etc", 0x1ED),
                TarEntrySpec.dir("etc/keep", 0x1ED),
                TarEntrySpec.file("etc/old.txt", "remove me", 0x1A4),
                TarEntrySpec.file("etc/keep/stale.txt", "stale", 0x1A4),
                TarEntrySpec.dir("usr/bin", 0x1ED),
                // Fedora execute-only setuid sudo (04111)
                TarEntrySpec.file("usr/bin/sudo", "ELF-SUDO", 0x849),
                TarEntrySpec.symlink("bin", "usr/bin")
            )
        )
        // Put new.txt BEFORE .wh..wh..opq to verify two-pass whiteout semantics!
        val layer2Bytes = buildGzippedTar(
            listOf(
                TarEntrySpec.file("etc/keep/new.txt", "fresh", 0x1A4),
                TarEntrySpec.file("etc/keep/.wh..wh..opq", "", 0x1A4),
                TarEntrySpec.file("etc/.wh.old.txt", "", 0x1A4),
                TarEntrySpec.file("etc/os-release", "ID=fedora\nVERSION_ID=44\n", 0x1A4),
                TarEntrySpec.file("bin/hello", "#!/bin/sh\necho hi\n", 0x1ED)
            )
        )

        val layer1Hex = Sha256Verifier.computeSha256Hex(layer1Bytes.inputStream())
        val layer2Hex = Sha256Verifier.computeSha256Hex(layer2Bytes.inputStream())

        val manifestJson = JSONObject()
            .put("schemaVersion", 2)
            .put(
                "layers",
                JSONArray()
                    .put(JSONObject().put("digest", "sha256:$layer1Hex"))
                    .put(JSONObject().put("digest", "sha256:$layer2Hex"))
            )
            .toString()
            .toByteArray(Charsets.UTF_8)
        val manifestHex = Sha256Verifier.computeSha256Hex(manifestJson.inputStream())

        val indexJson = JSONObject()
            .put("schemaVersion", 2)
            .put(
                "manifests",
                JSONArray().put(
                    JSONObject()
                        .put("digest", "sha256:$manifestHex")
                        .put(
                            "platform",
                            JSONObject().put("os", "linux").put("architecture", "arm64")
                        )
                )
            )
            .toString()
            .toByteArray(Charsets.UTF_8)

        val ociArchive = tempFolder.newFile("fedora-test.oci.tar.xz")
        writeTarXz(
            ociArchive,
            listOf(
                TarEntrySpec.file("oci-layout", """{"imageLayoutVersion":"1.0.0"}""", 0x1A4),
                TarEntrySpec.file("index.json", indexJson, 0x1A4),
                TarEntrySpec.file("blobs/sha256/$manifestHex", manifestJson, 0x1A4),
                TarEntrySpec.file("blobs/sha256/$layer1Hex", layer1Bytes, 0x1A4),
                TarEntrySpec.file("blobs/sha256/$layer2Hex", layer2Bytes, 0x1A4)
            )
        )

        val recordingOps = RecordingPosixFsOps()
        val extractor = OciTarExtractor(fsOps = recordingOps, verifyBlobDigests = true)
        val targetRootfs = tempFolder.newFolder("rootfs")
        val workDir = File(tempFolder.root, "oci-work")

        val report = extractor.extract(
            archiveFile = ociArchive,
            targetRootfsDir = targetRootfs,
            workDir = workDir,
            format = OciTarExtractor.ArchiveFormat.OCI_LAYOUT
        )

        assertEquals("oci-tar-xz", report.format)
        assertEquals(2, report.layersApplied)
        assertEquals(1, report.whiteoutsApplied)
        assertEquals(1, report.opaqueDirsCleared)
        assertFalse(File(targetRootfs, "etc/old.txt").exists())
        assertFalse(File(targetRootfs, "etc/keep/stale.txt").exists())
        assertEquals("fresh", File(targetRootfs, "etc/keep/new.txt").readText())
        assertTrue(File(targetRootfs, "etc/os-release").isFile)
        assertTrue(Files.isSymbolicLink(File(targetRootfs, "bin").toPath()))
        assertTrue(File(targetRootfs, "usr/bin/hello").isFile)

        // Verify Fedora sudo execute-only fix was applied and recorded
        assertEquals(1, report.patchedSudoFixes.size)
        val sudoFix = report.patchedSudoFixes.first()
        assertEquals("usr/bin/sudo", sudoFix.relativePath)
        assertEquals(0x849, sudoFix.originalMode)
        assertEquals(OciTarExtractor.SUDO_SETUID_READABLE_MODE, sudoFix.appliedMode)
        assertTrue(recordingOps.chmods.any { it.first.endsWith("usr/bin/sudo") && it.second == 0x9ED })
    }

    @Test
    fun ociTarExtractor_extractsPlainRootfsTarXzWithAutoFormat() {
        val archive = tempFolder.newFile("plain.tar.xz")
        writeTarXz(
            archive,
            listOf(
                TarEntrySpec.file("etc/os-release", "ID=fedora\n", 0x1A4),
                TarEntrySpec.file("usr/bin/env", "#!/bin/sh\n", 0x1ED)
            )
        )
        val target = tempFolder.newFolder("plain-rootfs")
        val workDir = File(tempFolder.root, "plain-work")

        val report = OciTarExtractor().extract(
            archiveFile = archive,
            targetRootfsDir = target,
            workDir = workDir,
            format = OciTarExtractor.ArchiveFormat.AUTO
        )
        assertEquals("rootfs-tar-xz", report.format)
        assertTrue(File(target, "etc/os-release").isFile)
        assertTrue(File(target, "usr/bin/env").isFile)
    }

    @Test
    fun ociTarExtractor_blocksZipSlipAndAbsolutePaths() {
        val dotDotArchive = tempFolder.newFile("zipslip.tar.xz")
        writeTarXz(dotDotArchive, listOf(TarEntrySpec.file("../../escape.txt", "pwned", 0x1A4)))
        assertThrowsSecurityException {
            OciTarExtractor().extract(
                archiveFile = dotDotArchive,
                targetRootfsDir = tempFolder.newFolder("zs1"),
                workDir = File(tempFolder.root, "zs1-work"),
                format = OciTarExtractor.ArchiveFormat.PLAIN_ROOTFS
            )
        }

        val absArchive = tempFolder.newFile("abs.tar.xz")
        writeTarXz(absArchive, listOf(TarEntrySpec.file("/etc/evil.txt", "pwned", 0x1A4)))
        assertThrowsSecurityException {
            OciTarExtractor().extract(
                archiveFile = absArchive,
                targetRootfsDir = tempFolder.newFolder("zs2"),
                workDir = File(tempFolder.root, "zs2-work"),
                format = OciTarExtractor.ArchiveFormat.PLAIN_ROOTFS
            )
        }
    }

    @Test
    fun ociTarExtractor_blocksSymlinkEscapeDuringWrite() {
        val symlinkEscapeArchive = tempFolder.newFile("symescape.tar.xz")
        writeTarXz(
            symlinkEscapeArchive,
            listOf(
                TarEntrySpec.symlink("escape", "../../../tmp/outside"),
                TarEntrySpec.file("escape/evil.txt", "pwned", 0x1A4)
            )
        )
        assertThrowsSecurityException {
            OciTarExtractor().extract(
                archiveFile = symlinkEscapeArchive,
                targetRootfsDir = tempFolder.newFolder("se1"),
                workDir = File(tempFolder.root, "se1-work"),
                format = OciTarExtractor.ArchiveFormat.PLAIN_ROOTFS
            )
        }
    }

    @Test
    fun rootfsManager_syncsNetworkReplacesSymlinkMachineIdAndBootstrapScripts() {
        val filesDir = tempFolder.newFolder("mgr_files")
        val paths = RuntimePaths.fromFilesDir(filesDir)
        val manager = FedoraRootfsManager(paths)
        val rootfs = paths.rootfsDir
        val etc = File(rootfs, "etc").apply { mkdirs() }

        // Create dangling Fedora systemd-resolved symlink
        Files.createSymbolicLink(File(etc, "resolv.conf").toPath(), Paths.get("../run/systemd/resolve/stub-resolv.conf"))

        manager.syncNetworkConfig(rootfs, listOf("1.1.1.1", "invalid dns\nnameserver 6.6.6.6", "8.8.8.8"))
        val resolv = File(etc, "resolv.conf")
        assertFalse(Files.isSymbolicLink(resolv.toPath()))
        val resolvText = resolv.readText()
        assertTrue(resolvText.contains("nameserver 1.1.1.1"))
        assertTrue(resolvText.contains("nameserver 8.8.8.8"))
        assertFalse(resolvText.contains("6.6.6.6"))
        assertTrue(File(etc, "hosts").readText().contains("127.0.0.1 localhost"))

        val firstId = manager.ensureMachineId(rootfs)
        assertEquals(32, firstId.length)
        assertEquals(firstId, manager.ensureMachineId(rootfs))

        val written = manager.copyBootstrapScripts(
            rootfs,
            mapOf("fedora_bootstrap.sh" to "#!/bin/sh\r\necho ok\r\n".toByteArray(Charsets.UTF_8))
        )
        assertEquals(1, written.size)
        assertFalse(written.first().readText().contains("\r\n"))
        assertTrue(written.first().canExecute())
    }

    @Test
    fun runtimePaths_rejectsUnsafeArchiveNames() {
        val paths = RuntimePaths.fromFilesDir(tempFolder.newFolder("rp"))
        try {
            paths.downloadArchiveFile("../evil.tar.xz")
            fail("Expected IllegalArgumentException for unsafe archive name")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun runtimeScriptStore_seedsUpdatesBacksUpRejectsTraversalAndHashes() {
        val filesDir = tempFolder.newFolder("ss_files")
        val paths = RuntimePaths.fromFilesDir(filesDir)
        paths.ensureDirectories()
        paths.rootfsDir.mkdirs()
        val store = RuntimeScriptStore(paths)

        val seeded = store.seedFromDefaults(
            mapOf(
                "install_xfce4.sh" to "#!/bin/bash\r\necho v1\r\n".toByteArray(Charsets.UTF_8),
                "../evil.sh" to "#!/bin/bash\n".toByteArray(Charsets.UTF_8)
            )
        )
        assertEquals(listOf("install_xfce4.sh"), seeded)
        assertEquals(listOf("install_xfce4.sh"), store.listScripts())
        assertEquals("#!/bin/bash\necho v1\n", store.readScript("install_xfce4.sh").getOrThrow())

        val update = store.updateScript(
            scriptName = "install_xfce4.sh",
            content = "#!/bin/bash\r\necho v2\r\n",
            rootfsDir = paths.rootfsDir
        ).getOrThrow()
        assertTrue(update.syncedToRootfs)
        assertTrue(update.backupPath != null && File(update.backupPath!!).isFile)
        assertEquals(
            "#!/bin/bash\necho v2\n",
            File(paths.rootfsDir, "${RuntimePaths.GUEST_BOOTSTRAP_REL_PATH}/install_xfce4.sh").readText()
        )

        assertTrue(store.updateScript("../escape.sh", "bad").isFailure)
        assertTrue(store.readScript("notes.txt").isFailure)

        val hashes = store.computeScriptHashes()
        assertEquals(16, hashes["install_xfce4.sh"]?.length)
    }

    private fun hasFlagPair(argv: List<String>, flag: String, value: String): Boolean {
        for (i in 0 until argv.size - 1) {
            if (argv[i] == flag && argv[i + 1] == value) return true
        }
        return false
    }

    private fun assertThrowsSecurityException(block: () -> Unit) {
        try {
            block()
            fail("Expected SecurityException")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    private class RecordingPosixFsOps : OciTarExtractor.PosixFsOps {
        private val delegate = OciTarExtractor.DefaultPosixFsOps()
        val chmods = mutableListOf<Pair<String, Int>>()

        override fun chmod(path: File, mode: Int) {
            chmods += path.absolutePath to mode
            // Apply rwx bits only on JVM host without failing on setuid
            delegate.chmod(path, mode and 0x1FF)
        }

        override fun symlink(target: String, linkPath: File) = delegate.symlink(target, linkPath)
        override fun hardLink(target: File, linkPath: File) = delegate.hardLink(target, linkPath)
        override fun isSymbolicLink(path: File): Boolean = delegate.isSymbolicLink(path)
        override fun readLink(path: File): String? = delegate.readLink(path)
    }

    private sealed class TarEntrySpec(val name: String, val mode: Int) {
        class Dir(name: String, mode: Int) : TarEntrySpec(name, mode)
        class Regular(name: String, val data: ByteArray, mode: Int) : TarEntrySpec(name, mode)
        class Symlink(name: String, val target: String) : TarEntrySpec(name, 0x1FF)

        companion object {
            fun dir(name: String, mode: Int) = Dir(name, mode)
            fun file(name: String, text: String, mode: Int) = Regular(name, text.toByteArray(Charsets.UTF_8), mode)
            fun file(name: String, data: ByteArray, mode: Int) = Regular(name, data, mode)
            fun symlink(name: String, target: String) = Symlink(name, target)
        }
    }

    private fun buildGzippedTar(entries: List<TarEntrySpec>): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gz ->
            TarArchiveOutputStream(gz).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                writeTarEntries(tar, entries)
            }
        }
        return baos.toByteArray()
    }

    private fun writeTarXz(outputFile: File, entries: List<TarEntrySpec>) {
        FileOutputStream(outputFile).use { fos ->
            XZOutputStream(fos, LZMA2Options(1)).use { xz ->
                TarArchiveOutputStream(xz).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    writeTarEntries(tar, entries)
                }
            }
        }
    }

    private fun writeTarEntries(tar: TarArchiveOutputStream, entries: List<TarEntrySpec>) {
        for (spec in entries) {
            when (spec) {
                is TarEntrySpec.Dir -> {
                    val name = if (spec.name.endsWith("/")) spec.name else "${spec.name}/"
                    val entry = TarArchiveEntry(name)
                    entry.mode = spec.mode
                    tar.putArchiveEntry(entry)
                    tar.closeArchiveEntry()
                }
                is TarEntrySpec.Regular -> {
                    val entry = TarArchiveEntry(spec.name, true)
                    entry.size = spec.data.size.toLong()
                    entry.mode = spec.mode
                    tar.putArchiveEntry(entry)
                    tar.write(spec.data)
                    tar.closeArchiveEntry()
                }
                is TarEntrySpec.Symlink -> {
                    val entry = TarArchiveEntry(spec.name, TarArchiveEntry.LF_SYMLINK)
                    entry.linkName = spec.target
                    entry.mode = spec.mode
                    tar.putArchiveEntry(entry)
                    tar.closeArchiveEntry()
                }
            }
        }
        tar.finish()
    }
}
