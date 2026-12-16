#!/usr/bin/env bash
# Laeuft in TERMUX. Beendet Desktop, X11-Server und Audio.

pkill -f "proot.*dbus-launch" 2>/dev/null
pkill -f "termux-x11" 2>/dev/null
pkill -f "com.termux.x11" 2>/dev/null
pulseaudio --kill 2>/dev/null
termux-wake-unlock 2>/dev/null
echo "Desktop beendet."
