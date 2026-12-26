#!/usr/bin/env bash
# FedoraFlow-Android — Minimal stock Fedora LXQt desktop installation (idempotent).
set -euo pipefail

export container="${container:-proot-distro}"
export LANG="${LANG:-C.UTF-8}"
export LC_ALL="${LC_ALL:-C.UTF-8}"

MARKER_DIR="/var/lib/fedoraflow"
MARKER_FILE="${MARKER_DIR}/desktop_lxqt.done"
FORCE=0

if [[ "${1:-}" == "--force" ]]; then
    FORCE=1
fi

log() {
    printf '[fedoraflow-lxqt] %s\n' "$*"
}

main() {
    mkdir -p "${MARKER_DIR}"
    if [[ -f "${MARKER_FILE}" && "${FORCE}" -eq 0 ]]; then
        log "LXQt already installed (${MARKER_FILE}). Pass --force to reinstall."
        exit 0
    fi

    # Pure stock ARM Fedora LXQt package set using Fedora 44 split X11 utilities.
    local packages=(
        lxqt-session
        lxqt-panel
        lxqt-runner
        lxqt-config
        lxqt-notificationd
        lxqt-qtplugin
        openbox
        pcmanfm-qt
        qterminal
        dbus-x11
        xorg-x11-xinit
        xrandr
        xrdb
        xset
        xsetroot
        xhost
        xmodmap
        xdpyinfo
        xprop
        xwininfo
        dejavu-sans-fonts
        dejavu-sans-mono-fonts
        adwaita-icon-theme
        xdg-utils
        at-spi2-core
        python3-pyatspi
    )

    log "Installing stock Fedora LXQt desktop (${#packages[@]} packages)..."
    dnf install -y --skip-unavailable --setopt=install_weak_deps=False "${packages[@]}"

    # Keep sudo readable by PRoot's loader in case it was pulled in or updated.
    chmod u+r,a+rx /usr/bin/sudo 2>/dev/null || true

    # Pre-configure Openbox as default LXQt window manager to avoid first-run dialog
    # while keeping stock Fedora/LXQt panels, icons, and standard Linux window controls.
    local lxqt_conf_dir="${HOME:-/root}/.config/lxqt"
    local session_conf="${lxqt_conf_dir}/session.conf"
    if [[ ! -f "${session_conf}" ]]; then
        mkdir -p "${lxqt_conf_dir}"
        cat > "${session_conf}" <<'EOF'
[General]
window_manager=openbox
EOF
    fi

    dnf clean all >/dev/null 2>&1 || true

    date -u +"%Y-%m-%dT%H:%M:%SZ" > "${MARKER_FILE}"
    log "LXQt installation complete."
}

main "$@"
