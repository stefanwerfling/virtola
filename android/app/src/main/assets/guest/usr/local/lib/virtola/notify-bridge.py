#!/usr/bin/python3
"""Virtola notification mirror.

Shows the desktop's notifications on the phone. The desktop keeps its own
notification server (Cinnamon's, or whichever owns
org.freedesktop.Notifications); this watches the session bus as a monitor,
sees each Notify call and the id the server answers with, and sends both
to Virtola (app/virtola/NotificationBridge.kt) over SOCKET, one JSON object
per line:

    {"op": "show", "id": 7, "app": "Firefox", "summary": "...", "body": "...",
     "urgency": 1, "icon": "<PNG, base64>"}
    {"op": "close", "id": 7}

Virtola answers {"op": "dismissed", "id": 7} when the notification is
swiped away on the phone; it is then closed on the desktop as well.
"""

import base64
import json
import os
import socket
import sys

import gi

gi.require_version("Gio", "2.0")
gi.require_version("GdkPixbuf", "2.0")
from gi.repository import GdkPixbuf, Gio, GLib  # noqa: E402

try:
    gi.require_version("Gtk", "3.0")
    from gi.repository import Gtk  # noqa: E402
except (ImportError, ValueError):
    Gtk = None

SOCKET = "/tmp/virtola-notify.sock"
RETRY_SECONDS = 5
ICON_SIZE = 96
MAX_ICON_BYTES = 96 * 1024

NAME = "org.freedesktop.Notifications"
PATH = "/org/freedesktop/Notifications"

app = None  # the connection to Virtola
buffered = b""
pending = {}  # (caller, serial) -> the Notify call's arguments
bus = None  # a normal session bus connection, for CloseNotification


def log(message):
    print("virtola-notify: " + message, file=sys.stderr, flush=True)


def send(message):
    global app
    if app is None:
        return
    try:
        app.sendall((json.dumps(message) + "\n").encode())
    except OSError:
        disconnect()


def disconnect():
    global app, buffered
    if app is not None:
        app.close()
    app = None
    buffered = b""
    GLib.timeout_add_seconds(RETRY_SECONDS, connect)


def connect():
    """Connects to Virtola; retried until it works (False ends the retry)."""
    global app
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        s.connect(SOCKET)
    except OSError:
        s.close()
        return True
    app = s
    GLib.io_add_watch(s.fileno(), GLib.IO_IN | GLib.IO_HUP | GLib.IO_ERR, on_app)
    log("connected to Virtola")
    return False


def on_app(fd, condition):
    global buffered
    if app is None or fd != app.fileno():
        return False
    data = b""
    if condition & GLib.IO_IN:
        try:
            data = app.recv(4096)
        except OSError:
            data = b""
    if not data:
        disconnect()
        return False
    buffered += data
    while b"\n" in buffered:
        line, buffered = buffered.split(b"\n", 1)
        try:
            message = json.loads(line)
        except ValueError:
            continue
        if message.get("op") == "dismissed":
            close_on_desktop(int(message.get("id", 0)))
    return True


def close_on_desktop(nid):
    if not nid:
        return
    bus.call(NAME, PATH, NAME, "CloseNotification", GLib.Variant("(u)", (nid,)),
             None, Gio.DBusCallFlags.NONE, -1, None, None)


def png(pixbuf):
    if pixbuf is None:
        return None
    if max(pixbuf.get_width(), pixbuf.get_height()) > ICON_SIZE:
        scale = ICON_SIZE / max(pixbuf.get_width(), pixbuf.get_height())
        pixbuf = pixbuf.scale_simple(max(1, int(pixbuf.get_width() * scale)),
                                     max(1, int(pixbuf.get_height() * scale)),
                                     GdkPixbuf.InterpType.BILINEAR)
    ok, data = pixbuf.save_to_bufferv("png", [], [])
    if not ok or len(data) > MAX_ICON_BYTES:
        return None
    return base64.b64encode(data).decode()


def icon(app_icon, hints):
    """The notification's picture as PNG (base64), or None."""
    try:
        data = hints.get("image-data") or hints.get("image_data") or hints.get("icon_data")
        if data:
            width, height, stride, alpha, bits, channels, pixels = data
            return png(GdkPixbuf.Pixbuf.new_from_bytes(
                GLib.Bytes.new(bytes(pixels)), GdkPixbuf.Colorspace.RGB, alpha, bits,
                width, height, stride))
        name = hints.get("image-path") or hints.get("image_path") or app_icon
        if not name:
            return None
        if name.startswith("file://"):
            name = GLib.filename_from_uri(name)[0]
        if os.path.isabs(name):
            return png(GdkPixbuf.Pixbuf.new_from_file_at_size(name, ICON_SIZE, ICON_SIZE))
        if Gtk is None:
            return None
        theme = Gtk.IconTheme.get_default() or Gtk.IconTheme.new()
        return png(theme.load_icon(name, ICON_SIZE, 0))
    except Exception as e:  # a picture is not worth losing the notification
        log("no icon for %r: %s" % (app_icon, e))
        return None


def on_message(message):
    kind = message.get_message_type()
    if kind == Gio.DBusMessageType.METHOD_CALL and message.get_member() == "Notify":
        body = message.get_body()
        if body is not None and len(pending) < 256:
            pending[(message.get_sender(), message.get_serial())] = body.unpack()
    elif kind == Gio.DBusMessageType.METHOD_RETURN:
        call = pending.pop((message.get_destination(), message.get_reply_serial()), None)
        body = message.get_body()
        if call is None or body is None:
            return False
        nid = body.unpack()[0]
        app_name, _replaces, app_icon, summary, text, _actions, hints, _timeout = call
        send({
            "op": "show",
            "id": nid,
            "app": app_name,
            "summary": summary,
            "body": text,
            "urgency": int(hints.get("urgency", 1)),
            "icon": icon(app_icon, hints),
        })
    elif kind == Gio.DBusMessageType.ERROR:
        pending.pop((message.get_destination(), message.get_reply_serial()), None)
    elif kind == Gio.DBusMessageType.SIGNAL and message.get_member() == "NotificationClosed":
        body = message.get_body()
        if body is not None:
            send({"op": "close", "id": body.unpack()[0]})
    return False


def on_filter(connection, message, incoming):
    # Messages for this connection itself (the bus's answer to
    # BecomeMonitor) go on to GDBus.
    if not incoming or message.get_destination() == connection.get_unique_name():
        return message
    # The ones it watches are handled in the main loop (this is GDBus's
    # worker thread), and go no further: a monitor must not answer them.
    GLib.idle_add(on_message, message)
    return None


def main():
    global bus
    address = Gio.dbus_address_get_for_bus_sync(Gio.BusType.SESSION, None)
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    monitor = Gio.DBusConnection.new_for_address_sync(
        address,
        Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
        None, None)
    monitor.add_filter(on_filter)
    rules = [
        "type='method_call',interface='%s',member='Notify'" % NAME,
        # The server's answers (the ids) and its NotificationClosed; the
        # bus matches a well-known sender against its owner at the time.
        "type='method_return',sender='%s'" % NAME,
        "type='error',sender='%s'" % NAME,
        "type='signal',sender='%s',interface='%s',member='NotificationClosed'" % (NAME, NAME),
    ]
    monitor.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus.Monitoring",
                      "BecomeMonitor", GLib.Variant("(asu)", (rules, 0)), None,
                      Gio.DBusCallFlags.NONE, -1, None)
    if connect():
        GLib.timeout_add_seconds(RETRY_SECONDS, connect)
    GLib.MainLoop().run()


if __name__ == "__main__":
    main()
