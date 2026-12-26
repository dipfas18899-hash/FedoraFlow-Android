package org.fedoraflow.core.runtime

import java.io.File
import org.fedoraflow.core.model.DriverManifest

/**
 * Pure-JVM builder for PRoot invocations matching `termux/proot-distro` and `Nwokike/proot-distro`
 * conventions.
 *
 * Important isolation guarantee: Android bionic variables (`LD_LIBRARY_PATH`, `PROOT_LOADER`,
 * `PROOT_TMP_DIR`) are applied to the host PRoot process environment, while the Fedora glibc guest
 * starts behind `/usr/bin/env -i` so Android library paths never leak into guest ELF resolution.
 */
object ProotCommandBuilder {
    const val PROOT_BINARY_NAME = "libproot.so"
    const val PROOT_LOADER_NAME = "libproot-loader.so"
    const val DEFAULT_GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    const val DEFAULT_TERM = "xterm-256color"
    const val DEFAULT_LANG = "C.UTF-8"
    const val DEFAULT_DISPLAY = ":0"
    const val DEFAULT_CONTAINER_ID = "proot-distro"

    data class BindMount(
        val hostPath: String,
        val guestPath: String? = null
    ) {
        fun toArg(): String =
            if (!guestPath.isNullOrEmpty() && guestPath != hostPath) {
                "$hostPath:$guestPath"
            } else {
                hostPath
            }
    }

    data class ProotLaunchSpec(
        val nativeLibraryDir: File,
        val paths: RuntimePaths,
        val driverManifest: DriverManifest,
        val guestCommand: List<String>,
        val guestUser: String = "root",
        val guestHome: String = "/root",
        val uid: Int = 0,
        val gid: Int = 0,
        val workingDir: String = "/root",
        val androidDownloadsDir: File? = File(RuntimePaths.DEFAULT_ANDROID_DOWNLOADS_PATH),
        val androidDocumentsDir: File? = File(RuntimePaths.DEFAULT_ANDROID_DOCUMENTS_PATH),
        val devShmHostPath: String = "/dev/shm",
        val extraBindMounts: List<BindMount> = emptyList(),
        val extraEnv: Map<String, String> = emptyMap(),
        val extraProotFlags: List<String> = emptyList(),
        val killOnExit: Boolean = true,
        val link2Symlink: Boolean = true,
        val display: String = DEFAULT_DISPLAY
    )

    data class ProotCommand(
        val executable: String,
        val argv: List<String>,
        val environment: Map<String, String>,
        val guestEnvironment: Map<String, String>,
        val workingDirectory: File
    )

    fun build(spec: ProotLaunchSpec): ProotCommand {
        require(spec.guestCommand.isNotEmpty()) { "guestCommand must not be empty" }

        val prootBinary = File(spec.nativeLibraryDir, PROOT_BINARY_NAME).absolutePath
        val prootLoader = File(spec.nativeLibraryDir, PROOT_LOADER_NAME).absolutePath
        val ldLibraryPath = "${spec.paths.runtimeLibDir.absolutePath}:${spec.nativeLibraryDir.absolutePath}"
        val pulseServer = spec.driverManifest.audioConfig.pulseServer.ifBlank { "tcp:127.0.0.1:4713" }

        val guestEnv = linkedMapOf<String, String>()
        guestEnv["HOME"] = spec.guestHome
        guestEnv["USER"] = spec.guestUser
        guestEnv["LOGNAME"] = spec.guestUser
        guestEnv["TERM"] = DEFAULT_TERM
        guestEnv["LANG"] = DEFAULT_LANG
        guestEnv["PATH"] = DEFAULT_GUEST_PATH
        guestEnv["TMPDIR"] = RuntimePaths.GUEST_TMP_PATH
        guestEnv["XDG_RUNTIME_DIR"] = RuntimePaths.GUEST_XDG_RUNTIME_DIR
        guestEnv["DISPLAY"] = spec.display
        guestEnv["PULSE_SERVER"] = pulseServer

        if (spec.driverManifest.chromiumSandboxDisabled) {
            guestEnv["ELECTRON_DISABLE_SANDBOX"] = "1"
            guestEnv["CHROME_NO_SANDBOX"] = "1"
            guestEnv["CHROMIUM_FLAGS"] = "--no-sandbox"
            guestEnv["QTWEBENGINE_DISABLE_SANDBOX"] = "1"
        }

        // Apply GPU/driver manifest variables while preventing host bionic LD_LIBRARY_PATH leaks.
        for ((key, value) in spec.driverManifest.envVars) {
            if (key != "LD_LIBRARY_PATH" && key != "PROOT_LOADER" && key != "PROOT_TMP_DIR") {
                guestEnv[key] = value
            }
        }

        // Enforce shared X11 tmp/runtime paths regardless of manifest defaults.
        guestEnv["TMPDIR"] = RuntimePaths.GUEST_TMP_PATH
        guestEnv["XDG_RUNTIME_DIR"] = RuntimePaths.GUEST_XDG_RUNTIME_DIR
        guestEnv["DISPLAY"] = spec.display

        // Override Fedora's container=oci so tooling recognizes rootless PRoot properly.
        guestEnv["container"] = DEFAULT_CONTAINER_ID

        // Caller overrides win last (for example llvmpipe fallback switches).
        guestEnv.putAll(spec.extraEnv)

        val hostEnv = linkedMapOf<String, String>()
        hostEnv["PROOT_LOADER"] = prootLoader
        hostEnv["PROOT_TMP_DIR"] = spec.paths.tmpDir.absolutePath
        hostEnv["TMPDIR"] = spec.paths.tmpDir.absolutePath
        hostEnv["LD_LIBRARY_PATH"] = ldLibraryPath
        hostEnv.putAll(guestEnv)

        val argv = mutableListOf<String>()
        argv += prootBinary
        if (spec.link2Symlink) {
            argv += "--link2symlink"
        }
        if (spec.uid == 0 && spec.gid == 0) {
            argv += "-0"
        } else {
            argv += "-i"
            argv += "${spec.uid}:${spec.gid}"
        }
        argv += "-r"
        argv += spec.paths.rootfsDir.absolutePath
        if (spec.killOnExit) {
            argv += "--kill-on-exit"
        }
        spec.extraProotFlags
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.contains('\n') }
            .forEach { argv += it }

        val binds = mutableListOf(
            BindMount("/dev"),
            BindMount("/dev/pts"),
            BindMount(spec.devShmHostPath, "/dev/shm"),
            BindMount("/proc"),
            BindMount("/sys"),
            BindMount(spec.paths.tmpDir.absolutePath, RuntimePaths.GUEST_TMP_PATH)
        )
        spec.androidDownloadsDir?.let { downloads ->
            binds += BindMount(downloads.absolutePath, RuntimePaths.GUEST_DOWNLOADS_MOUNT_PATH)
        }
        spec.androidDocumentsDir?.let { documents ->
            binds += BindMount(documents.absolutePath, RuntimePaths.GUEST_DOCUMENTS_MOUNT_PATH)
        }
        binds += spec.extraBindMounts

        for (mount in binds) {
            argv += "-b"
            argv += mount.toArg()
        }

        argv += "-w"
        argv += spec.workingDir
        argv += "/usr/bin/env"
        argv += "-i"
        for ((key, value) in guestEnv) {
            argv += "$key=$value"
        }
        argv.addAll(spec.guestCommand)

        return ProotCommand(
            executable = prootBinary,
            argv = argv,
            environment = hostEnv,
            guestEnvironment = guestEnv,
            workingDirectory = spec.paths.filesDir
        )
    }
}
