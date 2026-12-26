#!/usr/bin/env bash
# FedoraFlow-Android — Minimal stock Fedora 44 ARM64 LXQt desktop installer (idempotent).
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
    fi
}

main() {
    mkdir -p "${MARKER_DIR}"
    if [[ -f "${MARKER_FILE}" && "${FORCE}" -eq 0 ]]; then
        if command -v startlxqt >/dev/null 2>&1; then
            log "LXQt already installed and verified (${MARKER_FILE}). Pass --force to reinstall."
            exit 0
        fi
        log "Marker exists but startlxqt is missing; repairing LXQt installation..."
    fi

    local pm
    pm="$(detect_pkg_mgr)"
    log "Using package manager: ${pm}"

    # Verified Fedora 44 ARM64 core LXQt package set using split X11 utilities.
    local core_packages=(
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

    if [[ -n "${FEDORAFLOW_LXQT_PACKAGES:-}" ]]; then
        read -r -a core_packages <<< "${FEDORAFLOW_LXQT_PACKAGES}"
        log "Using Remote Config LXQt package list (${#core_packages[@]} packages)."
    fi

    local optional_packages=(
        xorg-x11-xinit
        at-spi2-core
        python3-pyatspi
    )

    log "Installing core stock Fedora LXQt desktop (${#core_packages[@]} packages)..."
    install_pkg_group "${pm}" "core" "${core_packages[@]}"

    log "Installing optional LXQt accessibility & session helpers (${#optional_packages[@]} packages)..."
    install_pkg_group "${pm}" "optional" "${optional_packages[@]}"

    chmod u+r,a+rx /usr/bin/sudo 2>/dev/null || true

    local lxqt_conf_dir="${HOME:-/root}/.config/lxqt"
    local session_conf="${lxqt_conf_dir}/session.conf"
    if [[ ! -f "${session_conf}" ]]; then
        mkdir -p "${lxqt_conf_dir}"
        cat > "${session_conf}" <<'EOF'
[General]
window_manager=openbox
EOF
    fi

    "${pm}" clean all >/dev/null 2>&1 || true

    # Hard verification gate: never write .done marker or report 100% if startlxqt is absent.
    if ! command -v startlxqt >/dev/null 2>&1; then
        log "ERROR: startlxqt binary still missing after ${pm} install! Check FAILED_PACKAGES above." >&2
        exit 1
    fi

    date -u +"%Y-%m-%dT%H:%M:%SZ" > "${MARKER_FILE}"
    log "VERIFIED: $(command -v startlxqt)"
    log "LXQt installation complete."
}

main "$@"
