package org.fedoraflow.core.runtime

import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Mode B (Universal PRoot) execution engine.
 *
 * Prepares SONAME compatibility symlinks (`libtalloc.so.2 -> libtalloc.so`,
 * `libexpat.so.1 -> libexpat.so`) in `filesDir/runtime/lib`, syncs DNS/hosts/machine-id,
 * launches bundled `libproot.so`, streams stdout/stderr, manages clean SIGTERM shutdown + orphan
 * cleanup, and feeds exit code `137`/`9` events into [PhantomProcessMonitor].
 */
class ProotEngine(
    private val paths: RuntimePaths,
    private val rootfsManager: FedoraRootfsManager = FedoraRootfsManager(paths),
    private val phantomProcessMonitor: PhantomProcessMonitor = PhantomProcessMonitor(),
    private val fsOps: OciTarExtractor.PosixFsOps = OciTarExtractor.DefaultPosixFsOps()
) {
    private val activeProcess = AtomicReference<Process?>(null)

    private val _stdoutFlow = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val stdoutFlow: SharedFlow<String> = _stdoutFlow.asSharedFlow()

    private val _lastPhantomAssessment = MutableStateFlow<PhantomProcessMonitor.PhantomProcessAssessment?>(null)
    val lastPhantomAssessment: StateFlow<PhantomProcessMonitor.PhantomProcessAssessment?> =
        _lastPhantomAssessment.asStateFlow()

    data class ProcessExitEvent(
        val exitCode: Int,
        val phantomAssessment: PhantomProcessMonitor.PhantomProcessAssessment,
        val durationMs: Long
    )

    /**
     * Creates or refreshes required SONAME compatibility symlinks in [runtimeLibDir] pointing to
     * bundled `.so` files in [nativeLibraryDir].
     */
    fun prepareRuntimeLibraries(
        nativeLibraryDir: File,
        runtimeLibDir: File = paths.runtimeLibDir
    ): Map<String, File> {
        if (!runtimeLibDir.exists() && !runtimeLibDir.mkdirs()) {
            throw IOException("Failed to create runtime/lib directory: ${runtimeLibDir.absolutePath}")
        }
        val created = linkedMapOf<String, File>()
        for ((soname, bundledName) in SONAME_SYMLINKS) {
            val target = File(nativeLibraryDir, bundledName)
            if (!target.exists()) continue
            val linkFile = File(runtimeLibDir, soname)
            ensureSymlink(target.absolutePath, linkFile)
            created[soname] = linkFile
        }
        return created
    }

    /**
     * Prepares runtime directories, socket permissions, SONAME symlinks, and guest network config.
     */
    fun prepareEnvironment(
        nativeLibraryDir: File,
        dnsServers: List<String> = FedoraRootfsManager.DEFAULT_DNS_SERVERS
    ) {
        paths.ensureDirectories()
        runCatching { fsOps.chmod(paths.tmpDir, MODE_1777) }
        runCatching { fsOps.chmod(paths.x11UnixDir(), MODE_1777) }
        runCatching { fsOps.chmod(paths.shmFallbackDir, MODE_1777) }
        prepareRuntimeLibraries(nativeLibraryDir, paths.runtimeLibDir)

        if (paths.rootfsDir.isDirectory) {
            rootfsManager.ensureMountPoints(paths.rootfsDir)
            rootfsManager.syncNetworkConfig(paths.rootfsDir, dnsServers)
            rootfsManager.ensureMachineId(paths.rootfsDir)
        }
    }

    fun isRunning(): Boolean = activeProcess.get()?.isAlive == true

    /** Best-effort PID extraction for diagnostics/AI tool inspection without requiring API 33+. */
    fun activePid(): Long? {
        val proc = activeProcess.get() ?: return null
        if (!proc.isAlive) return null
        return runCatching {
            val field = proc.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            (field.get(proc) as? Number)?.toLong()
        }.getOrNull()
    }

    /**
     * Launches a long-lived PRoot session (e.g. desktop session or interactive shell).
     */
    fun start(
        spec: ProotCommandBuilder.ProotLaunchSpec,
        sdkInt: Int,
        shizukuInstalled: Boolean = false,
        dnsServers: List<String> = FedoraRootfsManager.DEFAULT_DNS_SERVERS,
        onOutputLine: (String) -> Unit = {},
        onExit: ((ProcessExitEvent) -> Unit)? = null
    ): ProotCommandBuilder.ProotCommand {
        val resolvedSpec = sanitizeHostMounts(spec)
        prepareEnvironment(resolvedSpec.nativeLibraryDir, dnsServers)
        verifyProotBinaries(resolvedSpec.nativeLibraryDir)

        val command = ProotCommandBuilder.build(resolvedSpec)
        val process = startProcess(command)
        if (!activeProcess.compareAndSet(null, process)) {
            process.destroyForcibly()
            throw IllegalStateException("A PRoot session is already active")
        }

        val startMs = System.currentTimeMillis()
        val tailLines = ArrayDeque<String>(TAIL_BUFFER_LIMIT)

        Thread({
            try {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        synchronized(tailLines) {
                            if (tailLines.size >= TAIL_BUFFER_LIMIT) tailLines.removeFirst()
                            tailLines.addLast(line)
                        }
                        _stdoutFlow.tryEmit(line)
                        onOutputLine(line)
                    }
                }
            } catch (_: Throwable) {
                // Stream closed during shutdown.
            } finally {
                val exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
                activeProcess.compareAndSet(process, null)
                val snapshot = synchronized(tailLines) { tailLines.toList() }
                val assessment = phantomProcessMonitor.recordExit(
                    exitCode = exitCode,
                    recentLogLines = snapshot,
                    sdkInt = sdkInt,
                    shizukuInstalled = shizukuInstalled
                )
                _lastPhantomAssessment.value = assessment
                val event = ProcessExitEvent(
                    exitCode = exitCode,
                    phantomAssessment = assessment,
                    durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                )
                onExit?.invoke(event)
            }
        }, "fedoraflow-proot-io").apply { isDaemon = true }.start()

        return command
    }

    /**
     * Runs a one-shot PRoot command (e.g. bootstrap or desktop installation) and returns its exit code.
     * Supports structured coroutine cancellation by terminating the child process cleanly.
     */
    suspend fun runCommand(
        spec: ProotCommandBuilder.ProotLaunchSpec,
        sdkInt: Int,
        shizukuInstalled: Boolean = false,
        dnsServers: List<String> = FedoraRootfsManager.DEFAULT_DNS_SERVERS,
        timeoutMs: Long? = null,
        onOutputLine: (String) -> Unit = {}
    ): Int = withContext(Dispatchers.IO) {
        val resolvedSpec = sanitizeHostMounts(spec)
        prepareEnvironment(resolvedSpec.nativeLibraryDir, dnsServers)
        verifyProotBinaries(resolvedSpec.nativeLibraryDir)

        val command = ProotCommandBuilder.build(resolvedSpec)
        val process = startProcess(command)
        val tailLines = ArrayDeque<String>(TAIL_BUFFER_LIMIT)

        try {
            val readerThread = Thread({
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            synchronized(tailLines) {
                                if (tailLines.size >= TAIL_BUFFER_LIMIT) tailLines.removeFirst()
                                tailLines.addLast(line)
                            }
                            _stdoutFlow.tryEmit(line)
                            onOutputLine(line)
                        }
                    }
                }
            }, "fedoraflow-proot-cmd-io").apply {
                isDaemon = true
                start()
            }

            val exitCode = suspendCancellableCoroutine<Int> { cont ->
                cont.invokeOnCancellation {
                    terminateProcess(process, GRACEFUL_STOP_MS)
                }
                val waiter = Thread({
                    val finished = if (timeoutMs != null && timeoutMs > 0L) {
                        process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                    } else {
                        process.waitFor()
                        true
                    }
                    if (!finished) {
                        terminateProcess(process, GRACEFUL_STOP_MS)
                    }
                    readerThread.join(1_500L)
                    val code = if (finished) process.exitValue() else EXIT_CODE_TIMEOUT
                    if (cont.isActive) {
                        cont.resume(code)
                    }
                }, "fedoraflow-proot-wait").apply { isDaemon = true }
                waiter.start()
            }

            val snapshot = synchronized(tailLines) { tailLines.toList() }
            val assessment = phantomProcessMonitor.recordExit(
                exitCode = exitCode,
                recentLogLines = snapshot,
                sdkInt = sdkInt,
                shizukuInstalled = shizukuInstalled
            )
            _lastPhantomAssessment.value = assessment
            exitCode
        } catch (ce: CancellationException) {
            terminateProcess(process, GRACEFUL_STOP_MS)
            throw ce
        }
    }

    /**
     * Gracefully terminates the running PRoot session (SIGTERM -> wait -> SIGKILL) and cleans
     * stale `proot-*` scratch files without removing active bridge sockets.
     */
    suspend fun stop(gracefulTimeoutMs: Long = GRACEFUL_STOP_MS) = withContext(Dispatchers.IO) {
        val process = activeProcess.getAndSet(null)
        if (process != null) {
            terminateProcess(process, gracefulTimeoutMs)
        }
        cleanupStaleProotScratchFiles()
    }

    private fun startProcess(command: ProotCommandBuilder.ProotCommand): Process {
        val builder = ProcessBuilder(command.argv)
            .directory(command.workingDirectory)
            .redirectErrorStream(true)
        val env = builder.environment()
        env.clear()
        env.putAll(command.environment)
        return builder.start()
    }

    private fun verifyProotBinaries(nativeLibraryDir: File) {
        val proot = File(nativeLibraryDir, ProotCommandBuilder.PROOT_BINARY_NAME)
        val loader = File(nativeLibraryDir, ProotCommandBuilder.PROOT_LOADER_NAME)
        if (!proot.isFile) {
            throw IOException("Missing bundled PRoot binary: ${proot.absolutePath}")
        }
        if (!loader.isFile) {
            throw IOException("Missing bundled PRoot loader: ${loader.absolutePath}")
        }
        if (!proot.canExecute()) {
            runCatching { proot.setExecutable(true, false) }
        }
        if (!loader.canExecute()) {
            runCatching { loader.setExecutable(true, false) }
        }
    }

    private fun sanitizeHostMounts(spec: ProotCommandBuilder.ProotLaunchSpec): ProotCommandBuilder.ProotLaunchSpec {
        val devShm = File(spec.devShmHostPath)
        val resolvedDevShm = if (devShm.exists()) spec.devShmHostPath else paths.shmFallbackDir.absolutePath
        val downloads = spec.androidDownloadsDir?.takeIf { it.exists() && it.canRead() }
        val documents = spec.androidDocumentsDir?.takeIf { it.exists() && it.canRead() }
        return spec.copy(
            devShmHostPath = resolvedDevShm,
            androidDownloadsDir = downloads,
            androidDocumentsDir = documents
        )
    }

    private fun ensureSymlink(targetPath: String, linkFile: File) {
        val linkPath = linkFile.toPath()
        if (Files.isSymbolicLink(linkPath)) {
            val currentTarget = runCatching { Files.readSymbolicLink(linkPath).toString() }.getOrNull()
            if (currentTarget == targetPath) return
            Files.deleteIfExists(linkPath)
        } else if (Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS)) {
            OciTarExtractor.deleteRecursivelyNoFollow(linkFile)
        }
        Files.createSymbolicLink(linkPath, Paths.get(targetPath))
    }

    private fun terminateProcess(process: Process, gracefulTimeoutMs: Long) {
        if (!process.isAlive) return
        process.destroy()
        val exited = runCatching {
            process.waitFor(gracefulTimeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!exited && process.isAlive) {
            process.destroyForcibly()
            runCatching { process.waitFor(1_500L, TimeUnit.MILLISECONDS) }
        }
    }

    private fun cleanupStaleProotScratchFiles() {
        val entries = paths.tmpDir.listFiles() ?: return
        for (entry in entries) {
            val name = entry.name
            if (name.startsWith("proot-") || name.startsWith("prooted-")) {
                runCatching { OciTarExtractor.deleteRecursivelyNoFollow(entry) }
            }
        }
    }

    companion object {
        const val GRACEFUL_STOP_MS = 3_000L
        const val EXIT_CODE_TIMEOUT = 124
        private const val TAIL_BUFFER_LIMIT = 64
        private const val MODE_0700 = 0x1C0
        private const val MODE_1777 = 0x3FF

        val SONAME_SYMLINKS: Map<String, String> = linkedMapOf(
            "libtalloc.so.2" to "libtalloc.so",
            "libexpat.so.1" to "libexpat.so"
        )
    }
}
