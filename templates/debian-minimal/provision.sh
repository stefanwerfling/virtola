#!/bin/sh
# Debian minimal: Xfce on plain Debian 13, with what Virtola needs and a
# few everyday programs. Recommended packages are left out to keep it small;
# what the desktop and Virtola's services need is listed instead.
#virtola-include common/base.sh

virtola_base_system

step "Installing the desktop"
# Xfce and its everyday programs; librsvg2-common draws its SVG icons and
# gvfs shows the phone's storage in Thunar. Xvfb is the X server when
# Virtola runs none itself.
DESKTOP="xfce4 xfce4-terminal xfce4-notifyd thunar gvfs mousepad
    adwaita-icon-theme tango-icon-theme librsvg2-common at-spi2-core
    xdg-user-dirs firefox-esr xvfb"
# Virtola's services in the machine: sound (PulseAudio, played on the
# phone), and Python with GObject for its D-Bus stand-ins (notifications,
# network, location, Bluetooth).
VIRTOLA="pulseaudio pulseaudio-utils python3 python3-gi gir1.2-glib-2.0
    gir1.2-gdkpixbuf-2.0"
# shellcheck disable=SC2086 # one word per package
$APT install --no-install-recommends $DESKTOP $VIRTOLA

virtola_newer_mesa

# The session: Xfce's notification server first, then Virtola's, which
# mirrors it to the phone (buttons stay on the desktop). Xfce's server
# quits when another one has the name, where Cinnamon's waits in line
# behind Virtola's; and Xfce starts its programs all at once. So both are
# started here, in that order, before the session (whose own start of
# Xfce's server then finds it running).
step "Installing the session"
mkdir -p /usr/local/lib/virtola
cat > /usr/local/lib/virtola/xfce-session.sh <<'EOF'
#!/bin/sh
for notifyd in /usr/lib/*/xfce4/notifyd/xfce4-notifyd; do
    [ -x "$notifyd" ] || continue
    "$notifyd" &
    for _ in $(seq 40); do
        dbus-send --session --print-reply --dest=org.freedesktop.DBus /org/freedesktop/DBus \
            org.freedesktop.DBus.NameHasOwner string:org.freedesktop.Notifications 2>/dev/null |
            grep -q true && break
        sleep 0.25
    done
    break
done
bridge=/usr/local/lib/virtola/notify-bridge.py
[ -f "$bridge" ] && /usr/bin/python3 "$bridge"
exec xfce4-session
EOF
chmod +x /usr/local/lib/virtola/xfce-session.sh

virtola_boot_script <<'EOF'
echo "VIRTOLA_READY display=:$D"
# Without logind the session type must come from the environment. The X
# server's own screen saver would blank the screen after ten minutes;
# Android already turns the screen off and locks the phone.
exec su "$U" -s /bin/sh -c "cd '$HOME_DIR' && \
    export DISPLAY=:$D XDG_SESSION_TYPE=x11 XDG_SESSION_DESKTOP=xfce \
    DESKTOP_SESSION=xfce XDG_CURRENT_DESKTOP=XFCE && \
    { xset s off -dpms 2>/dev/null || true; } && \
    exec dbus-launch --exit-with-session /usr/local/lib/virtola/xfce-session.sh"
EOF

step "Cleaning up"
apt-get clean

step "Done"
