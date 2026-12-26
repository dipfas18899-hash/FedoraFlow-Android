package org.fedoraflow.core.runtime

import java.io.File
import org.fedoraflow.core.model.DesktopEnvironment

/**
 * Centralized filesystem layout under the Android app's `filesDir`.
 * Pure-JVM so path wiring can be tested without Robolectric.
 */
data class RuntimePaths(
    val filesDir: File
) {
    val rootfsParentDir: File get() = File(filesDir, "rootfs")
    val rootfsDir: File get() = File(rootfsParentDir, "fedora")
    val rootfsStagingDir: File get() = File(rootfsParentDir, ".fedora-staging")
    val rootfsBackupDir: File get() = File(rootfsParentDir, ".fedora-old")
    val ociWorkDir: File get() = File(downloadsDir, ".oci-work")

    /** Shared temporary directory bound to `/tmp` inside the guest for X11/PulseAudio/bridge sockets. */
    val tmpDir: File get() = File(filesDir, "usr/tmp")

    /** Guest `XDG_RUNTIME_DIR` mapped to `/tmp` so X11, D-Bus, and PRoot share one runtime dir. */
    val guestRuntimeSubdir: File get() = tmpDir

    /** Host scratch dir bound to `/dev/shm` only if host `/dev/shm` is unavailable. */
    val shmFallbackDir: File get() = File(tmpDir, "shm")

    /** Sandboxed directory holding editable shell/bootstrap scripts for runtime and AI self-healing. */
    val scriptsDir: File get() = File(filesDir, "scripts")

    /** Automatic backup folder populated before any AI script patch overwrites a file. */
    val scriptsBackupDir: File get() = File(scriptsDir, ".backups")

    /** Directory holding SONAME compatibility symlinks (`libtalloc.so.2`, `libexpat.so.1`). */
    val runtimeLibDir: File get() = File(filesDir, "runtime/lib")

    val configDir: File get() = File(filesDir, "config")
    val deviceProfileFile: File get() = File(configDir, "device_profile.json")
    val driverManifestFile: File get() = File(configDir, "driver_manifest.json")
    val installedMarkerFile: File get() = File(configDir, "rootfs_installed.json")

    val downloadsDir: File get() = File(filesDir, "downloads")

    val avfDir: File get() = File(filesDir, "avf")
    val avfConfigFile: File get() = File(avfDir, "u_boot_vm_config.json")
    val avfBootloaderFile: File get() = File(avfDir, "u-boot.bin")
    val avfDiskImageFile: File get() = File(avfDir, "fedora.img")

    val logsDir: File get() = File(filesDir, "logs")
    val runtimeLogFile: File get() = File(logsDir, "runtime.log")
    val diagnosticsDir: File get() = File(logsDir, "diagnostics")

    // Guest paths inside rootfsDir
    val guestBootstrapDir: File get() = File(rootfsDir, GUEST_BOOTSTRAP_REL_PATH)
    val guestBootstrapMarker: File get() = File(rootfsDir, GUEST_BOOTSTRAP_MARKER_REL_PATH)
    val guestTmpMountPoint: File get() = File(rootfsDir, "tmp")
    val guestAndroidDownloadsMount: File get() = File(rootfsDir, "mnt/android-downloads")
    val guestAndroidDocumentsMount: File get() = File(rootfsDir, "mnt/android-documents")

    fun x11LockFile(displayNumber: Int = 0): File = File(tmpDir, ".X$displayNumber-lock")

    fun x11UnixDir(): File = File(tmpDir, ".X11-unix")

    fun x11SocketFile(displayNumber: Int = 0): File = File(x11UnixDir(), "X$displayNumber")

    fun guestDesktopMarker(desktop: DesktopEnvironment): File =
        File(rootfsDir, "var/lib/fedoraflow/desktop_${desktop.id}.done")

    fun downloadArchiveFile(archiveName: String): File {
        require(!archiveName.contains('/') && !archiveName.contains('\\') && !archiveName.contains("..")) {
            "Unsafe archive filename: $archiveName"
        }
        return File(downloadsDir, archiveName)
    }

    /** Ensures all host-side runtime directories exist. */
    fun ensureDirectories() {
        listOf(
            rootfsParentDir,
            tmpDir,
            x11UnixDir(),
            shmFallbackDir,
            scriptsDir,
            scriptsBackupDir,
            runtimeLibDir,
            configDir,
            downloadsDir,
            avfDir,
            logsDir,
            diagnosticsDir
        ).forEach { dir ->
            if (!dir.exists() && !dir.mkdirs()) {
                throw IllegalStateException("Failed to create runtime directory: ${dir.absolutePath}")
            }
        }
    }

    companion object {
        const val GUEST_BOOTSTRAP_REL_PATH = "usr/local/bin/fedoraflow"
        const val GUEST_BOOTSTRAP_ABS_PATH = "/usr/local/bin/fedoraflow"
        const val GUEST_BOOTSTRAP_MARKER_REL_PATH = "var/lib/fedoraflow/bootstrap.done"
        const val GUEST_TMP_PATH = "/tmp"
        const val GUEST_XDG_RUNTIME_DIR = "/tmp"
        const val GUEST_DOWNLOADS_MOUNT_PATH = "/mnt/android-downloads"
        const val GUEST_DOCUMENTS_MOUNT_PATH = "/mnt/android-documents"
        const val DEFAULT_ANDROID_DOWNLOADS_PATH = "/storage/emulated/0/Download"
        const val DEFAULT_ANDROID_DOCUMENTS_PATH = "/storage/emulated/0/Documents"

        fun fromFilesDir(filesDir: File): RuntimePaths = RuntimePaths(filesDir)
    }
}
