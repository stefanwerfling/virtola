# Virtola's shared provisioning: what every template's machine needs.
# Included into each template's provision.sh when it is built
# (tools/templates/make-catalog.py, "#virtola-include common/base.sh"); the
# template then calls the functions below. Runs inside the container as
# (fake) root, and must stay idempotent: setting a machine up again runs it
# again after a failure or a new version.
#
# Environment (set by MachineInstaller):
#   VIRTOLA_LOCALE   e.g. de_DE.UTF-8
#   VIRTOLA_TZ       e.g. Europe/Berlin
#   VIRTOLA_USER     desktop user name
set -eu

LOCALE="${VIRTOLA_LOCALE:-en_US.UTF-8}"
TZ_NAME="${VIRTOLA_TZ:-UTC}"
USER_NAME="${VIRTOLA_USER:-dev}"

export DEBIAN_FRONTEND=noninteractive
# Mobile networks drop connections now and then; retry instead of failing.
NET="-o Acquire::Retries=5 -o Acquire::http::Timeout=60"
APT="apt-get -y $NET -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"
CURL="curl -fsSL --retry 5 --retry-delay 3 --connect-timeout 30"

step() { echo "VIRTOLA_STEP $*"; }

# Packages, language and time zone, and the desktop user with sudo.
virtola_base_system() {
    step "Updating package lists"
    # A setup broken off while dpkg ran leaves packages half configured.
    dpkg --configure -a || true
    apt-get $NET update

    step "Upgrading the system"
    $APT full-upgrade

    step "Installing base packages"
    $APT install sudo locales tzdata ca-certificates curl wget unzip xz-utils \
        dbus-x11 x11-xkb-utils x11-xserver-utils xdg-utils \
        fonts-dejavu fonts-noto-core nano gpgv

    step "Setting language and time zone"
    if ! grep -q "^${LOCALE} " /etc/locale.gen 2>/dev/null; then
        sed -i "s/^# *\(${LOCALE} \)/\1/" /etc/locale.gen
        grep -q "^${LOCALE} " /etc/locale.gen || echo "${LOCALE} UTF-8" >> /etc/locale.gen
    fi
    locale-gen
    update-locale LANG="$LOCALE"
    if [ -e "/usr/share/zoneinfo/$TZ_NAME" ]; then
        ln -sf "/usr/share/zoneinfo/$TZ_NAME" /etc/localtime
        echo "$TZ_NAME" > /etc/timezone
    fi

    step "Creating user $USER_NAME"
    if ! id "$USER_NAME" >/dev/null 2>&1; then
        useradd -m -s /bin/bash -G sudo "$USER_NAME"
        passwd -d "$USER_NAME"
    fi
    echo "$USER_NAME ALL=(ALL) NOPASSWD:ALL" > "/etc/sudoers.d/$USER_NAME"
    chmod 440 "/etc/sudoers.d/$USER_NAME"
}

# Mesa from backports: Cinnamon's compositor (Zink) in Debian 13's Mesa 25.0
# leaks a file descriptor per frame on kernels without dma-buf sync files
# (Android phones run 5.15 and older), until windows can no longer be shown.
# Every installed package built from Mesa moves along, as they need the same
# version; installed from backports, they keep their updates from there.
virtola_newer_mesa() {
    step "Installing newer graphics drivers"
    . /etc/os-release
    # LMDE's base-files (below) names its own release; Debian's is then in
    # DEBIAN_CODENAME.
    DEBIAN_RELEASE="${DEBIAN_CODENAME:-$VERSION_CODENAME}"
    echo "deb [arch=arm64] http://deb.debian.org/debian ${DEBIAN_RELEASE}-backports main" \
        > /etc/apt/sources.list.d/virtola-backports.list
    apt-get $NET update
    MESA_PKGS="$(dpkg-query -W -f '${db:Status-Status} ${Package} ${source:Package}\n' |
        awk '$1 == "installed" && $3 == "mesa" { print $2 }')"
    # shellcheck disable=SC2086 # one word per package
    [ -z "$MESA_PKGS" ] || $APT install -t "${DEBIAN_RELEASE}-backports" $MESA_PKGS
}

# Installs /usr/local/lib/virtola/boot.sh, which Virtola runs to start the
# machine's desktop: the X server and system D-Bus as here, then the
# template's session, read from stdin. The session part sees D (display
# number), U (user) and HOME_DIR, and must end in an exec that lasts as long
# as the session.
virtola_boot_script() {
    step "Installing the desktop boot script"
    mkdir -p /usr/local/lib/virtola
    {
        cat <<'EOF'
#!/bin/sh
# Virtola boot script: runs while the machine is running; the machine stops
# when it exits. Started by Virtola with:
#   VIRTOLA_DISPLAY   X display number
#   VIRTOLA_WIDTH     screen width in pixels
#   VIRTOLA_HEIGHT    screen height in pixels
#   VIRTOLA_USER      desktop user
#   VIRTOLA_X_SERVER  "native" if Virtola already runs the X server outside
#                     the machine (faster); otherwise Xvfb is started here
#   VIRTOLA_GPU       "turnip" if OpenGL runs on the GPU through Turnip
# Virtola shows the framebuffer from /tmp/virtola-fb/$VIRTOLA_DISPLAY and
# sends input through the X socket. Only the socket file is used (no TCP, no
# abstract socket), so other Android apps cannot connect.
set -eu
D="$VIRTOLA_DISPLAY"
U="${VIRTOLA_USER:-dev}"
HOME_DIR="$(getent passwd "$U" | cut -d: -f6)"
FB="/tmp/virtola-fb/$D"

if [ "${VIRTOLA_X_SERVER:-}" != native ]; then
    rm -rf "/tmp/.X$D-lock" "/tmp/.X11-unix/X$D" "$FB"
fi
# .ICE-unix: the session manager's XSMP socket; a non-root user cannot create it,
# and without it no session component can register (the session then aborts).
mkdir -p /tmp/.X11-unix /tmp/.ICE-unix "$FB"
chmod 1777 /tmp/.X11-unix /tmp/.ICE-unix

if [ "${VIRTOLA_X_SERVER:-}" != native ]; then
    Xvfb ":$D" -screen 0 "${VIRTOLA_WIDTH}x${VIRTOLA_HEIGHT}x24" -dpi 96 \
        -fbdir "$FB" -nolisten tcp -nolisten local +extension RANDR &
    for _ in 1 2 3 4 5 6 7 8 9 10; do
        [ -S "/tmp/.X11-unix/X$D" ] && break
        sleep 0.5
    done
fi

# No systemd here: start the system D-Bus the session needs ourselves.
mkdir -p /run/dbus
rm -f /run/dbus/pid
dbus-daemon --system --fork

EOF
        cat
    } > /usr/local/lib/virtola/boot.sh
    chmod +x /usr/local/lib/virtola/boot.sh
}
