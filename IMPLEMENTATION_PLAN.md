# FedoraFlow-Android — Implementation Plan

> [!IMPORTANT]
> **Status:** Awaiting approval (strict PLAN-THEN-BUILD workflow). No application source files have been generated yet. Once approved, execution proceeds in parallel waves across the 7 specialized agents defined below.

---

## 1. Project Identity & Build Targets

| Property | Value |
|---|---|
| **App Name** | FedoraFlow |
| **GitHub Repository** | `dipfas18899-hash/FedoraFlow-Android` (public, open-source) |
| **Application ID / Namespace** | `org.fedoraflow.app` |
| **License** | **GPL-3.0-or-later** (required for compatibility with `termux/termux-x11` and `termux/proot-distro` GPL-3.0 code; `proot` GPL-2.0-or-later is executed as a separate binary, not statically linked) |
| **Language & UI** | Kotlin + Jetpack Compose (Material 3 Expressive, dark default, glassmorphic cards) + NDK/C++20 |
| **Android SDK** | `compileSdk = 36`, `targetSdk = 36`, `minSdk = 28` |
| **Target ABI** | `arm64-v8a` only (`abiFilters += "arm64-v8a"`) |
| **NDK Version** | `29.0.14206865` (matches upstream `termux/termux-x11` `lorie/version.gradle`; enforces 16 KiB ELF `PT_LOAD` page alignment required on Android 15+/targetSdk 36) |
| **JVM Target** | Java 17 bytecode (`sourceCompatibility`/`targetCompatibility = VERSION_17`, CI uses JDK 17; local VM has OpenJDK 21 which targets 17 cleanly) |
| **Build Host Readiness** | `platforms;android-36`, `build-tools;35.0.0`, `gradle 8.8`, `cmake`, `ninja`, `gh` (authenticated as `dipfas18899-hash`), and 85 GB free disk verified. `ndk;29.0.14206865` and `build-tools;36.0.0` are available via `sdkmanager` and will be installed in Phase 1. |

---

## 2. Verified Upstream Open-Source Foundation Audit

All four referenced repositories were inspected directly on GitHub before drafting this plan:

| Upstream Repo | Verified Structure & State | License | Exact Modules / Patterns Integrated |
|---|---|---|---|
| [`termux/proot-distro`](https://github.com/termux/proot-distro) | Python rewrite (`proot_distro/`: `session_bindings.py`, `session_env.py`, `session_command.py`, `l2s.py`, `shm.py`, `atomic.py`, `container_staging.py`, `constants.py`) | **GPL-3.0** | Rootless container staging, atomic rootfs extraction, bind mount set (`/proc`, `/sys`, `/dev`, `/dev/pts`, `/dev/shm`, shared `/tmp`), `link2symlink` handling, `container=proot-distro` override (replacing Fedora's `container=oci`), DNS `/etc/resolv.conf` sync, and Chromium/Electron `--no-sandbox` launch env profile. |
| [`Nwokike/proot-distro`](https://github.com/Nwokike/proot-distro) | Flet/Android app with `LICENSES/`, `THIRD-PARTY-SOURCES.md` (GPL-3.0 written offer), SHA-256-pinned Termux `.deb` manifests (`proot 5.1.107.105`, `libtalloc 2.5.0`, `libandroid-shmem 0.7`, `pulseaudio 17.0-5` + runtime closure) | No top-level GitHub license field; `LICENSES/` + GPL-3.0 written offer in `THIRD-PARTY-SOURCES.md` | **Patterns & pinned binary provenance only** (no blind copying of app code): (1) packaging `libproot.so`, `libproot-loader.so`, `libtalloc.so`, `libandroid-shmem.so` into `jniLibs` with `useLegacyPackaging = true` and 16 KiB `PT_LOAD` ELF alignment verification; (2) **Fedora-specific `sudo` permission fix** (Fedora ships `sudo` execute-only, unreadable by PRoot's loader as non-root; restore readable setuid mode on bootstrap); (3) minimal XFCE4/LXQt package install scripts; (4) zero-config in-app PulseAudio over `tcp:127.0.0.1:4713` with AAudio/OpenSL ES modules. |
| [`termux/termux-x11`](https://github.com/termux/termux-x11) | Multi-module Gradle project (`:lorie`, `:shell-loader`, `:shell-loader:stub`, `:lorie-app`), `CMakeLists.txt`, `lorie/version.gradle` (`ndkVersion = "29.0.14206865"`), `lorie/src/main/cpp/` (`xserver`, `lorie`, `pixman`, `libepoxy`, `libx11`, `xkbcomp`, `patches`, `recipes`) | **GPL-3.0** | Embedded Android Library module `:lorie` (`LorieView` `SurfaceView`, AIDL/binder bridge, input/touchpad/gamepad/keyboard handling, `libXlorie.so`). Harmonized from upstream `compileSdk 34` / `Java 1.9` / `useLegacyPackaging = false` to FedoraFlow's `compileSdk 36` / `Java 17` / `useLegacyPackaging = true`. |
| [`lfdevs/run-linux-on-android-guide`](https://github.com/lfdevs/run-linux-on-android-guide) | `docs/en-US/avf-linux.md`, `configurations/avf/u-boot/u_boot_vm_config.json`, `scripts/avf/setup_network.sh` | No SPDX license (`licenseInfo: null`) | Reference architecture only (aligned with AOSP `custom_vm.md`): AVF/pKVM capability checks (`/apex/com.android.virt`, `android.system.virtualmachine`), Snapdragon 8 Elite unsigned-VM caveat warning, `u_boot_vm_config.json` schema (`cpu_topology: "match_host"`, `memory_mib` = 50% RAM, `auto_memory_balloon: true`, `network.backend: "user"`, `gpu.backend: "virglrenderer"`, `context_types: ["virgl2"]`, `sharedPath`). |

> [!WARNING]
> **Key Integration Conflicts Caught Early:**
> 1. **`useLegacyPackaging` Mismatch:** `termux-x11`'s `:lorie` sets `jniLibs.useLegacyPackaging = false`, whereas `proot` + `pulseaudio` executable `.so` payloads require `useLegacyPackaging = true` so Android extracts them into `nativeLibraryDir`. Resolution: override `packaging.jniLibs.useLegacyPackaging = true` in `:app` and enforce a Gradle task verifying 16 KiB `PT_LOAD` alignment on all bundled `arm64-v8a` `.so` payloads.
> 2. **AVF Non-Root Access Boundary:** Standard Android apps without `USE_CUSTOM_VIRTUAL_MACHINE` (privileged/development permission) cannot directly invoke custom unsigned VMs via `VirtualMachineManager`. Mode A (`AVF VM`) will generate the full `vm_config.json` + U-Boot/raw-image bootstrap, detect real hardware/pKVM support cleanly, and execute via Shizuku/ADB shell (`vm run --cpu-topology match_host`) or privileged API when granted, with automatic one-tap fallback to Mode B (`Universal PRoot`).
> 3. **License Compliance:** `termux/termux-x11` and `termux/proot-distro` are GPL-3.0, so FedoraFlow-Android **must** be GPL-3.0-or-later and ship `LICENSE`, `THIRD_PARTY_LICENSES.md`, and complete Corresponding Source (including a written offer and exact commit pins + SHA-256 checksums for any repackaged `.deb` binaries).
> 4. **Fedora `sudo` Mode & `container=oci`:** Must fix `sudo` readability for PRoot loader and override `container=proot-distro` during rootfs bootstrap (verified from both `Nwokike/proot-distro` and `termux/proot-distro`).

---

## 3. System Architecture & Module Layout

```mermaid
flowchart TD
    UI[":app (Compose UI + ForegroundService)"]
    MODEL[":core:model (Schemas & State)"]
    PROF[":core:profiler (Kotlin + JNI C++)"]
    RT[":core:runtime (AVF & PRoot Engine)"]
    DISP[":core:display (GPU Config & Watchdog)"]
    LORIE[":lorie (Embedded Termux:X11 NDK)"]
    BR[":core:bridges (Audio/Cam/Notif/Clip)"]
    FED["Fedora ARM64 Guest (XFCE4 / LXQt)"]

    UI --> MODEL
    UI --> PROF
    UI --> RT
    UI --> DISP
    UI --> BR
    DISP --> LORIE
    PROF --> MODEL
    RT --> MODEL
    DISP --> MODEL
    BR --> MODEL
    RT --> FED
    LORIE <-->|"Shared /tmp X11 Socket"| FED
    BR <-->|"TCP 127.0.0.1:4713 + Unix Sockets"| FED
```

### Gradle Multi-Module Structure

```text
FedoraFlow-Android/
├── app/                          # Jetpack Compose UI, Navigation, ViewModels, ForegroundService, MainActivity
├── core/
│   ├── model/                    # Shared Kotlin data models & kotlinx.serialization schemas (device_profile.json, DriverManifest)
│   ├── profiler/                 # JNI/C++ native hardware inspector (CMake) + Android API probes + JSON persistence
│   ├── runtime/                  # Dual-mode AVF/PRoot orchestrator, Fedora ARM64 rootfs downloader/SHA-256 verifier, bootstrap scripts, PPK monitor
│   ├── display/                  # LorieView Compose host, GPU env matrix (Turnip/Zink, VirGL+ANGLE, llvmpipe), crash-safe fallback watchdog, input bar
│   └── bridges/                  # PulseAudio/AAudio server manager, CameraX MJPEG Unix socket bridge, Notification socket server + Python D-Bus guest daemon, Clipboard & Storage sync
├── lorie/                        # Adapted from termux/termux-x11 (embedded SurfaceView X-server, NDK 29.0.14206865)
├── shell-loader/                 # Supporting module required by :lorie (+ :shell-loader:stub)
├── scripts/
│   ├── fetch_native_payloads.sh  # Downloads & SHA-256-verifies pinned Termux ARM64 .deb payloads (proot, talloc, shmem, pulseaudio closure)
│   ├── verify_16k_alignment.py   # Asserts 16 KiB PT_LOAD ELF alignment for all arm64-v8a .so payloads
│   └── bootstrap/                # Guest scripts bundled as assets (fedora_bootstrap.sh, install_xfce4.sh, install_lxqt.sh, fedoraflow_notify_daemon.py)
├── .github/workflows/
│   └── android-release.yml       # Build, lint, test, align-check, upload APK artifacts & publish GitHub Release on main / v* tags
├── IMPLEMENTATION_PLAN.md
├── THIRD_PARTY_LICENSES.md
├── LICENSES/                     # Full upstream license texts (GPL-3.0, GPL-2.0, LGPL-2.1, MIT, BSD-3-Clause, Apache-2.0)
├── LICENSE                       # GPL-3.0-or-later
└── README.md
```

---

## 4. Shared Interface Contracts (Frozen Before Wave 2)

1. **`DeviceProfile` (`device_profile.json`)** — produced by `:core:profiler`, persisted in `filesDir/config/device_profile.json`:
   - `soc`: `model`, `hardware`, `architecture`, `cpuCount`, `topologyClusters` (big.LITTLE/prime core masks & min/max MHz), `supportedAbis`.
   - `gpu`: `vendor` (`ADRENO`, `MALI`, `POWERVR`, `XCLIPSE`, `UNKNOWN`), `renderer`, `eglVersion`, `vulkanApiVersion`, `vulkanExtensions`.
   - `memory`: `totalRamBytes`, `availableRamBytes`, `recommendedVmRamMiB` (50% host RAM, clamped safely).
   - `storage`: `totalInternalBytes`, `availableInternalBytes`.
   - `display`: `widthPx`, `heightPx`, `densityDpi`, `refreshRateHz`, `supportedRefreshRates`.
   - `avf`: `apexPresent`, `frameworkClassPresent`, `pkvmEnabled`, `customVmLikelySupported`, `blockedReason` (e.g., Qualcomm unsigned-VM restriction on Snapdragon 8 Elite).
   - `cameras`: list of `{ id, facing, resolutions, maxFps }`.
   - `audio`: `aaudioSupported`, `lowLatencySupported`, `proAudioSupported`, `nativeSampleRateHz`, `framesPerBuffer`.
2. **`DriverManifest`** — deterministically derived from `DeviceProfile`:
   - `runtimeMode`: `AVF_VM` | `PROOT` (with fallback reason).
   - `gpuStack`: `TURNIP_ZINK` | `VIRGL_ANGLE` | `LLVMPIPE`.
   - `envVars`: `Map<String, String>` (exact Mesa/Gallium/Vulkan/PulseAudio/Chromium `--no-sandbox`/`container=proot-distro`/`XKB_CONFIG_ROOT` exports).
   - `x11Args`: flags including `-force-bgra` / `-legacy-drawing` fallback toggle and DPI/scale hints.
   - `audioConfig`: `pulseServer = "tcp:127.0.0.1:4713"`, sample rate, buffer size, sink module (`module-aaudio-sink` vs `module-sles-sink`).
3. **`BridgeStatus`** — live `StateFlow<BridgeTelemetry>` exposing `gpu`, `audio`, `camera`, `notifications`, `clipboard`, and `storage` states (`ACTIVE`, `DEGRADED`, `STOPPED`, `ERROR`) + last diagnostic message.

---

## 5. Multi-Agent Task Breakdown & Execution Waves

### Wave 1 — Foundation & Upstream Audit (Sequential Gate)
- **Toolchain Setup (Coordinator):** Install `ndk;29.0.14206865` and `build-tools;36.0.0` via `sdkmanager`, scaffold Gradle Version Catalog (`gradle/libs.versions.toml`), root `build.gradle.kts`, `settings.gradle.kts`, and `:core:model`.
- **AGENT 1 — `HardwareProfilerAgent` (`:core:profiler` + license audit):**
  - Finalize `THIRD_PARTY_LICENSES.md`, `LICENSE` (GPL-3.0-or-later), and `LICENSES/` texts covering all 4 upstream repos and repackaged Termux `.deb` packages with exact versions, URLs, and SHA-256 digests.
  - Implement native JNI/C++ library (`libfedoraflow_profiler.so` via CMake): `/proc/cpuinfo` & sysfs `cpufreq`/core topology parser, EGL/Vulkan physical device & API version query (`vkEnumeratePhysicalDevices`, `eglQueryString`), `/proc/meminfo`, `statvfs`, `/apex/com.android.virt` check, and `AAudio` low-latency probe.
  - Implement Kotlin `AndroidHardwareProfiler` combining JNI data with `Build.SOC_MODEL`, `Display.supportedModes`, `CameraManager`/`Camera2`, `AudioManager` properties, and `VirtualMachineManager` availability checks; compute and persist `device_profile.json` + `DriverManifest`.
  - Include deterministic pure-JVM manifest generator (`DriverProfileSelector`) for clean unit testing across mocked Adreno, Mali, PowerVR, Xclipse, and AVF profiles.

### Wave 2 — Core Subsystems (Parallel Execution, Disjoint File Ownership)
- **AGENT 2 — `FedoraRuntimeAgent` (`:core:runtime` + `scripts/bootstrap/`):**
  - Adapt container lifecycle & bind/env rules from `termux/proot-distro` and `Nwokike/proot-distro`.
  - Build `FedoraRootfsManager`: official Fedora ARM64 container rootfs download with resumable HTTP, SHA-256 checksum verification, tar/OCI extraction preserving symlinks/permissions, and `sudo` setuid/readability patch.
  - Build **Mode A (`AvfVmEngine`)**: generates `u_boot_vm_config.json` (matched CPU topology, 50% RAM, `auto_memory_balloon`, `virglrenderer`, `user` net backend, `sharedPath` for `/sdcard`), checks Shizuku/ADB/privileged execution availability, surfaces clear diagnostics when restricted.
  - Build **Mode B (`ProotEngine`)**: invokes bundled `libproot.so` + `libproot-loader.so` (`PROOT_LOADER`, `PROOT_TMP_DIR`, `LD_LIBRARY_PATH=nativeLibraryDir`, `--link2symlink`, `--kill-on-exit`, shared `/tmp`, `/proc`, `/sys`, `/dev`, `/dev/pts`, `/dev/shm`, scoped Android `Downloads`/`Documents` mounts, `/etc/resolv.conf` sync, `container=proot-distro`, Chromium/Electron `--no-sandbox` exports).
  - Build `PhantomProcessMonitor`: detects Android 12–16 Signal 9 / Phantom Process Killer terminations & guides user with one-tap copyable ADB command or Shizuku auto-mitigation (`device_config put activity_manager max_phantom_processes 2147483647`).
  - Author guest bootstrap scripts: `fedora_bootstrap.sh`, `install_xfce4.sh`, `install_lxqt.sh`, and `launch_desktop.sh`.
- **AGENT 3 — `GraphicsDisplayAgent` (`:core:display` + `:lorie` + `:shell-loader`):**
  - Integrate `:lorie` + `:shell-loader` from `termux/termux-x11` (pinned commit recorded in `THIRD_PARTY_LICENSES.md`) and adapt Gradle/CMake to `compileSdk 36`, `ndkVersion = "29.0.14206865"`, and `useLegacyPackaging = true`.
  - Implement `GpuAcceleratorConfig` selecting:
    - **Adreno:** Mesa Turnip + Zink (`GALLIUM_DRIVER=zink`, `MESA_LOADER_DRIVER_OVERRIDE=zink`, Vulkan loader ICD config, optional `virglrenderer-mesa-zink`).
    - **Mali:** `virglrenderer` + ANGLE over Vulkan (`GALLIUM_DRIVER=virpipe`, ANGLE Vulkan ICD overrides).
    - **Crash-Safe Fallback:** `RendererWatchdog` launches a lightweight GL/EGL probe with timeout; on crash/init failure automatically falls back to multi-threaded `llvmpipe` (`LIBGL_ALWAYS_SOFTWARE=1`, `LP_NUM_THREADS`) without killing the desktop session, updating live telemetry status to `DEGRADED`.
  - Wrap `LorieView` in a Compose `FedoraDisplaySurface` supporting tablet 16:10 / phone aspect ratios, 90Hz–144Hz frame rate hints (`Surface.setFrameRate`), touchpad/touchscreen gesture modes, hardware keyboard/mouse, and external gamepads.
- **AGENT 4 — `HardwareBridgeAgent` (`:core:bridges`):**
  - **Audio Bridge (`PulseAudioBridge`):** Orchestrates bundled Termux `pulseaudio` binary with generated `default.pa` (`module-aaudio-sink`, `module-sles-source`, `module-native-protocol-tcp auth-ip-acl=127.0.0.1 auth-anonymous=1 port=4713`), auto-restart backoff, and graceful OpenSL ES fallback when AAudio probe fails.
  - **Camera Bridge (`CameraMjpegBridge`):** Uses `CameraX` (`ImageAnalysis`) on demand when a client connects, encoding NV21/YUV frames to JPEG over a local Unix domain socket (`camera.sock` in shared `/tmp`) with HTTP/MJPEG framing + guest helper docs/script for virtual V4L2/MJPEG consumption inside Fedora.
  - **Notification Bridge (`NotificationSocketBridge` + `fedoraflow_notify_daemon.py`):** Length-prefixed JSON protocol over Unix domain socket (`notify.sock` in shared `/tmp`) forwarding title, body, app name, urgency, and optional PNG icon bytes to Android `NotificationManager` (with runtime `POST_NOTIFICATIONS` permission check); guest Python daemon hooks `org.freedesktop.Notifications` over session D-Bus.
  - **Clipboard & Storage Sync (`ClipboardStorageBridge`):** Bidirectional Android `ClipboardManager` ↔ local socket/X11 selection sync + SAF/scoped storage bindings for shared `Downloads` and `Documents` directories.

### Wave 3 — UI/UX Integration & Adaptive Layout
- **AGENT 5 — `UIAgent` (`:app`):**
  - Material 3 Expressive dark-mode theme with translucent glass-style status cards, adaptive window size classes (`WindowSizeClass` for landscape/16:10 tablet split-pane vs compact portrait phone).
  - Three primary screens:
    1. **Auto-Setup Dashboard:** Hardware identity card (SoC, CPU topology, GPU + Vulkan API, RAM, storage, refresh rate, detected AVF/PRoot mode, matched driver stack) + single **"Install & Launch Fedora"** button with live stage progress (Download → Verify SHA-256 → Extract → Configure Drivers → Bootstrap Desktop → Start Bridges → Launch X11).
    2. **Hardware Telemetry & Bridge Status:** Live toggles and green/amber/red indicators for GPU Acceleration (with fallback badge), Audio Bridge, Camera Bridge, Notification Bridge, Clipboard Sync, plus Phantom Process Killer health card & ADB/Shizuku helper.
    3. **Full-Screen Fedora Workspace:** Edge-to-edge X11 display host with collapsible floating toolbar (virtual keyboard toggle, sticky Ctrl/Alt/Super/Tab/Esc keys, touchpad/touch mode switch, resolution/DPI scaling slider, reconnect audio/camera, safe shutdown).
  - `FedoraSessionService` (Android foreground service with `specialUse`/`dataSync`/`mediaPlayback`/`camera`/`microphone` foreground types scoped cleanly to API 36 rules and runtime permissions) keeping bridges & runtime alive during background switches.

### Wave 4 — QA, Verification & GitHub Release Automation
- **AGENT 6 — `QAAgent` (tests, alignment, lint & APK builds):**
  - Run `scripts/verify_16k_alignment.py` verifying all `arm64-v8a` `.so` libraries pass 16 KiB `PT_LOAD` alignment.
  - Unit tests:
    - `DriverProfileSelectorTest` (Adreno Turnip/Zink, Mali VirGL+ANGLE, PowerVR/Xclipse/Unknown → `llvmpipe`, AVF supported vs Qualcomm unsigned-VM blocked, low-RAM clamping).
    - `DeviceProfileParserTest` (ARM64 `/proc/cpuinfo` big.LITTLE fixtures, Vulkan version parsing, `device_profile.json` round-trip).
    - `BridgeSocketResilienceTest` (notification JSON protocol framing/oversized payload guards, reconnect/backoff logic, camera MJPEG boundary formatting, Phantom Process Killer detector).
    - `RuntimeCommandBuilderTest` (PRoot bind flags, `--no-sandbox`, `container=proot-distro`, `sudo` chmod script, AVF `vm_config.json` generation).
  - Run `./gradlew lint`, `./gradlew testDebugUnitTest`, `./gradlew assembleDebug`, and `./gradlew assembleRelease`; resolve every error, warning, and NDK/Gradle mismatch until both `app-debug.apk` and `app-release-unsigned.apk` succeed cleanly.
- **AGENT 7 — `DevOpsGitHubAgent` (repo, CI/CD & release):**
  - Initialize clean Git repository inside `/home/antigravity/FedoraFlow-Android` with `.gitignore`, `LICENSE` (GPL-3.0-or-later), `THIRD_PARTY_LICENSES.md`, `README.md` (supported devices, architecture diagram, build instructions, APK download link, GPL source offer).
  - Author `.github/workflows/android-release.yml` on `ubuntu-latest` (JDK 17, Android SDK 36, NDK `29.0.14206865`, Gradle cache, 16 KiB alignment gate, `lint`, `testDebugUnitTest`, `assembleDebug`, `assembleRelease`, artifact upload, and `softprops/action-gh-release` publishing APKs on `main` pushes and `v*` tags).
  - Use authenticated `gh` CLI (`dipfas18899-hash`) to create public repo `FedoraFlow-Android`, commit & push to `main`, push tag `v1.0.0`, verify GitHub Actions runs to green, and return the live repository URL and direct APK release download URL.

---

## 6. Key Design Risks & Mitigations

| Risk | Mitigation |
|---|---|
| Upstream `termux-x11` `:lorie` submodule build complexity in CI/VM | Pin exact commit, fetch required submodules shallowly (`--depth 1`) in setup/CI, cache Gradle/CMake build outputs, and isolate `:lorie` CMake adjustments into a documented minimal patch. |
| Large APK size from bundled `proot` + `pulseaudio` + `xkb` payloads | Filter strictly to `arm64-v8a`, strip debug symbols on release, fetch/repackage only runtime-essential `.deb` packages (excluding `qemu-user-*` multi-arch emulators by default). |
| Android 15/16 16 KiB page-size enforcement | Build all custom C++/NDK code with NDK `29.0.14206865` + `-Wl,-z,max-page-size=16384`, and verify every repackaged `.so` via `scripts/verify_16k_alignment.py` in both local Gradle and CI. |
| Fedora rootfs URL drift over time | Centralize Fedora version/mirror/SHA-256 constants in a single manifest JSON with automatic fallback mirror URLs and clear checksum verification error UI (never silently extract unverified tarballs). |
| GPU driver crash looping the desktop | Probe EGL/Vulkan/GLX via `RendererWatchdog` before spawning XFCE4/LXQt; fall back to multi-threaded `llvmpipe` automatically and expose a manual GPU override toggle in Telemetry. |

---

## 7. Decisions to Confirm Before Building

1. **Native Binary Packaging (`proot` & `pulseaudio`):** Recommend **build-time repackaging** of SHA-256-pinned Termux `arm64-v8a` `.deb` payloads into `jniLibs` (matches `Nwokike/proot-distro` — instant offline runtime readiness after APK install, ~25–40 MB APK overhead). Alternative: download payloads on first launch.
2. **`:lorie` X11 Integration:** Recommend **full source integration** of `termux/termux-x11`'s `:lorie` module compiled with NDK `29.0.14206865` (100% GPL-3.0 Corresponding Source compliance, slower first compile). Alternative: vendor prebuilt `libXlorie.so` + Java sources from a pinned nightly release tag.
3. **Default Desktop & Fedora Release:** Recommend **Fedora 42 or 43 ARM64** (exact latest stable verified during Wave 2) with **XFCE4 as default** and **LXQt as optional lightweight preset**.
4. **Release APK Signing:** Produce installable `app-debug.apk` (debug-signed) and `app-release-unsigned.apk` (per prompt) in GitHub Releases, plus optional keystore-secret hook in `android-release.yml` if you later add signing secrets.
