#!/usr/bin/env bash
# Laeuft IM DEBIAN (proot) als root. Wird von install.sh aufgerufen,
# kann aber auch erneut ausgefuehrt werden (idempotent):
#   proot-distro login debian -- bash /root/kvm-setup/debian-setup.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=config.env
source "$SCRIPT_DIR/config.env"

export DEBIAN_FRONTEND=noninteractive
log()  { printf '\n\033[1;34m[debian] %s\033[0m\n' "$*"; }
warn() { printf '\033[1;33m[debian] WARNUNG: %s\033[0m\n' "$*" >&2; }
apt_install() { apt-get install -y "$@"; }

log "Paketlisten aktualisieren / System upgraden"
apt-get update
apt-get -y full-upgrade

log "Basis-Pakete"
apt_install sudo locales tzdata ca-certificates curl wget unzip xz-utils \
    dbus-x11 x11-xkb-utils xdg-utils fonts-dejavu fonts-noto-core \
    xfce4-terminal firefox-esr nano

log "Locale ($LOCALE) und Zeitzone ($TIMEZONE)"
sed -i "s/^# *\(${LOCALE//./\\.}\)/\1/" /etc/locale.gen
locale-gen
update-locale LANG="$LOCALE"
ln -sf "/usr/share/zoneinfo/$TIMEZONE" /etc/localtime
echo "$TIMEZONE" > /etc/timezone

log "Benutzer '$LINUX_USER' anlegen"
if ! id "$LINUX_USER" >/dev/null 2>&1; then
    useradd -m -s /bin/bash -G sudo "$LINUX_USER"
    passwd -d "$LINUX_USER"
fi
echo "$LINUX_USER ALL=(ALL) NOPASSWD:ALL" > "/etc/sudoers.d/$LINUX_USER"
chmod 440 "/etc/sudoers.d/$LINUX_USER"

log "Desktop installieren: $DESKTOP"
case "$DESKTOP" in
    cinnamon) apt_install cinnamon-core nemo ;;
    xfce)     apt_install xfce4 xfce4-goodies ;;
    *)        echo "Unbekannter DESKTOP='$DESKTOP' (cinnamon|xfce)" >&2; exit 1 ;;
esac

# Mint-Themes sind Architektur-unabhaengig (_all.deb) und kommen direkt von Linux Mint.
install_mint_pkg() {
    local name="$1" pool="$2" deb
    deb="$(curl -fsSL "http://packages.linuxmint.com/pool/main/$pool/$name/" \
        | grep -o "${name}_[^\"]*_all\.deb" | sort -uV | tail -1)" || true
    if [ -z "$deb" ]; then warn "$name nicht gefunden"; return 0; fi
    curl -fsSL -o "/tmp/$deb" "http://packages.linuxmint.com/pool/main/$pool/$name/$deb"
    apt-get install -y "/tmp/$deb" || warn "$name konnte nicht installiert werden"
    rm -f "/tmp/$deb"
}

if [ "$INSTALL_MINT_THEME" = "1" ]; then
    log "Mint-Y Theme und Icons"
    install_mint_pkg mint-x-icons m
    install_mint_pkg mint-y-icons m
    install_mint_pkg mint-themes m
fi

log "Desktop-Voreinstellungen fuer '$LINUX_USER'"
USER_HOME="$(getent passwd "$LINUX_USER" | cut -d: -f6)"
mkdir -p "$USER_HOME/.config/autostart"
# Theme beim ersten Desktop-Start setzen (gsettings braucht eine laufende Session).
cat > "$USER_HOME/.config/kvm-first-run.sh" <<'EOF'
#!/bin/sh
if command -v gsettings >/dev/null; then
    gsettings set org.cinnamon.desktop.interface gtk-theme 'Mint-Y-Dark-Aqua' 2>/dev/null
    gsettings set org.cinnamon.desktop.interface icon-theme 'Mint-Y-Aqua' 2>/dev/null
    gsettings set org.cinnamon.theme name 'Mint-Y-Dark-Aqua' 2>/dev/null
    gsettings set org.cinnamon.desktop.wm.preferences theme 'Mint-Y-Dark-Aqua' 2>/dev/null
    gsettings set org.gnome.desktop.interface gtk-theme 'Mint-Y-Dark-Aqua' 2>/dev/null
    gsettings set org.gnome.desktop.interface icon-theme 'Mint-Y-Aqua' 2>/dev/null
fi
if command -v xfconf-query >/dev/null; then
    xfconf-query -c xsettings -p /Net/ThemeName -s 'Mint-Y-Dark-Aqua' 2>/dev/null
    xfconf-query -c xsettings -p /Net/IconThemeName -s 'Mint-Y-Aqua' 2>/dev/null
    xfconf-query -c xfwm4 -p /general/theme -s 'Mint-Y-Dark-Aqua' 2>/dev/null
fi
rm -f "$HOME/.config/autostart/kvm-first-run.desktop"
EOF
chmod +x "$USER_HOME/.config/kvm-first-run.sh"
if [ "$INSTALL_MINT_THEME" = "1" ]; then
    cat > "$USER_HOME/.config/autostart/kvm-first-run.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=KVM First Run
Exec=$USER_HOME/.config/kvm-first-run.sh
X-GNOME-Autostart-enabled=true
EOF
fi
chown -R "$LINUX_USER:$LINUX_USER" "$USER_HOME/.config"

log "Aufraeumen"
apt-get clean

log "Gastsystem fertig eingerichtet."
