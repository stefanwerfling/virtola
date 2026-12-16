#!/usr/bin/env bash
# Laeuft in TERMUX (nicht im Linux). Installiert Termux-Pakete, Debian arm64
# via proot-distro und richtet darin Desktop + IDEs ein (debian-setup.sh).
#
# Aufruf:  bash install.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=config.env
source "$SCRIPT_DIR/config.env"

log()  { printf '\n\033[1;32m==> %s\033[0m\n' "$*"; }
fail() { printf '\n\033[1;31mFEHLER: %s\033[0m\n' "$*" >&2; exit 1; }

[ -n "${PREFIX:-}" ] && [ -d "$PREFIX" ] || fail "Dieses Skript muss in Termux laufen."
[ "$(uname -m)" = "aarch64" ] || fail "Erwartet aarch64 (ARM64), gefunden: $(uname -m)"

log "Termux-Pakete aktualisieren"
yes | pkg update -y || true
pkg upgrade -y

log "X11-Repository und Pakete installieren"
pkg install -y x11-repo
pkg install -y termux-x11-nightly proot-distro pulseaudio

ROOTFS="$PREFIX/var/lib/proot-distro/installed-rootfs/$DISTRO"
if [ -d "$ROOTFS" ]; then
    log "$DISTRO ist bereits installiert - ueberspringe Installation"
else
    log "$DISTRO (arm64) installieren"
    proot-distro install "$DISTRO"
fi

log "Setup-Dateien ins Gastsystem kopieren"
mkdir -p "$ROOTFS/root/kvm-setup"
cp "$SCRIPT_DIR/config.env" "$SCRIPT_DIR/debian-setup.sh" "$ROOTFS/root/kvm-setup/"

log "Gastsystem einrichten (dauert je nach Verbindung 15-40 Minuten)"
proot-distro login "$DISTRO" --shared-tmp -- bash /root/kvm-setup/debian-setup.sh

log "Start-/Stop-Skripte nach ~/ verlinken"
chmod +x "$SCRIPT_DIR/start-desktop.sh" "$SCRIPT_DIR/stop-desktop.sh"
ln -sf "$SCRIPT_DIR/start-desktop.sh" "$HOME/start-desktop"
ln -sf "$SCRIPT_DIR/stop-desktop.sh" "$HOME/stop-desktop"

log "Fertig!"
cat <<EOF

Naechste Schritte:
  1. Termux:X11-App installieren (falls noch nicht geschehen), siehe README.md
  2. Desktop starten:   ~/start-desktop
  3. Desktop beenden:   ~/stop-desktop

Shell im Linux ohne Desktop:  proot-distro login $DISTRO --user $LINUX_USER
EOF
