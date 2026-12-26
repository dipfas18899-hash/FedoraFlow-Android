# `:core:runtime`

Dual-mode Fedora ARM64 runtime orchestrator for FedoraFlow-Android:

- **Mode A (`AvfVmEngine` / `AvfVmConfigGenerator`)**: Generates `filesDir/avf/u_boot_vm_config.json` following the AOSP/AVF U-Boot configuration schema (`cpu_topology: "match_host"`, 50% host RAM, `auto_memory_balloon`, `virglrenderer`/`virgl2`, `user` network, `/sdcard` shared path). Detects `/apex/com.android.virt/bin/vm`, Shizuku (`moe.shizuku.privileged.api`), and `DeviceProfile.avf` restrictions, returning a structured fallback reason for Mode B when unsigned custom VMs are unavailable.
- **Mode B (`ProotEngine` / `ProotCommandBuilder`)**: Launches the bundled `libproot.so` + `libproot-loader.so` payload with `filesDir/runtime/lib` SONAME symlinks (`libtalloc.so.2 -> libtalloc.so`, `libexpat.so.1 -> libexpat.so`), rootless bind mounts, `container=proot-distro`, Chromium/Electron `--no-sandbox` exports, and clean SIGTERM shutdown.
- **Rootfs Lifecycle (`FedoraRootfsManager`, `OciTarExtractor`, `Sha256Verifier`)**: Resumable HTTP download with mirror fallback (`FedoraCatalog.FEDORA_44_ARM64` primary, `FEDORA_43_ARM64` fallback), constant-time SHA-256 verification, safe OCI image layout & plain rootfs `tar.xz` extraction (whiteouts `.wh.` / `.wh..wh..opq`, strict zip-slip/symlink-escape blocking, Fedora `sudo` execute-only readability fix), atomic staging rename, DNS/hosts/`machine-id` sync, and bootstrap script deployment.
- **Phantom Process Killer Monitor (`PhantomProcessMonitor`)**: Tracks exit codes `137`/`9` and Android 12–16+ log hints, providing copyable ADB mitigation commands and Shizuku detection.

## Guest Bootstrap Scripts

The canonical guest scripts live under [`scripts/bootstrap/`](../../scripts/bootstrap/):

- `fedora_bootstrap.sh` — DNS/hosts/machine-id safety, `sudo` permission fix, `dnf.conf` tuning, base GUI/DBus/Mesa packages, Chromium/Electron `--no-sandbox` wrappers.
- `install_xfce4.sh` — Idempotent minimal XFCE4 installation via `dnf`.
- `install_lxqt.sh` — Idempotent minimal LXQt installation via `dnf`.
- `launch_desktop.sh` — Session D-Bus + optional `fedoraflow_notify_daemon.py` launcher and XFCE4/LXQt session start with software `llvmpipe` fallback support.

During Gradle builds, `:core:runtime` copies only those four shell scripts into `build/generated/bootstrapAssets/bootstrap/` so they are bundled inside APK assets without conflicting with Python helper scripts managed by `:core:bridges`.
