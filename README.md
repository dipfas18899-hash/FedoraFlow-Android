# FedoraFlow-Android

**FedoraFlow** is an open-source, production-grade Android application (Kotlin + Jetpack Compose + NDK/C++20) that automatically profiles your ARM64 Android device's hardware identity, provisions a real **Fedora 44 ARM64** Linux desktop environment (XFCE4 default or LXQt preset), configures hardware-matched GPU acceleration and native hardware bridges, and embeds a low-latency X11 display compositor directly inside the app — **no root and no separate Termux or X11 companion app required**.

> **License:** GPL-3.0-or-later (see [LICENSE](LICENSE) and [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)).

---

## Download APK

Prebuilt `arm64-v8a` APKs are automatically versioned (Semantic Versioning `MAJOR.MINOR.PATCH` wired into Gradle and GitHub Actions) and published on every push to `main` or version tag (`v*.*.*`):

- **Latest Release Page:** [github.com/dipfas18899-hash/FedoraFlow-Android/releases/latest](https://github.com/dipfas18899-hash/FedoraFlow-Android/releases/latest)
- **Installable APK (debug-signed):** `FedoraFlow-vX.Y.Z-debug.apk`
- **Release APK (unsigned / keystore-ready):** `FedoraFlow-vX.Y.Z-release-unsigned.apk`

> **Requirements:** Android 9.0–16 (API 28–36), **ARM64 (`arm64-v8a`)** CPU, ~3 GB+ free internal storage recommended for Fedora + XFCE4/LXQt.

---

## Key Capabilities

- **Stock ARM Fedora 44 Desktop:** Pure, unmodified Fedora XFCE4 (default) or LXQt session with standard Linux window controls (`O|HMC`) — no macOS themes, docks, or traffic-light buttons inside Linux. Uses Fedora 44 split X11 utilities (`xrandr`, `xrdb`, `xset`, `xsetroot`, `xhost`, `xmodmap`, `xdpyinfo`, `xprop`, `xwininfo`) with `--skip-unavailable` resilience.
- **Touch-First Controls & Automatic Gboard:** Direct tap-to-click, touch-and-drag, long-press right-click, and two-finger scroll enabled by default. An AT-SPI2 focus watcher (`fedoraflow_ime_helper.py` over `<sharedTmp>/ime.sock`) automatically shows/hides Android's soft keyboard when Linux text inputs gain or lose focus, alongside a manual keyboard toggle in the workspace overlay.
- **Dedicated Auto-Start X11 Host (`X11HostService`):** Runs embedded `:lorie` Display `:0` inside a dedicated low-priority `FOREGROUND_SERVICE_SPECIAL_USE` service auto-started on launch. Guarantees shared `TMPDIR` (`filesDir/usr/tmp` bound to `/tmp`), `XDG_RUNTIME_DIR=/tmp`, automatic stale `.X0-lock`/`.X11-unix/X0` cleanup, pre-flight `app_process`/`libXlorie.so`/XKB checks, active Unix socket readiness probing (`STANDBY → STARTING_X11 → CONNECTING → CONNECTED`), and single clean `llvmpipe` restarts on GPU failure.
- **Autonomous AI Supervisor (Firebase AI Logic):** Integrates `firebase-ai` (Gemini Function Calling) with 8 sandboxed tools (`getStageConsoleLogs`, `getWorkspaceState`, `restartX11Host`, `launchFedoraDesktop`, `shutdownWorkspace`, `readRuntimeScript`, `updateRuntimeScript`, `runDiagnosticCommand`), an **Auto-Heal AI** toggle (capped at 3 retries per launch), a step-by-step repair status card, and an interactive AI drawer. Gracefully runs deterministic offline heuristics when `app/google-services.json` is not linked yet.
- **Firebase Remote Config & Diagnostic Sync:** Externalizes Fedora 44 XFCE4/LXQt package lists, PRoot flags, VirGL/ANGLE env vars, and AI supervisor parameters in Remote Config (`app/src/main/res/xml/remote_config_defaults.xml`). Records structured crash/3-strike failure snapshots locally (`filesDir/logs/diagnostics/`) and uploads them to Cloud Firestore collection `fedoraflow_diagnostics` (create-only rules in `firebase/firestore.rules`).
- **Centralized Action Controller & AppFunctions:** Routes UI buttons, AI tool calls, and API-36-guarded Android `AppFunctions` background hooks (`launchDesktop`, `shutdownDesktop`, `restartX11`, `retryGpu`, `getStatus`) through `FedoraFlowActionController`.
- **Automated SemVer & Bitwarden-Style Self-Updater:** `version.properties` plus Conventional Commit bumping in `.github/workflows/android-release.yml` produces monotonically versioned tags (`vX.Y.Z`) and APKs. The built-in updater checks GitHub Releases on launch, manually, and every 6 hours in the background — showing a pop-up dialog (or background notification) with changelog, live download progress, `REQUEST_INSTALL_PACKAGES` permission guidance, and automatic `FileProvider` install handoff.

---

## Architecture Overview

```mermaid
flowchart TD
    UI[":app (Jetpack Compose Material 3 Expressive)"]
    CTRL["FedoraFlowActionController + AppFunctions (API 36)"]
    AI["FedoraFlowAiSupervisor (Firebase AI Logic)"]
    MODEL[":core:model (device_profile.json & DriverManifest)"]
    PROF[":core:profiler (Kotlin + NDK/C++20 JNI)"]
    RT[":core:runtime (AVF VM, Universal PRoot & ScriptStore)"]
    DISP[":core:display (GPU Config, Watchdog & X11HostService)"]
    LORIE[":lorie (Embedded termux/termux-x11 NDK 29)"]
    BR[":core:bridges (Audio, Camera, D-Bus, IME, Clipboard)"]
    FED["Fedora 44 ARM64 (Stock XFCE4 / LXQt)"]

    UI --> CTRL
    AI --> CTRL
    CTRL --> RT
    CTRL --> DISP
    CTRL --> BR
    UI --> MODEL
    UI --> PROF
    DISP --> LORIE
    PROF --> MODEL
    RT --> MODEL
    DISP --> MODEL
    BR --> MODEL
    RT --> FED
    LORIE <-->|"Shared filesDir/usr/tmp ↔ /tmp/.X11-unix/X0"| FED
    BR <-->|"TCP 127.0.0.1:4713 + Unix Sockets"| FED
```

### Dual-Mode Execution Engine
- **Mode A · AVF Linux VM (when supported & authorized):** Inspects `/apex/com.android.virt`, `android.system.virtualmachine`, and `/dev/kvm`; generates AOSP-compliant `u_boot_vm_config.json` with `cpu_topology: "match_host"`, 50% host RAM allocation, `auto_memory_balloon`, `virglrenderer`, `user` networking, and shared `/sdcard`. Note that standard non-root apps lack `USE_CUSTOM_VIRTUAL_MACHINE`, and Qualcomm Snapdragon 8 Elite devices block unsigned custom VMs at firmware level — FedoraFlow detects this automatically and guides Shizuku/ADB execution or falls back cleanly to Mode B.
- **Mode B · Universal PRoot (default fallback):** Bundles standalone, SHA-256-verified `proot` (`libproot.so`, `libproot-loader.so`, `libtalloc.so`, `libandroid-shmem.so`) extracted via `useLegacyPackaging = true` (all 16 KiB `PT_LOAD` aligned). Mounts `/proc`, `/sys`, `/dev`, `/dev/pts`, `/dev/shm`, shared `filesDir/usr/tmp` → `/tmp`, and Android `Downloads`/`Documents`; exports `DISPLAY=:0`, `TMPDIR=/tmp`, `XDG_RUNTIME_DIR=/tmp`, `container=proot-distro`, DNS sync, Fedora `sudo` execute-only readability fix, and Chromium/Electron `--no-sandbox` exports. Existing Fedora rootfs installs are preserved across app updates while bootstrap scripts are mirrored via `RuntimeScriptStore` (`filesDir/scripts/`, sandboxed with automatic backups and SHA-256 digests).

### Hardware-Matched GPU Acceleration & Fallback
- **Qualcomm Adreno:** Mesa Turnip + Zink (`GALLIUM_DRIVER=zink`, `MESA_LOADER_DRIVER_OVERRIDE=zink`, `TU_DEBUG=noconform`, Vulkan ICD discovery).
- **ARM Mali (MediaTek / Exynos):** VirGL + ANGLE over Vulkan (`GALLIUM_DRIVER=virpipe`, `LIBGL_ALWAYS_SOFTWARE=0`, `LIBGL_DRI3_DISABLE=1`, `ANGLE_DEFAULT_PLATFORM=vulkan`).
- **Crash-Safe Fallback:** `RendererWatchdog` + `X11HostService` kill failed helpers cleanly, switch to multi-threaded `llvmpipe` (`LIBGL_ALWAYS_SOFTWARE=1`, `GALLIUM_DRIVER=llvmpipe`, `MESA_LOADER_DRIVER_OVERRIDE=llvmpipe`, `LIBGL_DRI3_DISABLE=1`), and restart **once** without looping on exit code `127`.

### Native Hardware Bridges
| Bridge | Transport | Details |
|---|---|---|
| **Audio** | `tcp:127.0.0.1:4713` + `pulse.sock` | In-app PulseAudio `17.0-5` with `module-aaudio-sink` (automatic `module-sles-sink` fallback) and `module-sles-source` mic input. |
| **Camera** | `<sharedTmp>/camera.sock` | On-demand CameraX `ImageAnalysis` defaulting to the **front-facing camera** with live front/rear flip (without restarting Fedora) and graceful missing-lens fallback (`scripts/bootstrap/fedoraflow_camera_helper.sh`). |
| **Notifications** | `<sharedTmp>/notify.sock` | 4-byte BE length-prefixed UTF-8 JSON (2 MiB cap) bridged from guest D-Bus daemon (`scripts/bootstrap/fedoraflow_notify_daemon.py`) to Android `NotificationManagerCompat` with API 33+ `POST_NOTIFICATIONS` checks. |
| **Auto Gboard IME** | `<sharedTmp>/ime.sock` | AT-SPI2 focus watcher (`scripts/bootstrap/fedoraflow_ime_helper.py`) emitting `SHOW`/`HIDE` signals to open Android's soft keyboard when Linux text fields focus. |
| **Clipboard & Storage** | `<sharedTmp>/clip.sock` + bind mounts | Hash-deduplicated, rate-limited bidirectional clipboard sync plus shared Android `Downloads` / `Documents`. |

### Phantom Process Killer (Signal 9) Health Monitor
Detects Android 12–16 `SIGKILL` (exit 137) bursts, checks for Shizuku (`moe.shizuku.privileged.api`), and surfaces a one-tap copyable ADB command:
```bash
adb shell "/system/bin/device_config set_sync_disabled_for_tests persistent && /system/bin/device_config put activity_manager max_phantom_processes 2147483647"
```

---

## Optional Firebase Setup (AI Logic, Remote Config & Diagnostics)

FedoraFlow compiles and runs out of the box without Firebase using bundled local defaults and deterministic Auto-Heal heuristics. To enable live Gemini Auto-Heal (`firebase-ai`), Remote Config updates, and Firestore crash telemetry:

1. Enable **Firebase AI Logic**, **Anonymous Authentication**, **Remote Config**, **Cloud Firestore**, and **App Check (Play Integrity)** on your Firebase project.
2. Register Android app package `org.fedoraflow.app` and download `google-services.json` into `app/google-services.json` (Gradle automatically applies `com.google.gms.google-services` when present).
3. Deploy create-only, authenticated diagnostic rules: `firebase/firestore.rules` (collection `fedoraflow_diagnostics`, document IDs `diag_<epochMs>`, requires Firebase Auth UID match, bounded scalar fields, client read/update/delete denied).
4. Optional Remote Config keys match `app/src/main/res/xml/remote_config_defaults.xml` (`fedora44_xfce4_packages`, `fedora44_lxqt_packages`, `proot_extra_flags`, `virgl_angle_env_json`, `ai_model_name`, `ai_system_instruction`, `auto_heal_max_retries`).

---

## Built On Open Source

FedoraFlow adapts and integrates proven open-source foundations (full provenance, SHA-256 checksums, and written GPL source offer in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)):

- [`termux/termux-x11`](https://github.com/termux/termux-x11) (GPL-3.0, commit `b86f298551269c90e04e56810a448e4666fc670b`) — embedded `:lorie` NDK X11 display server
- [`termux/proot-distro`](https://github.com/termux/proot-distro) (GPL-3.0) — container staging, bind mount, `link2symlink`, and `container=proot-distro` conventions
- [`Nwokike/proot-distro`](https://github.com/Nwokike/proot-distro) — standalone Termux-free `jniLibs` packaging pattern, Fedora `sudo` permission fix, and zero-config PulseAudio/AAudio design
- [`lfdevs/run-linux-on-android-guide`](https://github.com/lfdevs/run-linux-on-android-guide) — AVF/pKVM capability detection and `u_boot_vm_config.json` reference schema
- **Fedora Project** — official signed Fedora 44 ARM64 Container Base OCI image (`Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz`, SHA-256 verified before extraction, Fedora 43 fallback)

---

## Building from Source

### Prerequisites
- **JDK 17** (CI uses Temurin 17)
- **Android SDK 36**, `build-tools;36.0.0`, **NDK `29.0.14206865`**, **CMake `3.31.6`**
- Host packages for `:lorie`: `bison`, `flex`, `patch`, `dpkg`, `xz-utils`, `python3`, `curl`

### Build Steps
```bash
git clone https://github.com/dipfas18899-hash/FedoraFlow-Android.git
cd FedoraFlow-Android

# 1. Fetch & SHA-256-verify pinned Termux ARM64 PRoot + PulseAudio payloads (and verify 16 KiB alignment)
bash scripts/native/fetch_native_payloads.sh

# 2. Verify ELF PT_LOAD 16 KiB alignment
python3 scripts/verify_16k_alignment.py app/src/main/jniLibs/arm64-v8a app/src/main/assets/pulseaudio

# 3. Run unit tests, Android Lint, and build APKs (version read from version.properties)
./gradlew testDebugUnitTest
./gradlew :app:lintDebug
./gradlew :app:assembleDebug :app:assembleRelease
```

Outputs (using `version.properties` SemVer, e.g. `1.2.0`):
- `app/build/outputs/apk/debug/FedoraFlow-v1.2.0-debug.apk`
- `app/build/outputs/apk/release/FedoraFlow-v1.2.0-release-unsigned.apk`

### Optional Signed Release in GitHub Actions
Configure repository secrets `FEDORAFLOW_KEYSTORE_BASE64`, `FEDORAFLOW_KEYSTORE_PASSWORD`, `FEDORAFLOW_KEY_ALIAS`, and `FEDORAFLOW_KEY_PASSWORD` — `.github/workflows/android-release.yml` automatically decodes and signs the release APK when present.

---

## Project Layout

```text
FedoraFlow-Android/
├── app/                     # Jetpack Compose UI, X11HostService, AI Supervisor, Remote Config, Diagnostics, ActionController, AppFunctions
├── core/
│   ├── model/               # DeviceProfile, DriverManifest, BridgeTelemetry, FedoraCatalog
│   ├── profiler/            # Native JNI/C++20 hardware inspector + DriverProfileSelector
│   ├── runtime/             # OCI tar.xz extractor, Fedora downloader, PRoot, AVF, RuntimeScriptStore, PPK monitor
│   ├── display/             # GpuAcceleratorConfig, RendererWatchdog, X11DisplayBridge, FedoraDisplaySurface
│   └── bridges/             # PulseAudio/AAudio, CameraX MJPEG, Notification D-Bus, Clipboard & Storage
├── firebase/                # Create-only Firestore security rules (fedoraflow_diagnostics)
├── lorie/                   # Vendored termux/termux-x11 embedded X11 module (NDK 29, 16 KiB aligned)
├── shell-loader/            # Stub + loader.cpp required by :lorie
├── scripts/
│   ├── native/              # termux-lock.json + fetch_native_payloads.sh
│   ├── bootstrap/           # Guest Fedora setup, XFCE4/LXQt installers (dnf5 hardened), D-Bus notify & camera helpers
│   └── verify_16k_alignment.py
├── LICENSES/                # Full upstream license texts
├── THIRD_PARTY_LICENSES.md  # Full provenance, SHA-256 digests, and GPL-3.0 written source offer
└── LICENSE                  # GPL-3.0-or-later
```
