package org.fedoraflow.core.runtime

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.util.ArrayDeque

/**
 * Detects Android 12–16+ Phantom Process Killer (PPK) terminations (`exitCode = 137` / `SIGKILL`)
 * and produces actionable ADB / Shizuku remediation guidance.
 */
class PhantomProcessMonitor(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val burstThreshold: Int = DEFAULT_BURST_THRESHOLD,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val killTimestampsMs = ArrayDeque<Long>()

    data class PhantomProcessGuidance(
        val adbCommands: List<String>,
        val combinedAdbHint: String,
        val developerOptionNote: String,
        val shizukuInstalled: Boolean,
        val shizukuPackage: String = SHIZUKU_PACKAGE,
        val shizukuActionText: String?
    )

    data class PhantomProcessAssessment(
        val detected: Boolean,
        val exitCode: Int?,
        val killCountInWindow: Int,
        val isBurst: Boolean,
        val sdkInt: Int,
        val affectedByPpk: Boolean,
        val shizukuInstalled: Boolean,
        val matchedLogHint: String?,
        val summary: String,
        val adbCommands: List<String>
    )

    @Synchronized
    fun recordExit(
        exitCode: Int,
        recentLogLines: List<String> = emptyList(),
        sdkInt: Int,
        shizukuInstalled: Boolean = false
    ): PhantomProcessAssessment {
        val now = clockMs()
        pruneOldKills(now)

        val logHint = inspectLogHint(recentLogLines)
        val isSigkill = exitCode == EXIT_CODE_SIGKILL ||
            exitCode == RAW_SIGNAL_KILL ||
            exitCode == -RAW_SIGNAL_KILL
        val affectedByPpk = sdkInt >= ANDROID_12_SDK

        val detected = isSigkill || (affectedByPpk && logHint != null)
        if (detected) {
            killTimestampsMs.addLast(now)
        }
        val countInWindow = killTimestampsMs.size
        val isBurst = countInWindow >= burstThreshold
        val commands = if (affectedByPpk) DEFAULT_ADB_COMMANDS else emptyList()

        val summary = when {
            !detected -> "Process exited cleanly or without SIGKILL indicator (code $exitCode)."
            isBurst && affectedByPpk ->
                "Repeated SIGKILL bursts ($countInWindow kills in ${windowMs / 1000}s) detected on API $sdkInt. " +
                    "Android Phantom Process Killer is likely terminating Fedora child processes." +
                    if (shizukuInstalled) " Shizuku detected: one-tap mitigation available." else ""
            affectedByPpk ->
                "SIGKILL (exit $exitCode) detected on Android API $sdkInt" +
                    (logHint?.let { " ($it)" } ?: "") +
                    ". Disable Phantom Process Killer via ADB, Developer Options, or Shizuku."
            else ->
                "Process killed with SIGKILL (exit $exitCode) on API $sdkInt (check memory pressure / OOM)."
        }

        return PhantomProcessAssessment(
            detected = detected,
            exitCode = exitCode,
            killCountInWindow = countInWindow,
            isBurst = isBurst,
            sdkInt = sdkInt,
            affectedByPpk = affectedByPpk,
            shizukuInstalled = shizukuInstalled,
            matchedLogHint = logHint,
            summary = summary,
            adbCommands = commands
        )
    }

    @Synchronized
    fun reset() {
        killTimestampsMs.clear()
    }

    fun inspectLogHint(lines: List<String>): String? {
        for (line in lines.asReversed()) {
            val lower = line.lowercase()
            for (marker in PPK_LOG_MARKERS) {
                if (lower.contains(marker)) {
                    return marker
                }
            }
        }
        return null
    }

    fun getGuidance(sdkInt: Int, shizukuInstalled: Boolean): PhantomProcessGuidance {
        val devOptionNote = if (sdkInt >= ANDROID_14_SDK) {
            "On Android 14+ (API $sdkInt), you can also enable Developer Options → " +
                "\"Disable child process restrictions\" without ADB."
        } else {
            "Run the ADB commands once from a computer (persists across reboots)."
        }
        val shizukuAction = if (shizukuInstalled) {
            "Shizuku ($SHIZUKU_PACKAGE) is installed. Grant Shizuku permission to run device_config commands directly."
        } else {
            null
        }
        return PhantomProcessGuidance(
            adbCommands = DEFAULT_ADB_COMMANDS,
            combinedAdbHint = DEFAULT_ADB_COMMANDS.joinToString("\n"),
            developerOptionNote = devOptionNote,
            shizukuInstalled = shizukuInstalled,
            shizukuActionText = shizukuAction
        )
    }

    private fun pruneOldKills(nowMs: Long) {
        val cutoff = nowMs - windowMs
        while (killTimestampsMs.isNotEmpty() && killTimestampsMs.first() < cutoff) {
            killTimestampsMs.removeFirst()
        }
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        const val EXIT_CODE_SIGKILL = 137
        const val RAW_SIGNAL_KILL = 9
        const val ANDROID_12_SDK = 31
        const val ANDROID_14_SDK = 34
        const val DEFAULT_WINDOW_MS = 120_000L
        const val DEFAULT_BURST_THRESHOLD = 2

        const val ADB_DISABLE_PHANTOM_LIMIT =
            "adb shell \"/system/bin/device_config put activity_manager max_phantom_processes 2147483647\""
        const val ADB_PERSIST_SYNC_DISABLED =
            "adb shell \"/system/bin/device_config set_sync_disabled_for_tests persistent\""

        val DEFAULT_ADB_COMMANDS: List<String> = listOf(
            ADB_PERSIST_SYNC_DISABLED,
            ADB_DISABLE_PHANTOM_LIMIT
        )

        private val PPK_LOG_MARKERS = listOf(
            "phantomprocess",
            "phantom process",
            "max_phantom_processes",
            "excessive cpu",
            "signal 9",
            "sigkill",
            "killed by"
        )

        fun isShizukuInstalled(context: Context): Boolean {
            return try {
                val pm = context.packageManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(SHIZUKU_PACKAGE, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(SHIZUKU_PACKAGE, 0)
                }
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            } catch (_: Throwable) {
                false
            }
        }
    }
}
