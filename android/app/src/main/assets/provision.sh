#!/bin/sh
# Built from templates/mint/provision.sh by tools/templates/make-catalog.py --builtin;
# edit that (and templates/common/), not this file.
# Linux Mint, Virtola's built-in template: Cinnamon with Linux Mint's tools
# and look (LMDE 7), on Debian 13. Built into the app's assets by
# tools/templates/make-catalog.py --builtin.
# ---- common/base.sh (templates/common/base.sh) ----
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
# ---- end of common/base.sh ----

virtola_base_system

step "Installing the desktop"
$APT install cinnamon-core nemo xfce4-terminal firefox-esr xvfb

# Cinnamon's compositor needs it (see the function).
virtola_newer_mesa

# Machines set up with Virtola 0.1 used VNC; the display now goes through Xvfb.
$APT purge tigervnc-standalone-server tigervnc-tools novnc python3-websockify \
    2>/dev/null || true
$APT autoremove

# Linux Mint's own tools and themes, from LMDE 7 ("gigi", which is built on
# Debian 13 like this machine). Mint publishes no arm64 packages, so only its
# architecture independent ones (_all.deb) can be installed; Cinnamon, Nemo
# and the rest stay Debian's. Mint's repository is added to apt with its
# amd64 package lists, which hold the _all packages too; amd64 itself is
# known to dpkg only for that, and every amd64 package is pinned to -1, so
# none is ever installed. Debian's own sources stay arm64 only.
#
# Mint's _all packages built along with binary ones (muffin-common,
# cinnamon-l10n, ...) belong to its Cinnamon 6.6, not to Debian's: from the
# components other than main, only the packages listed in MINT_EXTRA may be
# installed. main holds Mint's own tools, all of them _all.
#
# The repository's key comes from linuxmint-keyring, pinned by its SHA-256;
# apt checks everything else. packages.linuxmint.com is Mint's default
# source; apt's signature check makes HTTP safe for it, as for Debian's.
MINT_REPO=http://packages.linuxmint.com
MINT_SUITE=gigi
MINT_KEYRING_DEB=pool/main/l/linuxmint-keyring/linuxmint-keyring_2022.06.21_all.deb
MINT_KEYRING_SHA=b71be690c543112ea7b65f43e9bbce9a3f17dd5cc784074858f0824154942a99
MINT_KEYRING_SOURCES="https://ftp.fau.de/mint/packages https://mirror.netcologne.de/linuxmint/packages $MINT_REPO"
# Outside main: LMDE's base-files and adduser (which make the machine say
# it is LMDE 7), Software Sources (mintsources) and dependencies of Mint's
# tools.
MINT_EXTRA="base-files adduser python3-defer app-install-data mintsources
    python3-repolib"
# What LMDE's desktop brings that works in a machine. Left out: the boot and
# login parts (GRUB and Plymouth themes, slick-greeter, live-installer),
# Timeshift and the driver manager, and mint-artwork, which pulls 380 MB of
# cursors (its logos and backgrounds are copied below). Flatpak, which the Software Manager recommends, is left out:
# its apps cannot run in a machine (bubblewrap fails in proot), and the
# Software Manager works without it, with Debian's packages only.
# packagekit is Debian's: the Software Manager (mint-common)
# works out what an install changes through the PackageKit daemon, but only
# depends on its library; LMDE ships the daemon anyway.
MINT_PKGS="linuxmint-keyring mint-common mint-info-cinnamon mint-mirrors
    mint-upgrade-info mint-translations mintsystem python3-xapp python3-defer
    xapp-symbolic-icons aptkit mint-themes mint-x-icons mint-y-icons
    mintupdate mintinstall app-install-data mintwelcome captain mintreport
    mintlocale iso-flag-png folder-color-switcher sticky webapp-manager bulky
    packagekit"
MINT_LEFT_OUT="flatpak gir1.2-flatpak-1.0"

step "Adding Linux Mint's packages"
if ! dpkg-query -W -f '${db:Status-Status}' linuxmint-keyring 2>/dev/null | grep -q installed; then
    for src in $MINT_KEYRING_SOURCES; do
        rm -f /tmp/linuxmint-keyring.deb
        $CURL -o /tmp/linuxmint-keyring.deb "$src/$MINT_KEYRING_DEB" || continue
        if echo "$MINT_KEYRING_SHA  /tmp/linuxmint-keyring.deb" | sha256sum -c --status; then
            dpkg -i /tmp/linuxmint-keyring.deb
            break
        fi
        echo "warning: linuxmint-keyring from $src does not match its checksum"
    done
    rm -f /tmp/linuxmint-keyring.deb
fi
if dpkg-query -W -f '${db:Status-Status}' linuxmint-keyring 2>/dev/null | grep -q installed; then
    dpkg --add-architecture amd64
    # Debian's sources: arm64 only, in both formats.
    for f in /etc/apt/sources.list /etc/apt/sources.list.d/*.list; do
        [ -f "$f" ] && sed -i 's/^\(deb\(-src\)\?\) \(http\|https\|file\|cdrom\)/\1 [arch=arm64] \3/' "$f"
    done
    for f in /etc/apt/sources.list.d/*.sources; do
        [ -f "$f" ] && ! grep -q '^Architectures:' "$f" && sed -i '/^Types:/a Architectures: arm64' "$f"
    done
    # The line as Software Sources writes it, which finds the mirror as the
    # line's second word: without [arch=amd64]. apt notes that the
    # repository has no arm64 packages and reads the amd64 lists.
    echo "deb $MINT_REPO $MINT_SUITE main upstream import backport" \
        > /etc/apt/sources.list.d/official-package-repositories.list
    # Software Sources writes that file from this template, which on LMDE
    # holds Debian's sources too, without [arch=arm64]: apt would read
    # Debian's amd64 lists as well, and every source twice. Debian's
    # sources stay in sources.list, so the template keeps Mint's line only.
    template=/usr/share/mintsources/$MINT_SUITE/official-package-repositories.list
    dpkg-divert --package virtola --rename --divert "$template.lmde" --add "$template"
    mkdir -p "$(dirname "$template")"
    echo 'deb $mirror $codename main upstream import backport $optionalcomponents' > "$template"
    # apt takes the first record that names a package (patterns like ?not
    # are not read here): MINT_EXTRA first, then everything else outside
    # main. The last record only sets what Mint's tools look for, the "Mint
    # layer" at 700, as on LMDE.
    {
        printf 'Package: *:amd64\nPin: release *\nPin-Priority: -1\n\n'
        printf 'Package: %s\nPin: release o=linuxmint\nPin-Priority: 700\n\n' "$(echo $MINT_EXTRA)"
        for comp in upstream import backport; do
            printf 'Package: /.*/\nPin: release o=linuxmint,c=%s\nPin-Priority: -1\n\n' "$comp"
        done
        printf 'Package: *\nPin: release o=linuxmint,c=upstream\nPin-Priority: 700\n'
    } > /etc/apt/preferences.d/virtola-mint.pref
    apt-get $NET update
    # A trailing - keeps a package out (apt skips it as a recommendation).
    # shellcheck disable=SC2086,SC2046 # one word per package
    $APT install $MINT_PKGS $MINT_EXTRA $(for p in $MINT_LEFT_OUT; do echo "$p-"; done) || echo "warning: Linux Mint's packages could not be installed"
    # Mint's logos (the menu's and the Welcome Screen's) and backgrounds,
    # copied from mint-artwork without installing it: it depends on 380 MB
    # of cursors, and its gsettings overrides would replace the machine's
    # theme. apt checks the download like any package.
    rm -rf /tmp/mint-artwork /tmp/mint-artwork_*.deb
    if (cd /tmp && apt-get $NET download mint-artwork) &&
        dpkg-deb -x /tmp/mint-artwork_*.deb /tmp/mint-artwork; then
        art=/tmp/mint-artwork/usr/share
        mkdir -p /usr/share/icons/hicolor/scalable/apps /usr/share/backgrounds \
            /usr/share/cinnamon-background-properties \
            /usr/share/cinnamon/applets/menu@cinnamon.org
        cp "$art"/icons/hicolor/scalable/apps/linuxmint-logo* /usr/share/icons/hicolor/scalable/apps/
        cp -r "$art/backgrounds/linuxmint" /usr/share/backgrounds/
        cp "$art/cinnamon-background-properties/linuxmint.xml" /usr/share/cinnamon-background-properties/
        cp "$art/cinnamon/applets/menu@cinnamon.org/settings-override.json" \
            /usr/share/cinnamon/applets/menu@cinnamon.org/
        gtk-update-icon-cache -q -f /usr/share/icons/hicolor || true
    else
        echo "warning: Linux Mint's logos could not be added"
    fi
    rm -rf /tmp/mint-artwork /tmp/mint-artwork_*.deb
else
    echo "warning: Linux Mint's packages not installed (no verified keyring)"
fi

step "Configuring the desktop"
USER_HOME="$(getent passwd "$USER_NAME" | cut -d: -f6)"
# gsettings needs a running session, so the theme is applied on first login.
# Only once: provisioning runs again when the setup version changes and must
# not undo what the user has chosen since. The script stays after its run.
if [ ! -e "$USER_HOME/.config/virtola-first-run.sh" ]; then
mkdir -p "$USER_HOME/.config/autostart"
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
fi

virtola_boot_script <<'EOF'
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

step "Cleaning up"
apt-get clean

step "Done"
