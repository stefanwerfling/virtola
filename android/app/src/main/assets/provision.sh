#!/bin/sh
# Virtola desktop provisioning. Runs inside the container as (fake) root.
# Idempotent: safe to run again after a failure.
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

step "Updating package lists"
# A setup broken off while dpkg ran leaves packages half configured.
dpkg --configure -a || true
apt-get $NET update

step "Upgrading the system"
$APT full-upgrade

step "Installing base packages"
$APT install sudo locales tzdata ca-certificates curl wget unzip xz-utils \
    dbus-x11 x11-xkb-utils x11-xserver-utils xdg-utils \
    fonts-dejavu fonts-noto-core nano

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

step "Installing the desktop"
$APT install cinnamon-core nemo xfce4-terminal firefox-esr xvfb

# Mesa from backports: Cinnamon's compositor (Zink) in Debian 13's Mesa 25.0
# leaks a file descriptor per frame on kernels without dma-buf sync files
# (Android phones run 5.15 and older), until windows can no longer be shown.
# Every installed package built from Mesa moves along, as they need the same
# version; installed from backports, they keep their updates from there.
step "Installing newer graphics drivers"
. /etc/os-release
echo "deb http://deb.debian.org/debian ${VERSION_CODENAME}-backports main" \
    > /etc/apt/sources.list.d/virtola-backports.list
apt-get $NET update
MESA_PKGS="$(dpkg-query -W -f '${db:Status-Status} ${Package} ${source:Package}\n' |
    awk '$1 == "installed" && $3 == "mesa" { print $2 }')"
# shellcheck disable=SC2086 # one word per package
[ -z "$MESA_PKGS" ] || $APT install -t "${VERSION_CODENAME}-backports" $MESA_PKGS

# Machines set up with Virtola 0.1 used VNC; the display now goes through Xvfb.
$APT purge tigervnc-standalone-server tigervnc-tools novnc python3-websockify \
    2>/dev/null || true
$APT autoremove

# Mint themes are architecture independent (_all.deb), from Linux Mint's pool.
# packages.linuxmint.com has no HTTPS and these files come without apt's
# signature check, so each one is pinned by its SHA-256: a file that does not
# match is never installed. HTTPS mirrors first; the hash makes any source safe.
MINT_SOURCES="https://ftp.fau.de/mint/packages https://mirror.netcologne.de/linuxmint/packages http://packages.linuxmint.com"
install_mint_pkg() {
    deb="$1"
    sha="$2"
    name="${deb%%_*}"
    for src in $MINT_SOURCES; do
        rm -f "/tmp/$deb"
        $CURL -o "/tmp/$deb" "$src/pool/main/m/$name/$deb" || continue
        if echo "$sha  /tmp/$deb" | sha256sum -c --status; then
            $APT install "/tmp/$deb" || echo "warning: $name could not be installed"
            rm -f "/tmp/$deb"
            return 0
        fi
        echo "warning: $deb from $src does not match its checksum"
    done
    rm -f "/tmp/$deb"
    echo "warning: $name not installed (no verified download)"
}

step "Installing Mint themes"
install_mint_pkg mint-x-icons_1.8.2_all.deb 17d59eb6d50f928fef65fdeb97f6bef51a0698ba3b69b726999c9f28b4f26269
install_mint_pkg mint-y-icons_1.9.9_all.deb 8d7b4d7609ebe1119f6b55dd7eecbf30a8c8a4c5f06b42814d82a67de75c0298
install_mint_pkg mint-themes_2.4.9_all.deb 2b7a1195e7817e23ea7e01da3373296c04579ac746102b4573daaa027effd00e

step "Configuring the desktop"
USER_HOME="$(getent passwd "$USER_NAME" | cut -d: -f6)"
mkdir -p "$USER_HOME/.config/autostart"
# gsettings needs a running session, so the theme is applied on first login.
cat > "$USER_HOME/.config/virtola-first-run.sh" <<'EOF'
#!/bin/sh
if command -v gsettings >/dev/null; then
    gsettings set org.cinnamon.desktop.interface gtk-theme 'Mint-Y-Dark-Aqua'
    gsettings set org.cinnamon.desktop.interface icon-theme 'Mint-Y-Aqua'
    gsettings set org.cinnamon.theme name 'Mint-Y-Dark-Aqua'
    gsettings set org.cinnamon.desktop.wm.preferences theme 'Mint-Y-Dark-Aqua'
    gsettings set org.gnome.desktop.interface gtk-theme 'Mint-Y-Dark-Aqua'
    gsettings set org.gnome.desktop.interface icon-theme 'Mint-Y-Aqua'
    # No screen locking: Android already locks the device.
    gsettings set org.cinnamon.desktop.screensaver lock-enabled false
    gsettings set org.cinnamon.desktop.session idle-delay 0
fi 2>/dev/null
rm -f "$HOME/.config/autostart/virtola-first-run.desktop"
EOF
chmod +x "$USER_HOME/.config/virtola-first-run.sh"
cat > "$USER_HOME/.config/autostart/virtola-first-run.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Virtola first run
Exec=$USER_HOME/.config/virtola-first-run.sh
X-GNOME-Autostart-enabled=true
EOF
chown -R "$USER_NAME:$USER_NAME" "$USER_HOME/.config"

step "Installing the desktop boot script"
mkdir -p /usr/local/lib/virtola
cat > /usr/local/lib/virtola/boot.sh <<'EOF'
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
# .ICE-unix: cinnamon-session's XSMP socket; a non-root user cannot create it,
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

# Cinnamon's full session when OpenGL runs on the GPU through Turnip
# (VIRTOLA_GPU=turnip); it costs less CPU than cinnamon2d there. Otherwise
# cinnamon2d, Cinnamon's session for software rendering, which virgl's
# virpipe driver also counts as.
SESSION=cinnamon2d
if [ "${VIRTOLA_GPU:-}" = turnip ]; then
    SESSION=cinnamon
fi

echo "VIRTOLA_READY display=:$D"
# Without logind the session type must come from the environment: otherwise
# muffin exits ("Unsupported session type") and the session aborts.
exec su "$U" -s /bin/sh -c "cd '$HOME_DIR' && \
    DISPLAY=:$D XDG_SESSION_TYPE=x11 XDG_SESSION_DESKTOP=cinnamon \
    DESKTOP_SESSION=cinnamon XDG_CURRENT_DESKTOP=X-Cinnamon \
    exec dbus-launch --exit-with-session cinnamon-session --session $SESSION"
EOF
chmod +x /usr/local/lib/virtola/boot.sh

step "Cleaning up"
apt-get clean

step "Done"
