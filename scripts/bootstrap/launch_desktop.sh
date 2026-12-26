#!/usr/bin/env bash
# FedoraFlow-Android — Guest stock Fedora desktop session launcher (XFCE4 or LXQt)
# with shared /tmp Display :0 readiness check, D-Bus session bus, notifications, and IME helper.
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
export TMPDIR="/tmp"
export XDG_RUNTIME_DIR="/tmp"
export PULSE_SERVER="${PULSE_SERVER:-tcp:127.0.0.1:4713}"
export XDG_SESSION_TYPE="x11"
export LANG="${LANG:-C.UTF-8}"
export HOME="${HOME:-/root}"

# Enable accessibility bus for GTK/Qt text-input focus detection -> Android soft keyboard (Gboard).
export GTK_MODULES="${GTK_MODULES:-gail:atk-bridge}"
export QT_LINUX_ACCESSIBILITY_ALWAYS_ON="${QT_LINUX_ACCESSIBILITY_ALWAYS_ON:-1}"

# Chromium / Electron / QtWebEngine rootless flags
export ELECTRON_DISABLE_SANDBOX=1
export CHROME_NO_SANDBOX=1
export CHROMIUM_FLAGS="${CHROMIUM_FLAGS:---no-sandbox --disable-dev-shm-usage}"
export QTWEBENGINE_DISABLE_SANDBOX=1

mkdir -p /tmp/.X11-unix 2>/dev/null || true
chmod 1777 /tmp /tmp/.X11-unix 2>/dev/null || true

if [[ "${SOFTWARE_FALLBACK}" == "1" ]]; then
    echo "[fedoraflow-launch] Software rendering fallback enabled (llvmpipe)"
    export LIBGL_ALWAYS_SOFTWARE=1
    export GALLIUM_DRIVER=llvmpipe
    export MESA_LOADER_DRIVER_OVERRIDE=llvmpipe
    export LIBGL_DRI3_DISABLE=1
    export LP_NUM_THREADS="${LP_NUM_THREADS:-4}"
fi

# Actively wait for the embedded X11 Display :0 Unix socket before launching desktop session.
DISPLAY_NUM="${DISPLAY#:}"
DISPLAY_NUM="${DISPLAY_NUM%%.*}"
X11_SOCKET="/tmp/.X11-unix/X${DISPLAY_NUM:-0}"
WAIT_TENTHS=0
while [[ ! -S "${X11_SOCKET}" && "${WAIT_TENTHS}" -lt 100 ]]; do
    sleep 0.1
    WAIT_TENTHS=$((WAIT_TENTHS + 1))
done
if [[ ! -S "${X11_SOCKET}" ]]; then
    echo "[fedoraflow-launch] WARNING: X11 socket ${X11_SOCKET} not ready after 10s; attempting launch anyway." >&2
else
    echo "[fedoraflow-launch] Verified X11 socket ready: ${X11_SOCKET}"
fi

DBUS_STARTED_PID=""
NOTIFY_DAEMON_PID=""
IME_HELPER_PID=""

cleanup() {
    if [[ -n "${IME_HELPER_PID}" ]]; then
        kill "${IME_HELPER_PID}" 2>/dev/null || true
    fi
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

# Launch Android notification bridge daemon if installed.
NOTIFY_DAEMON="/usr/local/bin/fedoraflow/fedoraflow_notify_daemon.py"
if [[ -r "${NOTIFY_DAEMON}" ]] && command -v python3 >/dev/null 2>&1; then
    echo "[fedoraflow-launch] Starting FedoraFlow notification daemon..."
    python3 "${NOTIFY_DAEMON}" >/tmp/fedoraflow-notify.log 2>&1 &
    NOTIFY_DAEMON_PID=$!
fi

# Launch AT-SPI2 focus watcher so tapping/focusing Linux text fields opens Android's soft keyboard.
IME_HELPER="/usr/local/bin/fedoraflow/fedoraflow_ime_helper.py"
if [[ -r "${IME_HELPER}" ]] && command -v python3 >/dev/null 2>&1; then
    echo "[fedoraflow-launch] Starting FedoraFlow IME focus helper..."
    python3 "${IME_HELPER}" >/tmp/fedoraflow-ime.log 2>&1 &
    IME_HELPER_PID=$!
fi

case "${DESKTOP}" in
    xfce4)
        if ! command -v startxfce4 >/dev/null 2>&1; then
            echo "[fedoraflow-launch] ERROR: startxfce4 not found in PATH=${PATH}. Run install_xfce4.sh first." >&2
            exit 127
        fi
        echo "[fedoraflow-launch] Launching stock Fedora XFCE4 on DISPLAY=${DISPLAY} (TMPDIR=${TMPDIR}, XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR})..."
        startxfce4
        ;;
    lxqt)
        if ! command -v startlxqt >/dev/null 2>&1; then
            echo "[fedoraflow-launch] ERROR: startlxqt not found in PATH=${PATH}. Run install_lxqt.sh first." >&2
            exit 127
        fi
        echo "[fedoraflow-launch] Launching stock Fedora LXQt on DISPLAY=${DISPLAY} (TMPDIR=${TMPDIR}, XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR})..."
        startlxqt
        ;;
esac
