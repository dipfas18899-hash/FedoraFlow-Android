package org.fedoraflow.core.display

import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.GpuStack
import java.io.File

/**
 * Resolved X11 display and GPU driver launch configuration produced from a [DriverManifest]
 * and an optional user [GpuStack] override.
 */
data class DisplayLaunchConfig(
    val effectiveStack: GpuStack,
    val overrideApplied: Boolean,
    val envVars: Map<String, String>,
    val x11Args: List<String>,
    val vulkanIcdPath: String?,
    val legacyDrawingEnabled: Boolean,
    val forceBgraEnabled: Boolean,
    val disableDri3Enabled: Boolean,
    val diagnosticSummary: String
)

/**
 * Translates hardware-derived [DriverManifest] entries and optional user [GpuStack] overrides
 * into concrete Mesa / Gallium / Turnip / Zink / VirGL+ANGLE / LLVMpipe environment variables
 * and embedded `:lorie` X11 server flags.
 *
 * All functions are pure Kotlin (with injectable file existence checks) so they can be
 * thoroughly unit tested on the host JVM.
 */
object GpuAcceleratorConfig {

    const val DEFAULT_DISPLAY_NUMBER = 0
    const val DEFAULT_VIRGL_SOCKET = "/tmp/.virgl_test"

    /**
     * Ordered fallback locations for Mesa Turnip / Freedreno Vulkan ICD JSON manifests
     * across Fedora ARM64, Termux, and bundled app runtime layouts.
     */
    val TURNIP_ICD_CANDIDATES: List<String> = listOf(
        "/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json",
        "/usr/share/vulkan/icd.d/freedreno_icd.json",
        "/usr/lib64/vulkan/icd.d/freedreno_icd.aarch64.json",
        "/data/data/com.termux/files/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json",
        "/data/data/com.termux/files/usr/share/vulkan/icd.d/freedreno_icd.json"
    )

    /**
     * Ordered fallback locations for ANGLE / VirGL / wrapper Vulkan ICD JSON manifests
     * used on Mali and non-Turnip GPUs.
     */
    val VIRGL_ANGLE_ICD_CANDIDATES: List<String> = listOf(
        "/usr/share/vulkan/icd.d/angle_icd.aarch64.json",
        "/usr/share/vulkan/icd.d/angle_icd.json",
        "/usr/share/vulkan/icd.d/wrapper_icd.aarch64.json",
        "/usr/share/vulkan/icd.d/wrapper_icd.json",
        "/usr/share/vulkan/icd.d/virtio_icd.aarch64.json",
        "/usr/share/vulkan/icd.d/lvp_icd.aarch64.json",
        "/data/data/com.termux/files/usr/share/vulkan/icd.d/angle_icd.aarch64.json",
        "/data/data/com.termux/files/usr/share/vulkan/icd.d/wrapper_icd.aarch64.json"
    )

    /**
     * Optional Vulkan wrapper ICD path candidates for software fallback (`lavapipe` if installed).
     */
    val LLVMPIPE_ICD_CANDIDATES: List<String> = listOf(
        "/usr/share/vulkan/icd.d/lvp_icd.aarch64.json",
        "/usr/share/vulkan/icd.d/lvp_icd.json"
    )

    /**
     * Environment variables cleared before applying a target [GpuStack] so fallback transitions
     * (e.g., Turnip/Zink -> LLVMpipe) never inherit stale contradictory driver settings.
     */
    private val MANAGED_GPU_ENV_KEYS: Set<String> = setOf(
        "GALLIUM_DRIVER",
        "MESA_LOADER_DRIVER_OVERRIDE",
        "TU_DEBUG",
        "MESA_VK_WSI_PRESENT_MODE",
        "ZINK_DESCRIPTORS",
        "VK_ICD_FILENAMES",
        "VK_DRIVER_FILES",
        "VTEST_SOCKET_NAME",
        "EGL_PLATFORM",
        "ANGLE_DEFAULT_PLATFORM",
        "MESA_VK_IGNORE_CONFORMANCE_WARNING",
        "LIBGL_ALWAYS_SOFTWARE",
        "LP_NUM_THREADS"
    )

    /**
     * Builds a complete [DisplayLaunchConfig] from [manifest] and optional overrides.
     */
    fun resolve(
        manifest: DriverManifest,
        gpuOverride: GpuStack? = null,
        forceBgra: Boolean = false,
        legacyDrawing: Boolean = false,
        disableDri3: Boolean? = null,
        displayNumber: Int = DEFAULT_DISPLAY_NUMBER,
        sharedTmpDir: String? = null,
        xkbConfigRoot: String? = null,
        customIcdCandidates: List<String> = emptyList(),
        fileExists: (String) -> Boolean = { path -> File(path).isFile }
    ): DisplayLaunchConfig {
        val effectiveStack = gpuOverride ?: manifest.gpuStack
        val overrideApplied = gpuOverride != null && gpuOverride != manifest.gpuStack
        val resolvedIcd = discoverVulkanIcd(
            stack = effectiveStack,
            customCandidates = customIcdCandidates,
            baseEnv = manifest.envVars,
            fileExists = fileExists
        )
        val envVars = buildEnvVars(
            stack = effectiveStack,
            preferredThreads = manifest.preferredThreads,
            baseEnv = manifest.envVars,
            displayNumber = displayNumber,
            sharedTmpDir = sharedTmpDir,
            xkbConfigRoot = xkbConfigRoot,
            vulkanIcdPath = resolvedIcd
        )

        val baseForceBgra = forceBgra || manifest.x11Args.contains("-force-bgra")
        val baseLegacyDrawing = legacyDrawing || manifest.x11Args.contains("-legacy-drawing")
        val effectiveDisableDri3 = disableDri3
            ?: (effectiveStack == GpuStack.LLVMPIPE || manifest.x11Args.contains("-disable-dri3"))

        val x11Args = buildX11Args(
            displayNumber = displayNumber,
            forceBgra = baseForceBgra,
            legacyDrawing = baseLegacyDrawing,
            disableDri3 = effectiveDisableDri3,
            baseArgs = manifest.x11Args
        )

        val icdNote = when {
            resolvedIcd != null -> "ICD=$resolvedIcd"
            effectiveStack == GpuStack.LLVMPIPE -> "software-rasterizer"
            else -> "ICD=system-default"
        }
        val overrideNote = if (overrideApplied) " (override from ${manifest.gpuStack.name})" else ""
        val diagnostic = "Stack=${effectiveStack.name}$overrideNote, $icdNote, args=${x11Args.joinToString(" ")}"

        return DisplayLaunchConfig(
            effectiveStack = effectiveStack,
            overrideApplied = overrideApplied,
            envVars = envVars,
            x11Args = x11Args,
            vulkanIcdPath = resolvedIcd,
            legacyDrawingEnabled = baseLegacyDrawing,
            forceBgraEnabled = baseForceBgra,
            disableDri3Enabled = effectiveDisableDri3,
            diagnosticSummary = diagnostic
        )
    }

    /**
     * Resolves the first existing Vulkan ICD JSON path for [stack], checking [customCandidates]
     * first, then any existing manifest path from [baseEnv], then standard distro/Termux paths.
     */
    fun discoverVulkanIcd(
        stack: GpuStack,
        customCandidates: List<String> = emptyList(),
        baseEnv: Map<String, String> = emptyMap(),
        fileExists: (String) -> Boolean = { path -> File(path).isFile }
    ): String? {
        val envCandidates = buildList {
            baseEnv["VK_DRIVER_FILES"]?.split(':')?.filter { it.isNotBlank() }?.let(::addAll)
            baseEnv["VK_ICD_FILENAMES"]?.split(':')?.filter { it.isNotBlank() }?.let(::addAll)
        }
        val stackDefaults = when (stack) {
            GpuStack.TURNIP_ZINK -> TURNIP_ICD_CANDIDATES
            GpuStack.VIRGL_ANGLE -> VIRGL_ANGLE_ICD_CANDIDATES
            GpuStack.LLVMPIPE -> LLVMPIPE_ICD_CANDIDATES
        }
        // Only trust baseEnv ICDs when keeping matching stack semantics; otherwise prefer
        // customCandidates and stackDefaults to avoid pointing Turnip at ANGLE or vice versa.
        val candidates = (customCandidates + stackDefaults + envCandidates.filter { path ->
            matchesStackIcdHint(stack, path)
        }).distinct()

        return candidates.firstOrNull { path ->
            path.isNotBlank() && runCatching { fileExists(path) }.getOrDefault(false)
        }
    }

    private fun matchesStackIcdHint(stack: GpuStack, path: String): Boolean {
        val lower = path.lowercase()
        return when (stack) {
            GpuStack.TURNIP_ZINK -> lower.contains("freedreno") || lower.contains("turnip")
            GpuStack.VIRGL_ANGLE -> lower.contains("angle") || lower.contains("wrapper") || lower.contains("virtio")
            GpuStack.LLVMPIPE -> lower.contains("lvp") || lower.contains("lavapipe")
        }
    }

    /**
     * Builds the environment map for [stack], clearing conflicting variables inherited from [baseEnv].
     */
    fun buildEnvVars(
        stack: GpuStack,
        preferredThreads: Int,
        baseEnv: Map<String, String> = emptyMap(),
        displayNumber: Int = DEFAULT_DISPLAY_NUMBER,
        sharedTmpDir: String? = null,
        xkbConfigRoot: String? = null,
        vulkanIcdPath: String? = null
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        for ((key, value) in baseEnv) {
            if (key !in MANAGED_GPU_ENV_KEYS) {
                env[key] = value
            }
        }

        val safeDisplay = displayNumber.coerceAtLeast(0)
        env["DISPLAY"] = ":$safeDisplay"
        if (!sharedTmpDir.isNullOrBlank()) {
            env["TMPDIR"] = sharedTmpDir
        }
        if (!xkbConfigRoot.isNullOrBlank()) {
            env["XKB_CONFIG_ROOT"] = xkbConfigRoot
        }

        when (stack) {
            GpuStack.TURNIP_ZINK -> {
                env["GALLIUM_DRIVER"] = "zink"
                env["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
                env["TU_DEBUG"] = "noconform"
                env["MESA_VK_WSI_PRESENT_MODE"] = "mailbox"
                env["ZINK_DESCRIPTORS"] = "lazy"
                if (!vulkanIcdPath.isNullOrBlank()) {
                    env["VK_ICD_FILENAMES"] = vulkanIcdPath
                    env["VK_DRIVER_FILES"] = vulkanIcdPath
                }
            }

            GpuStack.VIRGL_ANGLE -> {
                env["GALLIUM_DRIVER"] = "virpipe"
                env["LIBGL_ALWAYS_SOFTWARE"] = "0"
                env["VTEST_SOCKET_NAME"] = baseEnv["VTEST_SOCKET_NAME"]
                    ?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_VIRGL_SOCKET
                env["EGL_PLATFORM"] = "x11"
                env["ANGLE_DEFAULT_PLATFORM"] = "vulkan"
                env["MESA_VK_WSI_PRESENT_MODE"] = "fifo"
                env["MESA_VK_IGNORE_CONFORMANCE_WARNING"] = "1"
                env["LIBGL_DRI3_DISABLE"] = "1"
                if (!vulkanIcdPath.isNullOrBlank()) {
                    env["VK_ICD_FILENAMES"] = vulkanIcdPath
                    env["VK_DRIVER_FILES"] = vulkanIcdPath
                }
            }

            GpuStack.LLVMPIPE -> {
                val threads = preferredThreads.coerceIn(1, 16)
                env["LIBGL_ALWAYS_SOFTWARE"] = "1"
                env["GALLIUM_DRIVER"] = "llvmpipe"
                env["MESA_LOADER_DRIVER_OVERRIDE"] = "llvmpipe"
                env["LIBGL_DRI3_DISABLE"] = "1"
                env["LP_NUM_THREADS"] = threads.toString()
                if (!vulkanIcdPath.isNullOrBlank()) {
                    env["VK_ICD_FILENAMES"] = vulkanIcdPath
                    env["VK_DRIVER_FILES"] = vulkanIcdPath
                }
            }
        }

        return env
    }

    /**
     * Builds deduplicated X11 server CLI arguments supported by vendored `:lorie`'s
     * `InitOutput.c` (`-force-bgra`, `-legacy-drawing`, `-disable-dri3`, `-tag`, etc.).
     */
    fun buildX11Args(
        displayNumber: Int = DEFAULT_DISPLAY_NUMBER,
        forceBgra: Boolean = false,
        legacyDrawing: Boolean = false,
        disableDri3: Boolean = false,
        baseArgs: List<String> = emptyList(),
        documentTag: String? = null
    ): List<String> {
        val args = ArrayList<String>()
        val displayArg = ":${displayNumber.coerceAtLeast(0)}"
        args += displayArg

        fun addFlagIfMissing(flag: String) {
            if (flag !in args) {
                args += flag
            }
        }

        addFlagIfMissing("-ac")
        addFlagIfMissing("-br")

        // Preserve extra valid flags from baseArgs while avoiding duplicate display tokens or
        // toggling flags managed directly by explicit parameters below.
        var i = 0
        while (i < baseArgs.size) {
            val token = baseArgs[i]
            when {
                token.matches(Regex(":\\d+")) -> {
                    // Display number is normalized at index 0.
                }
                token == "-force-bgra" || token == "-legacy-drawing" || token == "-disable-dri3" -> {
                    // Controlled explicitly via boolean parameters below.
                }
                token == "-tag" && i + 1 < baseArgs.size -> {
                    if (documentTag.isNullOrBlank() && "-tag" !in args) {
                        args += token
                        args += baseArgs[i + 1]
                    }
                    i++
                }
                else -> addFlagIfMissing(token)
            }
            i++
        }

        if (forceBgra) addFlagIfMissing("-force-bgra")
        if (legacyDrawing) addFlagIfMissing("-legacy-drawing")
        if (disableDri3) addFlagIfMissing("-disable-dri3")
        if (!documentTag.isNullOrBlank()) {
            val existingTagIdx = args.indexOf("-tag")
            if (existingTagIdx >= 0 && existingTagIdx + 1 < args.size) {
                args[existingTagIdx + 1] = documentTag
            } else {
                args += "-tag"
                args += documentTag
            }
        }

        return args
    }
}
