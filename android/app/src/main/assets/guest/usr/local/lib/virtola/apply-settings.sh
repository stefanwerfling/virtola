#!/bin/sh
# Brings the machine in line with its settings before the desktop starts.
# Run as root by the app on every start; each part only acts on a change.
#   VIRTOLA_LOCALE  Linux's language, e.g. de_DE.UTF-8 (generating a locale
#                   for the first time takes a few seconds)
#   VIRTOLA_TZ      the phone's time zone, e.g. Europe/Berlin

L="${VIRTOLA_LOCALE:-}"
case "$L" in
    "" | *[!A-Za-z0-9_.@-]*) ;;
    *)
        if ! grep -qx "LANG=$L" /etc/default/locale 2>/dev/null &&
            command -v locale-gen >/dev/null 2>&1; then
            if ! grep -q "^$L " /etc/locale.gen 2>/dev/null; then
                sed -i "s/^# *\($L \)/\1/" /etc/locale.gen
                grep -q "^$L " /etc/locale.gen || echo "$L UTF-8" >> /etc/locale.gen
            fi
            echo "Switching the language to $L"
            locale-gen >/dev/null && update-locale LANG="$L"
        fi
        ;;
esac

Z="${VIRTOLA_TZ:-}"
case "$Z" in
    "" | *..* | /* | *[!A-Za-z0-9_+/-]*) ;;
    *)
        if [ -f "/usr/share/zoneinfo/$Z" ] &&
            [ "$(cat /etc/timezone 2>/dev/null)" != "$Z" ]; then
            echo "Switching the time zone to $Z"
            ln -sf "/usr/share/zoneinfo/$Z" /etc/localtime
            echo "$Z" > /etc/timezone
        fi
        ;;
esac

# Virtola's default settings (a gschema override among the guest files)
# count only once compiled; the app rewrites the file only when it changed.
S=/usr/share/glib-2.0/schemas
if [ "$S/90_virtola.gschema.override" -nt "$S/gschemas.compiled" ] &&
    command -v glib-compile-schemas >/dev/null 2>&1; then
    glib-compile-schemas "$S"
fi
exit 0
