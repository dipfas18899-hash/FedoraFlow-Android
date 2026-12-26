# Third-Party Licenses & Provenance

FedoraFlow-Android is licensed under the **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)**. See [`LICENSE`](LICENSE) for the full text of the license and [`LICENSES/`](LICENSES/) for bundled upstream license texts (`Apache-2.0.txt`, `BSD-3-Clause.txt`, `GPL-2.0.txt`, `GPL-3.0.txt`, `MIT.txt`, `MPL-2.0.txt`, `PSF-2.0.txt`).

---

## 1. GPL-3.0-or-Later Written Offer for Corresponding Source

In accordance with Sections 5 and 6 of the GNU General Public License version 3 (and Section 3 of GPL-2.0 where applicable to separately executed binaries such as `proot`), the maintainers of **FedoraFlow-Android** hereby make a written offer, **valid for at least three (3) years** from the date any binary APK or release artifact is distributed, to provide any third party with a complete machine-readable copy of the Corresponding Source Code—including application sources, native build scripts, lock manifests, and pinned upstream source references—at no charge (beyond the reasonable cost of physical media if requested offline):

- **Canonical Source Repository:** <https://github.com/dipfas18899-hash/FedoraFlow-Android>
- **Release Source Archives & Tags:** <https://github.com/dipfas18899-hash/FedoraFlow-Android/releases>
- **Pinned Native Package Lockfile:** [`scripts/native/termux-lock.json`](scripts/native/termux-lock.json)
- **Native Fetch & Repackaging Script:** [`scripts/native/fetch_native_payloads.sh`](scripts/native/fetch_native_payloads.sh)

Upstream Termux binary `.deb` source packages are additionally archived by Termux at <https://github.com/termux/termux-packages> and corresponding upstream release tarballs.

---

## 2. Upstream Open-Source Repositories

| Repository | URL & Pin | License | Role in FedoraFlow-Android |
|---|---|---|---|
| `termux/proot-distro` | <https://github.com/termux/proot-distro> | **GPL-3.0** | Design & behavior patterns for rootless PRoot container staging, bind mounts (`/proc`, `/sys`, `/dev`, `/dev/pts`, `/dev/shm`, shared `/tmp`), `link2symlink`, `container=proot-distro` override, DNS sync, and Chromium/Electron `--no-sandbox` launch environment. |
| `Nwokike/proot-distro` | <https://github.com/Nwokike/proot-distro> | **GPL-3.0** (per upstream `LICENSES/` & written offer in `THIRD-PARTY-SOURCES.md`) | Reference patterns & pinned Termux ARM64 `.deb` provenance (`jniLibs` packaging with `useLegacyPackaging = true`, Fedora `sudo` permission fix for PRoot loader, PulseAudio over `tcp:127.0.0.1:4713`). No verbatim app UI code copied. |
| `termux/termux-x11` | <https://github.com/termux/termux-x11> — commit **`b86f298551269c90e04e56810a448e4666fc670b`** | **GPL-3.0** | Embedded Android Library modules `:lorie` and `:shell-loader` (X11 compositor `LorieView`, `libXlorie.so`, input/touchpad/keyboard/gamepad bridge), harmonized to `compileSdk 36`, `Java 17`, and `ndkVersion 29.0.14206865`. |
| `lfdevs/run-linux-on-android-guide` | <https://github.com/lfdevs/run-linux-on-android-guide> | No SPDX license (`licenseInfo: null`) | Reference architecture documentation only (aligned with AOSP `custom_vm.md`): AVF/pKVM capability checks, Snapdragon 8 Elite unsigned-VM caveat, and `u_boot_vm_config.json` schema (`cpu_topology: "match_host"`, `auto_memory_balloon`, `virglrenderer`, `user` network backend). No code copied verbatim. |

---

## 3. Bundled Termux ARM64 Native Packages (`scripts/native/termux-lock.json`)

The following 21 `aarch64` `.deb` packages are downloaded, SHA-256-verified, and repackaged into the APK by `scripts/native/fetch_native_payloads.sh`. All ELF `.so` payloads are verified for 16 KiB `PT_LOAD` page alignment via `scripts/verify_16k_alignment.py`.

`proot` (`GPL-2.0-or-later`) is executed as a separate process (`libproot.so`) via `ProcessBuilder` rather than statically linked into GPL-3.0 Kotlin/Java code.

| # | Package | Version | License (SPDX) | SHA-256 | Source URL |
|---:|---|---|---|---|---|
| 1 | `proot` | `5.1.107.105` | `GPL-2.0-or-later` | `da329490a50b9708d3be17357013cb3cd1c20b84c1849b51d437cb19ea2b1439` | <https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.105_aarch64.deb> |
| 2 | `libtalloc` | `2.6.0` | `LGPL-3.0-or-later` | `9e1a28ccd53d96cf3f45ee51275f006f642cada4ee551dc38a1a96d4978d753d` | <https://packages.termux.dev/apt/termux-main/pool/main/libt/libtalloc/libtalloc_2.6.0_aarch64.deb> |
| 3 | `libandroid-shmem` | `0.7` | `BSD-3-Clause` | `0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6` | <https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb> |
| 4 | `pulseaudio` | `17.0-5` | `LGPL-2.1-or-later AND GPL-2.0-or-later` | `4e110e32007fee5aaf67cfa2f35ae67c11ed53f45da857d0def426e2ca66f8c8` | <https://packages.termux.dev/apt/termux-main/pool/main/p/pulseaudio/pulseaudio_17.0-5_aarch64.deb> |
| 5 | `libltdl` | `2.6.2` | `LGPL-2.1-or-later` | `7b4643fe9d0ab42c0c3c8a1018640816bdb43d422f2268a5e4ea80675624f539` | <https://packages.termux.dev/apt/termux-main/pool/main/libl/libltdl/libltdl_2.6.2_aarch64.deb> |
| 6 | `dbus` | `1.16.6` | `AFL-2.1 OR GPL-2.0-or-later` | `7fdc2d7891b80504808e762e010aff221555f7e7b66ad89b3a19e56add490e1b` | <https://packages.termux.dev/apt/termux-main/pool/main/d/dbus/dbus_1.16.6_aarch64.deb> |
| 7 | `libexpat` | `2.11.0` | `MIT` | `ac744cb7cd047997da4410ca11d356ca9c952aa474b14a0032414d5677e0fbf1` | <https://packages.termux.dev/apt/termux-main/pool/main/libe/libexpat/libexpat_2.11.0_aarch64.deb> |
| 8 | `libiconv` | `1.19.1` | `LGPL-2.1-or-later` (library) / `GPL-3.0-or-later` (CLI) | `a1c6323eff4f660e16ae6f5832356444b3269c19a4f61146355a49e7c4be5ed1` | <https://packages.termux.dev/apt/termux-main/pool/main/libi/libiconv/libiconv_1.19.1_aarch64.deb> |
| 9 | `libandroid-execinfo` | `0.1-3` | `BSD-2-Clause` | `725dd2c6da7fc96e860fcc928e18aa9fb0e85e0bdcaf4f8ce0f0654ca6860fc2` | <https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-execinfo/libandroid-execinfo_0.1-3_aarch64.deb> |
| 10 | `libandroid-glob` | `0.6-3` | `BSD-3-Clause` | `2276ae8adedf0db76c2f4ffc94cc4cceb2f4f5d78e021b54e2e046d1233e7826` | <https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-glob/libandroid-glob_0.6-3_aarch64.deb> |
| 11 | `libsndfile` | `1.2.2-3` | `LGPL-2.1-or-later` | `1e1fb77b14ec26f3ff6ded069e9ec816ab7535ae5d074122c6727b0f59d8aff3` | <https://packages.termux.dev/apt/termux-main/pool/main/libs/libsndfile/libsndfile_1.2.2-3_aarch64.deb> |
| 12 | `libsoxr` | `0.1.3-8` | `LGPL-2.1-or-later` | `a1c5f66aae3b9900e9a492b43901b2b98586870c7905feb9f3c835cc9af464be` | <https://packages.termux.dev/apt/termux-main/pool/main/libs/libsoxr/libsoxr_0.1.3-8_aarch64.deb> |
| 13 | `speexdsp` | `1.2.1-1` | `BSD-3-Clause` | `21cd5d122a8d24dffb9b2926dff7059f8f42cde7c5a91f27ea5c9b4f40356be0` | <https://packages.termux.dev/apt/termux-main/pool/main/s/speexdsp/speexdsp_1.2.1-1_aarch64.deb> |
| 14 | `libflac` | `1.5.0-1` | `BSD-3-Clause` (library) / `GPL-2.0-or-later` (tools) | `d1d6fcac6fd6d15c36f34464cb01d5e2140e321d8448dfc396cd7eb1536b1f6c` | <https://packages.termux.dev/apt/termux-main/pool/main/libf/libflac/libflac_1.5.0-1_aarch64.deb> |
| 15 | `libvorbis` | `1.3.7-4` | `BSD-3-Clause` | `6bfd70c4b570b85594bd06116b75a6f8109ec58cbc123e938b630a6eefdedf4e` | <https://packages.termux.dev/apt/termux-main/pool/main/libv/libvorbis/libvorbis_1.3.7-4_aarch64.deb> |
| 16 | `libopus` | `1.6.1` | `BSD-3-Clause` | `005a9335ce0ec0f510bbe6e0229c901d6f920cc375fcda56461e96cef70f8ff0` | <https://packages.termux.dev/apt/termux-main/pool/main/libo/libopus/libopus_1.6.1_aarch64.deb> |
| 17 | `libogg` | `1.3.6-1` | `BSD-3-Clause` | `4f1700a532f251ad3600f44f88cd764f1f6b0542d3343391117944b47a92802d` | <https://packages.termux.dev/apt/termux-main/pool/main/libo/libogg/libogg_1.3.6-1_aarch64.deb> |
| 18 | `libmpg123` | `1.33.7` | `LGPL-2.1-only` | `883b104faae53820b2e758363300ccf99e28f627a263d766af61ae07b73b07b3` | <https://packages.termux.dev/apt/termux-main/pool/main/libm/libmpg123/libmpg123_1.33.7_aarch64.deb> |
| 19 | `libmp3lame` | `4.1` | `LGPL-2.0-or-later` | `a7d6c13c198f719d519e06e324436bea2f9d8dd4b3433e5acba1d8dfe744255d` | <https://packages.termux.dev/apt/termux-main/pool/main/libm/libmp3lame/libmp3lame_4.1_aarch64.deb> |
| 20 | `libandroid-support` | `29-1` | `Apache-2.0 AND MIT AND BSD-3-Clause` | `f2f145d6135ad4843ac9670153be3e3944dc1e6f1736d46d2306c28f2b86f517` | <https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-support/libandroid-support_29-1_aarch64.deb> |
| 21 | `libc++` | `30` | `Apache-2.0 WITH LLVM-exception` | `53d0b84a7ba7459024257cb94d5b136fe13ef858567f65a8064b35950799f2ca` | <https://packages.termux.dev/apt/termux-main/pool/main/libc/libc++/libc++_30_aarch64.deb> |

---

## 4. Fedora ARM64 Container Base Images (Downloaded at Runtime)

Fedora Linux Container Base images are **not redistributed inside the APK**. They are downloaded on-device from official Fedora Project mirrors and verified against the pinned SHA-256 digests defined in [`core/model/src/main/kotlin/org/fedoraflow/core/model/RuntimeContracts.kt`](core/model/src/main/kotlin/org/fedoraflow/core/model/RuntimeContracts.kt). Each Fedora image is an aggregation of packages subject to their respective Fedora-approved open-source licenses (see `/usr/share/licenses` inside the extracted guest rootfs).

| Release | Filename | Size (Bytes) | SHA-256 | Primary URL & Mirrors |
|---|---|---|---|---|
| **Fedora 44 ARM64** | `Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz` | `66,049,080` | `eca19542a48a8e39b84e869713a1fa2408cbcc578de26c25ae72e3334ef968c1` | Primary: <https://dl.fedoraproject.org/pub/fedora/linux/releases/44/Container/aarch64/images/Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz><br>Mirror 1: <https://download.fedoraproject.org/pub/fedora/linux/releases/44/Container/aarch64/images/Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz><br>Mirror 2: <https://archives.fedoraproject.org/pub/fedora/linux/releases/44/Container/aarch64/images/Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz> |
| **Fedora 43 ARM64** (Fallback) | `Fedora-Container-Base-Generic-43-1.6.aarch64.oci.tar.xz` | `65,936,860` | `4ed4118b06b2c05c94f39b7abf173d1f042cdc40ae5e1f1b16b38e4128d61db0` | Primary: <https://dl.fedoraproject.org/pub/fedora/linux/releases/43/Container/aarch64/images/Fedora-Container-Base-Generic-43-1.6.aarch64.oci.tar.xz><br>Mirror 1: <https://download.fedoraproject.org/pub/fedora/linux/releases/43/Container/aarch64/images/Fedora-Container-Base-Generic-43-1.6.aarch64.oci.tar.xz> |

*Fedora is a trademark of Red Hat, Inc. FedoraFlow-Android is an independent open-source project and is not affiliated with or endorsed by Red Hat, Inc. or the Fedora Project.*

---

## 5. Key Gradle & Android Libraries (`gradle/libs.versions.toml`)

| Library | Coordinate / Version | License (SPDX) |
|---|---|---|
| Apache Commons Compress | `org.apache.commons:commons-compress:1.27.1` | `Apache-2.0` |
| XZ for Java (Tukaani) | `org.tukaani:xz:1.10` | `0BSD` (Public Domain) |
| Kotlinx Coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2` (`-test:1.10.2`) | `Apache-2.0` |
| Kotlinx Serialization JSON | `org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1` | `Apache-2.0` |
| AndroidX Core KTX | `androidx.core:core-ktx:1.16.0` | `Apache-2.0` |
| AndroidX Annotation | `androidx.annotation:annotation:1.9.1` | `Apache-2.0` |
| AndroidX Preference | `androidx.preference:preference:1.2.1` | `Apache-2.0` |
| AndroidX AppCompat | `androidx.appcompat:appcompat:1.7.1` | `Apache-2.0` |
| AndroidX Lifecycle | `androidx.lifecycle:lifecycle-*:2.9.1` | `Apache-2.0` |
| AndroidX Activity Compose | `androidx.activity:activity-compose:1.10.1` | `Apache-2.0` |
| AndroidX Navigation Compose | `androidx.navigation:navigation-compose:2.9.0` | `Apache-2.0` |
| Jetpack Compose BOM | `androidx.compose:compose-bom:2025.06.01` | `Apache-2.0` |
| AndroidX CameraX | `androidx.camera:camera-{core,camera2,lifecycle}:1.4.2` | `Apache-2.0` |
| Material Components for Android | `com.google.android.material:material:1.12.0` | `Apache-2.0` |
| JSON-java | `org.json:json:20250107` | `JSON` |
| JUnit 4 (test only) | `junit:junit:4.13.2` | `EPL-1.0` |

---

## 6. Bundled Native Profiler Notice

`libfedoraflow_profiler.so` (`core/profiler/src/main/cpp/`) links statically against the Android NDK C++ STL (`c++_static`, `Apache-2.0 WITH LLVM-exception`) to avoid colliding with Termux's packaged `libc++_shared.so`, and dynamically links against standard Android NDK system libraries (`liblog.so`, `libEGL.so`, `libGLESv2.so`, `libvulkan.so`, `libaaudio.so`).
