#!/usr/bin/env bash
# Laeuft in TERMUX. Startet X11-Server, Audio und den Linux-Desktop.
#   ~/start-desktop          (Symlink, angelegt von install.sh)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"
# shellcheck source=config.env
source "$SCRIPT_DIR/config.env"

# Alte Instanzen beenden
"$SCRIPT_DIR/stop-desktop.sh" >/dev/null 2>&1 || true

# Verhindert, dass Android Termux im Hintergrund schlafen legt
termux-wake-lock || true

# Audio: Pulseaudio per TCP fuer das Gastsystem bereitstellen
pulseaudio --start --exit-idle-time=-1 \
    --load="module-native-protocol-tcp auth-ip-acl=127.0.0.1 auth-anonymous=1" || true

# X11-Server starten (Socket in $TMPDIR/.X11-unix, per --shared-tmp im Gast sichtbar)
export XDG_RUNTIME_DIR="$TMPDIR"
termux-x11 :0 -ac >/dev/null 2>&1 &
sleep 3

# Termux:X11-App in den Vordergrund holen
am start --user 0 -n com.termux.x11/com.termux.x11.MainActivity >/dev/null 2>&1 || true
sleep 1

case "$DESKTOP" in
    cinnamon) SESSION="cinnamon-session"; CURRENT_DESKTOP="X-Cinnamon" ;;
    xfce)     SESSION="startxfce4";       CURRENT_DESKTOP="XFCE" ;;
    *)        echo "Unbekannter DESKTOP='$DESKTOP'" >&2; exit 1 ;;
esac

exec proot-distro login "$DISTRO" --shared-tmp --user "$LINUX_USER" -- \
    env DISPLAY=:0 \
        PULSE_SERVER=127.0.0.1 \
        XDG_CURRENT_DESKTOP="$CURRENT_DESKTOP" \
        LANG="$LOCALE" \
    bash -c "setxkbmap $KEYBOARD_LAYOUT 2>/dev/null; exec dbus-launch --exit-with-session $SESSION"
