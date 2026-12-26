#!/usr/bin/env bash
# FedoraFlow-Android — Minimal stock Fedora 44 ARM64 XFCE4 desktop installer (idempotent).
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

detect_pkg_mgr() {
    if command -v dnf5 >/dev/null 2>&1; then
        echo "dnf5"
    elif command -v dnf >/dev/null 2>&1; then
        echo "dnf"
    else
        log "ERROR: Neither dnf5 nor dnf found in PATH=${PATH}" >&2
        exit 127
    fi
}

install_pkg_group() {
    local pm="$1"
    local required="$2"
    shift 2
    local pkgs=("$@")
    local failed=()

    if [[ "${#pkgs[@]}" -eq 0 ]]; then
        return 0
    fi

    # Try batch install first for speed with dnf5/dnf flags.
    local extra_flags=(--setopt=install_weak_deps=False --skip-unavailable)
    if [[ "${required}" == "optional" ]]; then
        extra_flags+=(--skip-broken)
    fi

    if "${pm}" install -y "${extra_flags[@]}" "${pkgs[@]}"; then
        return 0
    fi

    log "Batch ${required} install returned non-zero; retrying individually to identify exact failed packages..."
    for pkg in "${pkgs[@]}"; do
        if ! "${pm}" install -y --setopt=install_weak_deps=False --skip-unavailable "${pkg}"; then
            failed+=("${pkg}")
            log "FAILED_PACKAGE (${required}): ${pkg}"
        fi
    done

    if [[ "${#failed[@]}" -gt 0 ]]; then
        log "FAILED_PACKAGES (${required}): ${failed[*]}"
        if [[ "${required}" == "core" ]]; then
            # Allow verification of startxfce4 to decide fatal vs recoverable missing optional extras.
            return 0
        fi
    fi
}

main() {
    mkdir -p "${MARKER_DIR}"
    if [[ -f "${MARKER_FILE}" && "${FORCE}" -eq 0 ]]; then
        if command -v startxfce4 >/dev/null 2>&1; then
            log "XFCE4 already installed and verified (${MARKER_FILE}). Pass --force to reinstall."
            exit 0
        fi
        log "Marker exists but startxfce4 is missing; repairing XFCE4 installation..."
    fi

    local pm
    pm="$(detect_pkg_mgr)"
    log "Using package manager: ${pm}"

    # Verified Fedora 44 ARM64 core XFCE4 session & utilities (lowercase thunar, split X11 tools).
    local core_packages=(
        xfce4-session
        xfwm4
        xfce4-panel
        xfdesktop
        xfce4-terminal
        xfce4-settings
        xfce4-appfinder
        thunar
        xfce4-notifyd
        dbus-x11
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
    )

    # Allow Firebase Remote Config to override the package list dynamically at runtime.
    if [[ -n "${FEDORAFLOW_XFCE4_PACKAGES:-}" ]]; then
        read -r -a core_packages <<< "${FEDORAFLOW_XFCE4_PACKAGES}"
        log "Using Remote Config XFCE4 package list (${#core_packages[@]} packages)."
    fi

    local optional_packages=(
        xorg-x11-xinit
        at-spi2-core
        python3-pyatspi
    )

    log "Installing core stock Fedora XFCE4 desktop (${#core_packages[@]} packages)..."
    install_pkg_group "${pm}" "core" "${core_packages[@]}"

    log "Installing optional XFCE4 accessibility & session helpers (${#optional_packages[@]} packages)..."
    install_pkg_group "${pm}" "optional" "${optional_packages[@]}"

    # Keep sudo readable by PRoot's loader in case it was pulled in or updated.
    chmod u+r,a+rx /usr/bin/sudo 2>/dev/null || true

    # Disable xfwm4 compositing for low latency on Mali/mobile X11 while preserving
    # pure default Linux window controls and Fedora's stock XFCE4 theme/layout.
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
    <property name="button_layout" type="string" value="O|HMC"/>
  </property>
</channel>
EOF
    fi

    "${pm}" clean all >/dev/null 2>&1 || true

    # Hard verification gate: never write .done marker or report 100% if startxfce4 is absent.
    if ! command -v startxfce4 >/dev/null 2>&1; then
        log "ERROR: startxfce4 binary still missing after ${pm} install! Check FAILED_PACKAGES above." >&2
        exit 1
    fi

    date -u +"%Y-%m-%dT%H:%M:%SZ" > "${MARKER_FILE}"
    log "VERIFIED: $(command -v startxfce4)"
    log "XFCE4 installation complete."
}

main "$@"
