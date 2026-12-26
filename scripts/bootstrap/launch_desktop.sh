#!/usr/bin/env bash
# FedoraFlow-Android — Guest desktop session launcher (XFCE4 or LXQt) with D-Bus & notification bridge.
set -euo pipefail

DESKTOP="xfce4"
SOFTWARE_FALLBACK="${FEDORAFLOW_SOFTWARE_FALLBACK:-0}"

for arg in "$@"; do
    case "${arg}" in
        xfce4|lxqt)
            DESKTOP="${arg}"
            ;;
        --llvmpipe|--software)
            SOFTWARE_FALLBACK=1
            ;;
        *)
            echo "[fedoraflow-launch] Ignoring unknown argument: ${arg}" >&2
            ;;
    esac
done

export container="${container:-proot-distro}"
export DISPLAY="${DISPLAY:-:0}"
export PULSE_SERVER="${PULSE_SERVER:-tcp:127.0.0.1:4713}"
export XDG_SESSION_TYPE="x11"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/runtime-dir}"
export LANG="${LANG:-C.UTF-8}"
export HOME="${HOME:-/root}"

# Chromium / Electron / QtWebEngine rootless flags
export ELECTRON_DISABLE_SANDBOX=1
export CHROME_NO_SANDBOX=1
export CHROMIUM_FLAGS="${CHROMIUM_FLAGS:---no-sandbox --disable-dev-shm-usage}"
export QTWEBENGINE_DISABLE_SANDBOX=1

mkdir -p "${XDG_RUNTIME_DIR}"
chmod 0700 "${XDG_RUNTIME_DIR}" 2>/dev/null || true

if [[ "${SOFTWARE_FALLBACK}" == "1" ]]; then
    echo "[fedoraflow-launch] Software rendering fallback enabled (llvmpipe)"
    export LIBGL_ALWAYS_SOFTWARE=1
    export GALLIUM_DRIVER=llvmpipe
    export MESA_LOADER_DRIVER_OVERRIDE=llvmpipe
    export LP_NUM_THREADS="${LP_NUM_THREADS:-4}"
fi

# Verify D-Bus session bus is reachable so the notification daemon and desktop share one bus.
DBUS_STARTED_PID=""
NOTIFY_DAEMON_PID=""

cleanup() {
    if [[ -n "${NOTIFY_DAEMON_PID}" ]]; then
        kill "${NOTIFY_DAEMON_PID}" 2>/dev/null || true
    fi
    if [[ -n "${DBUS_STARTED_PID}" ]]; then
        kill "${DBUS_STARTED_PID}" 2>/dev/null || true
    fi
}
trap cleanup EXIT INT TERM

if [[ -z "${DBUS_SESSION_BUS_ADDRESS:-}" ]] && command -v dbus-launch >/dev/null 2>&1; then
    eval "$(dbus-launch --sh-syntax)"
    DBUS_STARTED_PID="${DBUS_SESSION_BUS_PID:-}"
    export DBUS_SESSION_BUS_ADDRESS
fi

# Launch optional Android notification bridge daemon if installed by FedoraFlow bridges module.
NOTIFY_DAEMON="/usr/local/bin/fedoraflow/fedoraflow_notify_daemon.py"
if [[ -r "${NOTIFY_DAEMON}" ]] && command -v python3 >/dev/null 2>&1; then
    echo "[fedoraflow-launch] Starting FedoraFlow notification daemon..."
    python3 "${NOTIFY_DAEMON}" >/tmp/fedoraflow-notify.log 2>&1 &
    NOTIFY_DAEMON_PID=$!
fi

# Ensure X11 server socket directory exists inside shared /tmp.
mkdir -p /tmp/.X11-unix 2>/dev/null || true

case "${DESKTOP}" in
    xfce4)
        if ! command -v startxfce4 >/dev/null 2>&1; then
            echo "[fedoraflow-launch] startxfce4 not found. Run install_xfce4.sh first." >&2
            exit 127
        fi
        echo "[fedoraflow-launch] Launching XFCE4 on DISPLAY=${DISPLAY}..."
        startxfce4
        ;;
    lxqt)
        if ! command -v startlxqt >/dev/null 2>&1; then
            echo "[fedoraflow-launch] startlxqt not found. Run install_lxqt.sh first." >&2
            exit 127
        fi
        echo "[fedoraflow-launch] Launching LXQt on DISPLAY=${DISPLAY}..."
        startlxqt
        ;;
esac
