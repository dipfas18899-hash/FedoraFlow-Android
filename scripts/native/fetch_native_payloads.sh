#!/usr/bin/env bash
set -euo pipefail

# Reads scripts/native/termux-lock.json, downloads and SHA-256-verifies each
# Termux aarch64 .deb package, extracts standalone PRoot + PulseAudio/AAudio
# runtime binaries into app/src/main/jniLibs/arm64-v8a/ (and PulseAudio modules
# into app/src/main/assets/pulseaudio/), and verifies 16 KiB PT_LOAD alignment.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
LOCK_FILE="${SCRIPT_DIR}/termux-lock.json"
CACHE_DIR="${FEDORAFLOW_DEB_CACHE:-${HOME}/.cache/fedoraflow-debs}"
WORK_DIR="$(mktemp -d)"
trap 'rm -rf "${WORK_DIR}"' EXIT

JNI_OUT="${REPO_ROOT}/app/src/main/jniLibs/arm64-v8a"
PA_OUT="${REPO_ROOT}/app/src/main/assets/pulseaudio"
mkdir -p "${CACHE_DIR}" "${JNI_OUT}" "${PA_OUT}/lib" "${PA_OUT}/modules"

rm -f "${JNI_OUT}"/libproot*.so "${JNI_OUT}"/libtalloc*.so "${JNI_OUT}"/libandroid-shmem.so "${JNI_OUT}"/libpulseaudio.so

while IFS='|' read -r name ver expected_sha url; do
  deb="${CACHE_DIR}/${name}_${ver}_aarch64.deb"
  if [[ ! -f "${deb}" ]]; then
    echo "Downloading ${name} ${ver}..."
    curl -fsSL --retry 3 -o "${deb}.tmp" "${url}"
    mv "${deb}.tmp" "${deb}"
  fi
  actual_sha="$(sha256sum "${deb}" | awk '{print $1}')"
  if [[ "${actual_sha}" != "${expected_sha}" ]]; then
    echo "ERROR: SHA-256 mismatch for ${name}: expected ${expected_sha}, got ${actual_sha}" >&2
    rm -f "${deb}"
    exit 1
  fi
  echo "VERIFIED ${name} ${ver}"
  mkdir -p "${WORK_DIR}/extract_${name}"
  dpkg-deb -x "${deb}" "${WORK_DIR}/extract_${name}"
done < <(python3 -c "
import json
for p in json.load(open('${LOCK_FILE}')):
    print(f\"{p['name']}|{p['version']}|{p['sha256']}|{p['url']}\")
")

PREFIX="data/data/com.termux/files/usr"

copy_exec() {
  local src="$1" dst="$2"
  if [[ -e "${src}" ]]; then
    cp -fL "${src}" "${dst}"
    chmod 0755 "${dst}"
  fi
}

# PRoot standalone executable, unbundled loader, and direct shared libs
copy_exec "${WORK_DIR}/extract_proot/${PREFIX}/bin/proot" "${JNI_OUT}/libproot.so"
copy_exec "${WORK_DIR}/extract_proot/${PREFIX}/libexec/proot/loader" "${JNI_OUT}/libproot-loader.so"
copy_exec "${WORK_DIR}/extract_libtalloc/${PREFIX}/lib/libtalloc.so.2" "${JNI_OUT}/libtalloc.so"
copy_exec "${WORK_DIR}/extract_libandroid-shmem/${PREFIX}/lib/libandroid-shmem.so" "${JNI_OUT}/libandroid-shmem.so"

# PulseAudio daemon executable (run via nativeLibraryDir/libpulseaudio.so)
copy_exec "${WORK_DIR}/extract_pulseaudio/${PREFIX}/bin/pulseaudio" "${JNI_OUT}/libpulseaudio.so"

# Copy runtime shared libraries needed by proot and pulseaudio into jniLibs (and SONAME symlinks into assets/pulseaudio/lib)
RUNTIME_PKGS=(
  pulseaudio libltdl dbus libexpat libiconv libandroid-execinfo libandroid-glob
  libsndfile libsoxr speexdsp libflac libvorbis libopus libogg
  libmpg123 libmp3lame libandroid-support libc++
)

for name in "${RUNTIME_PKGS[@]}"; do
  libdir="${WORK_DIR}/extract_${name}/${PREFIX}/lib"
  [[ -d "${libdir}" ]] || continue
  # Copy canonical unversioned .so to jniLibs
  find "${libdir}" -maxdepth 1 \( -type f -o -type l \) -name "lib*.so" | while read -r f; do
    base="$(basename "${f}")"
    case "${base}" in
      libwebrtc-util.so) continue ;;
      libX*|libxcb*) continue ;;
    esac
    copy_exec "${f}" "${JNI_OUT}/${base}"
  done
  # PulseAudio private libraries & selected modules -> assets/pulseaudio (extracted on first boot with real SONAMEs)
  if [[ -d "${libdir}/pulseaudio" ]]; then
    find "${libdir}/pulseaudio" -maxdepth 1 \( -type f -o -type l \) -name "*.so*" | while read -r f; do
      cp -fL "${f}" "${PA_OUT}/lib/$(basename "${f}")"
    done
    if [[ -d "${libdir}/pulseaudio/modules" ]]; then
      for mod in \
        module-aaudio-sink.so \
        module-sles-sink.so \
        module-sles-source.so \
        module-native-protocol-tcp.so \
        module-native-protocol-unix.so \
        module-null-sink.so \
        module-default-device-restore.so \
        module-stream-restore.so \
        module-card-restore.so \
        module-always-sink.so \
        module-suspend-on-idle.so \
        module-augment-properties.so \
        module-rescue-streams.so; do
        if [[ -e "${libdir}/pulseaudio/modules/${mod}" ]]; then
          cp -fL "${libdir}/pulseaudio/modules/${mod}" "${PA_OUT}/modules/${mod}"
        fi
      done
    fi
  fi
done

# Create a versioned SONAME manifest so the Android app can create exact symlinks in filesDir/pulseaudio/lib
python3 - "${WORK_DIR}" "${PREFIX}" "${PA_OUT}/soname_map.json" <<'PYEOF'
import json, os, pathlib, subprocess, sys

work_dir = pathlib.Path(sys.argv[1])
prefix = sys.argv[2]
out_path = pathlib.Path(sys.argv[3])
soname_map = {}

for lib_dir in work_dir.glob(f"extract_*/{prefix}/lib"):
    for f in lib_dir.iterdir():
        if not f.name.startswith("lib") or ".so" not in f.name:
            continue
        if f.is_dir():
            continue
        try:
            out = subprocess.check_output(["readelf", "-d", str(f.resolve())], text=True, stderr=subprocess.DEVNULL)
        except Exception:
            continue
        soname = None
        for line in out.splitlines():
            if "(SONAME)" in line and "[" in line:
                soname = line.split("[", 1)[1].split("]", 1)[0]
                break
        if soname and soname.endswith(".so") is False:
            # Find corresponding unversioned lib*.so name (e.g. libtalloc.so.2 -> libtalloc.so)
            base_so = soname.split(".so", 1)[0] + ".so"
            soname_map[soname] = base_so

out_path.write_text(json.dumps(dict(sorted(soname_map.items())), indent=2) + "\n")
print(f"Wrote {len(soname_map)} SONAME symlink entries to {out_path}")
PYEOF

echo "--- DT_NEEDED audit ---"
for bin in libproot.so libpulseaudio.so; do
  echo "[$bin]"
  readelf -d "${JNI_OUT}/${bin}" | grep NEEDED || true
done

echo "--- jniLibs inventory ---"
du -sh "${JNI_OUT}" "${PA_OUT}"
ls -lh "${JNI_OUT}"

echo "--- 16 KiB ELF PT_LOAD alignment check ---"
python3 "${REPO_ROOT}/scripts/verify_16k_alignment.py" "${JNI_OUT}" "${PA_OUT}"
