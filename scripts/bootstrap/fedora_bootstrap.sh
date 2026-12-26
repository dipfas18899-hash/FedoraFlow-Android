#!/usr/bin/env bash
# FedoraFlow-Android — Guest base bootstrap script for Fedora ARM64 under PRoot / AVF.
# Idempotent and safe to re-run without systemd or root kernel privileges.
set -euo pipefail

export container="${container:-proot-distro}"
export LANG="${LANG:-C.UTF-8}"
export LC_ALL="${LC_ALL:-C.UTF-8}"

MARKER_DIR="/var/lib/fedoraflow"
MARKER_FILE="${MARKER_DIR}/bootstrap.done"
FORCE=0

if [[ "${1:-}" == "--force" ]]; then
    FORCE=1
fi

log() {
    printf '[fedoraflow-bootstrap] %s\n' "$*"
}

fix_sudo_permissions() {
    # Fedora ships /usr/bin/sudo execute-only (04111), which PRoot's non-root loader cannot read.
    chmod u+r,a+rx /usr/bin/sudo 2>/dev/null || true
    if [[ -e /usr/bin/sudo ]] && [[ ! -r /usr/bin/sudo ]]; then
        chmod 0755 /usr/bin/sudo 2>/dev/null || true
    fi
}

ensure_resolv_conf() {
    if [[ -L /etc/resolv.conf ]]; then
        rm -f /etc/resolv.conf
    fi
    if [[ ! -s /etc/resolv.conf ]]; then
        cat > /etc/resolv.conf <<'EOF'
# Managed by FedoraFlow-Android
nameserver 1.1.1.1
nameserver 8.8.8.8
nameserver 9.9.9.9
options timeout:2 attempts:3
EOF
        chmod 0644 /etc/resolv.conf 2>/dev/null || true
    fi
}

ensure_hosts_and_machine_id() {
    if [[ -L /etc/hosts ]]; then
        rm -f /etc/hosts
    fi
    if [[ ! -s /etc/hosts ]]; then
        cat > /etc/hosts <<'EOF'
127.0.0.1 localhost localhost.localdomain fedoraflow
::1 localhost ip6-localhost ip6-loopback fedoraflow
EOF
        chmod 0644 /etc/hosts 2>/dev/null || true
    fi

    if [[ -L /etc/machine-id ]]; then
        rm -f /etc/machine-id
    fi
    if [[ ! -s /etc/machine-id ]]; then
        if command -v dbus-uuidgen >/dev/null 2>&1; then
            dbus-uuidgen > /etc/machine-id
        elif [[ -r /proc/sys/kernel/random/uuid ]]; then
            tr -d '-' < /proc/sys/kernel/random/uuid > /etc/machine-id
        else
            python3 -c 'import uuid; print(uuid.uuid4().hex)' > /etc/machine-id
        fi
        chmod 0444 /etc/machine-id 2>/dev/null || true
    fi
}

configure_dnf() {
    mkdir -p /etc/dnf
    local dnf_conf="/etc/dnf/dnf.conf"
    if [[ ! -f "${dnf_conf}" ]]; then
        cat > "${dnf_conf}" <<'EOF'
[main]
gpgcheck=True
installonly_limit=3
clean_requirements_on_remove=True
best=False
skip_if_unavailable=True
EOF
    fi

    set_dnf_option() {
        local key="$1"
        local value="$2"
        if grep -qE "^${key}=" "${dnf_conf}"; then
            sed -i "s|^${key}=.*|${key}=${value}|" "${dnf_conf}"
        else
            printf '%s=%s\n' "${key}" "${value}" >> "${dnf_conf}"
        fi
    }

    set_dnf_option "fastestmirror" "True"
    set_dnf_option "max_parallel_downloads" "6"
    set_dnf_option "timeout" "30"
    set_dnf_option "retries" "5"
    set_dnf_option "keepcache" "False"
    set_dnf_option "install_weak_deps" "False"
}

ensure_runtime_dir() {
    mkdir -p /tmp/runtime-dir
    chmod 0700 /tmp/runtime-dir 2>/dev/null || true
    chmod 1777 /tmp 2>/dev/null || true
}

install_chromium_wrappers() {
    # Export Chromium/Electron/QtWebEngine no-sandbox defaults for login shells.
    mkdir -p /etc/profile.d /usr/local/bin
    cat > /etc/profile.d/fedoraflow.sh <<'EOF'
export container=proot-distro
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/runtime-dir}"
export ELECTRON_DISABLE_SANDBOX=1
export CHROME_NO_SANDBOX=1
export CHROMIUM_FLAGS="--no-sandbox --disable-dev-shm-usage"
export QTWEBENGINE_DISABLE_SANDBOX=1
EOF
    chmod 0644 /etc/profile.d/fedoraflow.sh

    cat > /usr/local/bin/chromium-fedoraflow <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
for candidate in /usr/bin/chromium-browser /usr/bin/chromium /usr/bin/google-chrome /usr/lib64/chromium-browser/chromium-browser; do
    if [[ -x "${candidate}" ]]; then
        exec "${candidate}" --no-sandbox --disable-dev-shm-usage "$@"
    fi
done
echo "No Chromium or Chrome binary found. Install one with: dnf install -y chromium" >&2
exit 127
EOF
    chmod 0755 /usr/local/bin/chromium-fedoraflow

    cat > /usr/local/bin/electron-fedoraflow <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
export ELECTRON_DISABLE_SANDBOX=1
for candidate in /usr/bin/electron /usr/local/bin/electron-bin; do
    if [[ -x "${candidate}" ]]; then
        exec "${candidate}" --no-sandbox --disable-dev-shm-usage "$@"
    fi
done
echo "No Electron binary found in PATH." >&2
exit 127
EOF
    chmod 0755 /usr/local/bin/electron-fedoraflow
}

main() {
    mkdir -p "${MARKER_DIR}"

    # Always refresh critical rootless fixes even if bootstrap already ran.
    fix_sudo_permissions
    ensure_resolv_conf
    ensure_hosts_and_machine_id
    ensure_runtime_dir

    if [[ -f "${MARKER_FILE}" && "${FORCE}" -eq 0 ]]; then
        log "Bootstrap already completed (${MARKER_FILE}); verified base configuration."
        exit 0
    fi

    log "Configuring DNF defaults (fastestmirror, timeout, retries)..."
    configure_dnf

    log "Installing base FedoraFlow packages..."
    dnf install -y --skip-unavailable --setopt=install_weak_deps=False \
        dbus-x11 \
        python3-dbus \
        python3-gobject \
        mesa-dri-drivers \
        mesa-vulkan-drivers \
        glx-utils \
        xterm \
        ca-certificates \
        sudo

    # Re-apply sudo fix after dnf installs or upgrades sudo.
    fix_sudo_permissions

    log "Installing Chromium/Electron --no-sandbox wrappers..."
    install_chromium_wrappers

    dnf clean all >/dev/null 2>&1 || true

    date -u +"%Y-%m-%dT%H:%M:%SZ" > "${MARKER_FILE}"
    log "Bootstrap complete."
}

main "$@"
