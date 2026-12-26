#!/usr/bin/env bash
# FedoraFlow-Android — Minimal Fedora XFCE4 desktop installation (idempotent).
set -euo pipefail

export container="${container:-proot-distro}"
export LANG="${LANG:-C.UTF-8}"
export LC_ALL="${LC_ALL:-C.UTF-8}"

MARKER_DIR="/var/lib/fedoraflow"
MARKER_FILE="${MARKER_DIR}/desktop_xfce4.done"
FORCE=0

if [[ "${1:-}" == "--force" ]]; then
    FORCE=1
fi

log() {
    printf '[fedoraflow-xfce4] %s\n' "$*"
}

main() {
    mkdir -p "${MARKER_DIR}"
    if [[ -f "${MARKER_FILE}" && "${FORCE}" -eq 0 ]]; then
        log "XFCE4 already installed (${MARKER_FILE}). Pass --force to reinstall."
        exit 0
    fi

    # Edit this list to customize the minimal XFCE4 package footprint.
    local packages=(
        xfce4-session
        xfwm4
        xfce4-panel
        xfdesktop
        xfce4-terminal
        xfce4-settings
        xfce4-appfinder
        Thunar
        xfce4-notifyd
        dbus-x11
        xorg-x11-xinit
        xorg-x11-server-utils
        xorg-x11-utils
        dejavu-sans-fonts
        dejavu-sans-mono-fonts
        adwaita-icon-theme
        xdg-utils
    )

    log "Installing minimal XFCE4 desktop (${#packages[@]} packages)..."
    dnf install -y --setopt=install_weak_deps=False "${packages[@]}"

    # Keep sudo readable by PRoot's loader in case it was pulled in or updated.
    chmod u+r,a+rx /usr/bin/sudo 2>/dev/null || true

    # Disable xfwm4 compositing by default for lower latency on software/mobile X11 backends.
    local xfconf_dir="${HOME:-/root}/.config/xfce4/xfconf/xfce-perchannel-xml"
    local xfwm_xml="${xfconf_dir}/xfwm4.xml"
    if [[ ! -f "${xfwm_xml}" ]]; then
        mkdir -p "${xfconf_dir}"
        cat > "${xfwm_xml}" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfwm4" version="1.0">
  <property name="general" type="empty">
    <property name="use_compositing" type="bool" value="false"/>
    <property name="vblank_mode" type="string" value="off"/>
  </property>
</channel>
EOF
    fi

    dnf clean all >/dev/null 2>&1 || true

    date -u +"%Y-%m-%dT%H:%M:%SZ" > "${MARKER_FILE}"
    log "XFCE4 installation complete."
}

main "$@"
