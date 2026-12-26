package org.fedoraflow.core.bridges

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.fedoraflow.core.model.AudioBridgeConfig
import org.fedoraflow.core.model.AudioCapabilities
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.BridgeItemStatus
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/**
 * Manages the bundled PulseAudio daemon (`nativeLibraryDir/libpulseaudio.so`) with:
 * - Version-stamped one-time extraction of `assets/pulseaudio/{lib,modules}/`
 * - SONAME symlink creation from `assets/pulseaudio/soname_map.json`
 * - Automatic AAudio -> OpenSL ES fallback on immediate exit or init failure
 * - TCP localhost health probing with exponential backoff restart
 */
class PulseAudioBridge(
    private val context: Context,
    private val sharedTmpDir: File,
    private val scope: CoroutineScope
) {
    private val _status = MutableStateFlow(
        BridgeItemStatus(
            name = BRIDGE_NAME,
            enabled = true,
            health = BridgeHealth.STOPPED,
            detail = "TCP 127.0.0.1:4713",
            endpoint = "tcp:127.0.0.1:4713"
        )
    )
    val status: StateFlow<BridgeItemStatus> = _status.asStateFlow()

    private val backoff = ExponentialBackoff(initialDelayMs = 500L, maxDelayMs = 15_000L, factor = 2.0)

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var activeBackend: AudioSinkBackend = AudioSinkBackend.AAUDIO

    @Volatile
    private var desiredEnabled: Boolean = true

    private var supervisorJob: Job? = null
    private val lifecycleLock = Any()

    val pulseHomeDir: File get() = File(context.filesDir, "pulseaudio")
    val pulseLibDir: File get() = File(pulseHomeDir, "lib")
    val pulseModulesDir: File get() = File(pulseHomeDir, "modules")
    val pulseSocketFile: File get() = File(sharedTmpDir, "pulse.sock")

    fun start(
        config: AudioBridgeConfig = AudioBridgeConfig(),
        capabilities: AudioCapabilities? = null
    ) {
        synchronized(lifecycleLock) {
            desiredEnabled = true
            supervisorJob?.cancel()
            activeProcess?.destroy()
            activeProcess = null
            backoff.reset()

            val prefersSles = capabilities?.aaudioSupported == false ||
                config.sinkModule == AudioSinkBackend.OPENSL_ES.moduleName
            activeBackend = if (prefersSles) AudioSinkBackend.OPENSL_ES else AudioSinkBackend.AAUDIO

            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = true,
                health = BridgeHealth.STARTING,
                detail = "Preparing PulseAudio (${activeBackend.label})",
                endpoint = "tcp:127.0.0.1:${config.port}"
            )

            supervisorJob = scope.launch(Dispatchers.IO) {
                superviseLoop(config)
            }
        }
    }

    fun stop(enabled: Boolean = false) {
        synchronized(lifecycleLock) {
            desiredEnabled = enabled
            supervisorJob?.cancel()
            supervisorJob = null
            terminateProcess(activeProcess)
            activeProcess = null
            runCatching { pulseSocketFile.delete() }
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = enabled,
                health = BridgeHealth.STOPPED,
                detail = if (enabled) "Stopped" else "Disabled",
                endpoint = _status.value.endpoint
            )
        }
    }

    private suspend fun superviseLoop(config: AudioBridgeConfig) {
        val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
        val paBinary = File(nativeLibDir, "libpulseaudio.so")
        if (!paBinary.exists()) {
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = desiredEnabled,
                health = BridgeHealth.ERROR,
                detail = "Missing libpulseaudio.so in nativeLibraryDir",
                endpoint = "tcp:127.0.0.1:${config.port}"
            )
            return
        }

        val extractionResult = runCatching { ensurePulseAssetsExtracted(nativeLibDir) }
        if (extractionResult.isFailure) {
            val err = extractionResult.exceptionOrNull()?.message ?: "unknown error"
            Log.e(TAG, "Failed extracting PulseAudio assets: $err")
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = desiredEnabled,
                health = BridgeHealth.ERROR,
                detail = "Asset extraction failed: $err",
                endpoint = "tcp:127.0.0.1:${config.port}"
            )
            return
        }

        var aaudioFailedFallback = false

        while (scope.isActive && desiredEnabled) {
            val hasRecordAudio = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

            val paConfig = PulsePaConfig(
                port = config.port,
                authIpAcl = "127.0.0.1",
                unixSocketPath = pulseSocketFile.absolutePath,
                sinkBackend = activeBackend,
                sourceModule = config.sourceModule.ifBlank { "module-sles-source" },
                enableMicSource = hasRecordAudio,
                sampleRateHz = config.sampleRateHz.coerceIn(8000, 192000)
            )

            val defaultPaFile = File(pulseHomeDir, "default.pa")
            val stateDir = File(pulseHomeDir, "state").apply { mkdirs() }
            val runDir = File(pulseHomeDir, "run").apply {
                mkdirs()
                runCatching { Os.chmod(absolutePath, 0b111_000_000) }
            }
            if (!sharedTmpDir.exists()) {
                sharedTmpDir.mkdirs()
            }
            runCatching { pulseSocketFile.delete() }
            defaultPaFile.writeText(PulseConfigGenerator.generateDefaultPa(paConfig))

            val recentLogs = ArrayDeque<String>(MAX_LOG_LINES)
            val startElapsed = SystemClock.elapsedRealtime()
            val process = try {
                launchPulseProcess(
                    paBinary = paBinary,
                    nativeLibDir = nativeLibDir,
                    defaultPaFile = defaultPaFile,
                    stateDir = stateDir,
                    runDir = runDir
                )
            } catch (e: Exception) {
                val delayMs = backoff.nextDelayMs()
                Log.e(TAG, "Failed launching PulseAudio", e)
                _status.value = BridgeItemStatus(
                    name = BRIDGE_NAME,
                    enabled = desiredEnabled,
                    health = BridgeHealth.ERROR,
                    detail = "Launch failed (${e.message}); retrying in ${delayMs}ms",
                    endpoint = "tcp:127.0.0.1:${config.port}"
                )
                delay(delayMs)
                continue
            }

            activeProcess = process
            val logReaderJob = scope.launch(Dispatchers.IO) {
                readProcessLogs(process, recentLogs)
            }

            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = desiredEnabled,
                health = BridgeHealth.STARTING,
                detail = "Starting ${activeBackend.label} sink on 127.0.0.1:${config.port}",
                endpoint = "tcp:127.0.0.1:${config.port}"
            )

            val healthyOnBoot = awaitTcpPort(config.port, STARTUP_PROBE_TIMEOUT_MS, process)
            if (healthyOnBoot) {
                backoff.reset()
                val health = if (aaudioFailedFallback && activeBackend == AudioSinkBackend.OPENSL_ES) {
                    BridgeHealth.DEGRADED
                } else {
                    BridgeHealth.ACTIVE
                }
                val fallbackNote = if (aaudioFailedFallback) " (AAudio fallback)" else ""
                val micNote = if (hasRecordAudio) "mic on" else "mic off (no perm)"
                _status.value = BridgeItemStatus(
                    name = BRIDGE_NAME,
                    enabled = desiredEnabled,
                    health = health,
                    detail = "${activeBackend.label} active$fallbackNote · ${paConfig.sampleRateHz} Hz · $micNote",
                    endpoint = "tcp:127.0.0.1:${config.port}"
                )
            }

            try {
                while (scope.isActive && desiredEnabled && process.isAlive) {
                    delay(HEALTH_PROBE_INTERVAL_MS)
                    if (!process.isAlive) break
                    val reachable = probeTcpPort(config.port, PROBE_SOCKET_TIMEOUT_MS)
                    if (!reachable) {
                        _status.value = BridgeItemStatus(
                            name = BRIDGE_NAME,
                            enabled = desiredEnabled,
                            health = BridgeHealth.DEGRADED,
                            detail = "${activeBackend.label} process running; port ${config.port} unreachable",
                            endpoint = "tcp:127.0.0.1:${config.port}"
                        )
                    } else if (_status.value.health == BridgeHealth.STARTING ||
                        _status.value.detail.contains("unreachable")
                    ) {
                        backoff.reset()
                        val health = if (aaudioFailedFallback) BridgeHealth.DEGRADED else BridgeHealth.ACTIVE
                        val fallbackNote = if (aaudioFailedFallback) " (AAudio fallback)" else ""
                        val micNote = if (hasRecordAudio) "mic on" else "mic off (no perm)"
                        _status.value = BridgeItemStatus(
                            name = BRIDGE_NAME,
                            enabled = desiredEnabled,
                            health = health,
                            detail = "${activeBackend.label} active$fallbackNote · ${paConfig.sampleRateHz} Hz · $micNote",
                            endpoint = "tcp:127.0.0.1:${config.port}"
                        )
                    }
                }
            } catch (e: CancellationException) {
                terminateProcess(process)
                logReaderJob.cancel()
                throw e
            } finally {
                logReaderJob.cancel()
                if (activeProcess === process) {
                    activeProcess = null
                }
            }

            if (!desiredEnabled || !scope.isActive) {
                terminateProcess(process)
                return
            }

            val exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
            val uptimeMs = SystemClock.elapsedRealtime() - startElapsed
            val logSnapshot = synchronized(recentLogs) { recentLogs.toList() }
            val lastLine = logSnapshot.lastOrNull()?.take(120)

            val shouldFallback = activeBackend == AudioSinkBackend.AAUDIO &&
                (uptimeMs < AAUDIO_IMMEDIATE_EXIT_MS || PulseConfigGenerator.looksLikeAAudioFailure(logSnapshot))

            if (shouldFallback) {
                activeBackend = AudioSinkBackend.OPENSL_ES
                aaudioFailedFallback = true
                Log.w(TAG, "AAudio exited (code=$exitCode, uptime=${uptimeMs}ms); switching to OpenSL ES")
                _status.value = BridgeItemStatus(
                    name = BRIDGE_NAME,
                    enabled = desiredEnabled,
                    health = BridgeHealth.DEGRADED,
                    detail = "AAudio failed (code $exitCode); falling back to OpenSL ES",
                    endpoint = "tcp:127.0.0.1:${config.port}"
                )
                delay(FALLBACK_RESTART_DELAY_MS)
                continue
            }

            val delayMs = backoff.nextDelayMs()
            val reason = lastLine?.let { "exit $exitCode: $it" } ?: "exit $exitCode"
            Log.w(TAG, "PulseAudio exited ($reason); restarting in ${delayMs}ms")
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = desiredEnabled,
                health = if (backoff.attempts >= 5) BridgeHealth.ERROR else BridgeHealth.DEGRADED,
                detail = "${activeBackend.label} stopped ($reason); retry in ${delayMs}ms",
                endpoint = "tcp:127.0.0.1:${config.port}"
            )
            delay(delayMs)
        }
    }

    private fun launchPulseProcess(
        paBinary: File,
        nativeLibDir: File,
        defaultPaFile: File,
        stateDir: File,
        runDir: File
    ): Process {
        val cmd = listOf(
            paBinary.absolutePath,
            "--daemonize=no",
            "--exit-idle-time=-1",
            "--dl-search-path=${pulseModulesDir.absolutePath}",
            "-n",
            "-F",
            defaultPaFile.absolutePath
        )
        val builder = ProcessBuilder(cmd)
            .directory(pulseHomeDir)
            .redirectErrorStream(true)

        val env = builder.environment()
        // Avoid LD_PRELOAD unless specifically needed by a device workaround.
        env.remove("LD_PRELOAD")
        env["LD_LIBRARY_PATH"] = "${nativeLibDir.absolutePath}:${pulseLibDir.absolutePath}"
        env["PULSE_STATE_PATH"] = stateDir.absolutePath
        env["PULSE_RUNTIME_PATH"] = runDir.absolutePath
        env["PULSE_DLPATH"] = pulseModulesDir.absolutePath
        env["XDG_RUNTIME_DIR"] = runDir.absolutePath
        env["HOME"] = pulseHomeDir.absolutePath
        env["TMPDIR"] = sharedTmpDir.absolutePath
        return builder.start()
    }

    private fun ensurePulseAssetsExtracted(nativeLibDir: File) {
        val assets = context.assets
        val sonameJson = assets.open("$ASSET_ROOT/soname_map.json").bufferedReader().use { it.readText() }
        val sonameMap = PulseConfigGenerator.parseSonameMap(sonameJson)
        val libAssets = assets.list("$ASSET_ROOT/lib").orEmpty().sorted()
        val moduleAssets = assets.list("$ASSET_ROOT/modules").orEmpty().sorted()

        val stampFile = File(pulseHomeDir, ".extract_stamp")
        val expectedStamp = computeExtractionStamp(sonameJson, libAssets, moduleAssets)

        val alreadyExtracted = stampFile.exists() &&
            stampFile.readText().trim() == expectedStamp &&
            libAssets.all { File(pulseLibDir, it).exists() } &&
            moduleAssets.all { File(pulseModulesDir, it).exists() } &&
            sonameMap.keys.all { linkName ->
                val target = sonameMap.getValue(linkName)
                val targetExists = File(pulseLibDir, target).exists() || File(nativeLibDir, target).exists()
                !targetExists || File(pulseLibDir, linkName).exists()
            }

        if (alreadyExtracted) {
            return
        }

        pulseLibDir.mkdirs()
        pulseModulesDir.mkdirs()

        for (fileName in libAssets) {
            if (!PulseConfigGenerator.isSafeLibraryFileName(fileName)) continue
            copyAssetFile("$ASSET_ROOT/lib/$fileName", File(pulseLibDir, fileName))
        }
        for (fileName in moduleAssets) {
            if (!PulseConfigGenerator.isSafeLibraryFileName(fileName)) continue
            copyAssetFile("$ASSET_ROOT/modules/$fileName", File(pulseModulesDir, fileName))
        }

        for ((linkName, targetName) in sonameMap) {
            val linkFile = File(pulseLibDir, linkName)
            val localTarget = File(pulseLibDir, targetName)
            val nativeTarget = File(nativeLibDir, targetName)
            val linkTarget = when {
                localTarget.exists() -> targetName
                nativeTarget.exists() -> nativeTarget.absolutePath
                else -> {
                    Log.w(TAG, "SONAME target $targetName missing for $linkName; skipping symlink")
                    continue
                }
            }
            if (linkFile.exists() || isSymlink(linkFile)) {
                linkFile.delete()
            }
            Os.symlink(linkTarget, linkFile.absolutePath)
        }

        stampFile.writeText(expectedStamp)
    }

    private fun copyAssetFile(assetPath: String, dest: File) {
        val temp = File(dest.parentFile, "${dest.name}.tmp")
        context.assets.open(assetPath).use { input ->
            temp.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        if (dest.exists()) {
            dest.delete()
        }
        if (!temp.renameTo(dest)) {
            temp.copyTo(dest, overwrite = true)
            temp.delete()
        }
        runCatching { Os.chmod(dest.absolutePath, 0b111_101_101) } // 0755
    }

    private fun isSymlink(file: File): Boolean =
        runCatching { Os.lstat(file.absolutePath).st_mode and 0xF000 == 0xA000 }.getOrDefault(false)

    private fun computeExtractionStamp(
        sonameJson: String,
        libAssets: List<String>,
        moduleAssets: List<String>
    ): String {
        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull()
        val versionCode = pkgInfo?.longVersionCode ?: 0L
        val versionName = pkgInfo?.versionName ?: "dev"
        val hash = ClipboardDeduplicator.sha256Hex(
            "$sonameJson|${libAssets.joinToString(",")}|${moduleAssets.joinToString(",")}"
        ).take(16)
        return "$versionCode:$versionName:$hash"
    }

    private suspend fun awaitTcpPort(port: Int, timeoutMs: Long, process: Process): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (scope.isActive && desiredEnabled && process.isAlive && SystemClock.elapsedRealtime() < deadline) {
            if (probeTcpPort(port, PROBE_SOCKET_TIMEOUT_MS)) {
                return true
            }
            delay(250L)
        }
        return false
    }

    private fun probeTcpPort(port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readProcessLogs(process: Process, ring: ArrayDeque<String>) {
        runCatching {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    Log.d(TAG, "[pa] $line")
                    synchronized(ring) {
                        if (ring.size >= MAX_LOG_LINES) ring.removeFirst()
                        ring.addLast(line)
                    }
                }
            }
        }
    }

    private fun terminateProcess(process: Process?) {
        if (process == null) return
        runCatching {
            process.destroy()
            if (!process.waitFor(800L, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
            }
        }
    }

    companion object {
        const val BRIDGE_NAME = "Audio Bridge (PulseAudio/AAudio)"
        private const val TAG = "PulseAudioBridge"
        private const val ASSET_ROOT = "pulseaudio"
        private const val STARTUP_PROBE_TIMEOUT_MS = 4_000L
        private const val HEALTH_PROBE_INTERVAL_MS = 3_000L
        private const val PROBE_SOCKET_TIMEOUT_MS = 400
        private const val AAUDIO_IMMEDIATE_EXIT_MS = 5_000L
        private const val FALLBACK_RESTART_DELAY_MS = 250L
        private const val MAX_LOG_LINES = 40
    }
}
