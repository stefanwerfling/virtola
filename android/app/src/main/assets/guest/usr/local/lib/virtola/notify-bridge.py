#!/usr/bin/python3
"""Virtola notification server.

Shows the desktop's notifications on the phone, with their buttons.

Started early in the session (before Cinnamon), this takes
org.freedesktop.Notifications itself and passes every notification on to
the desktop's own server (Cinnamon's), which still serves on its
connection without the name: the desktop shows them as before, and its
signals (a button clicked, a notification closed) are passed back to the
program under this server's ids. Each notification also goes to Virtola
(app/virtola/NotificationBridge.kt) over SOCKET, one JSON object per line:

    {"op": "hello", "mode": "server"}
    {"op": "show", "id": 7, "app": "Firefox", "summary": "...", "body": "...",
     "urgency": 1, "icon": "<PNG, base64>", "actions": [["reply", "Reply"]],
     "default": true}
    {"op": "close", "id": 7}

and Virtola answers what happened on the phone:

    {"op": "dismissed", "id": 7}            swiped away
    {"op": "action", "id": 7, "key": "reply"}  a button
    {"op": "clicked", "id": 7}              the notification itself

Started by the session in its first phase, the session waits for it
until it has the name (or knows it cannot have it): the process that
the session started then ends, and the server goes on in the background,
until the session's bus goes.

If the desktop took the name first, this only watches the bus as a
monitor and mirrors what the desktop shows ("mode": "mirror"): no buttons
then, but swiping away still closes them on the desktop.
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

# Elsewhere only for the tests (tests/guest).
SOCKET = os.environ.get("VIRTOLA_NOTIFY_SOCKET", "/tmp/virtola-notify.sock")
RETRY_SECONDS = 5
ICON_SIZE = 96
MAX_ICON_BYTES = 96 * 1024

NAME = "org.freedesktop.Notifications"
PATH = "/org/freedesktop/Notifications"
DBUS = ("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus")

# Reasons of NotificationClosed (Desktop Notifications Specification).
EXPIRED, DISMISSED, CLOSED, UNDEFINED = 1, 2, 3, 4

INTERFACE = """
<node>
  <interface name="org.freedesktop.Notifications">
    <method name="GetCapabilities"><arg direction="out" type="as"/></method>
    <method name="Notify">
      <arg direction="in" type="s"/><arg direction="in" type="u"/><arg direction="in" type="s"/>
      <arg direction="in" type="s"/><arg direction="in" type="s"/><arg direction="in" type="as"/>
      <arg direction="in" type="a{sv}"/><arg direction="in" type="i"/>
      <arg direction="out" type="u"/>
    </method>
    <method name="CloseNotification"><arg direction="in" type="u"/></method>
    <method name="GetServerInformation">
      <arg direction="out" type="s"/><arg direction="out" type="s"/>
      <arg direction="out" type="s"/><arg direction="out" type="s"/>
    </method>
    <signal name="NotificationClosed"><arg type="u"/><arg type="u"/></signal>
    <signal name="ActionInvoked"><arg type="u"/><arg type="s"/></signal>
  </interface>
</node>
"""

bus = None
mode = None
app = None  # the connection to Virtola
buffered = b""


def log(message):
    print("virtola-notify: " + message, file=sys.stderr, flush=True)


# --- Virtola --------------------------------------------------------------

def send(message):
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
    send({"op": "hello", "mode": mode})
    log("connected to Virtola (%s)" % mode)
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
            nid = int(message.get("id", 0))
        except (ValueError, TypeError):
            continue
        if nid:
            server.from_phone(message.get("op"), nid, str(message.get("key", "")))
    return True


# --- Pictures -------------------------------------------------------------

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


def shown(nid, app_name, app_icon, summary, body, actions, hints):
    """Sends a notification to Virtola; actions are the Notify call's (key, label, ...)."""
    pairs = [[actions[i], actions[i + 1]] for i in range(0, len(actions) - 1, 2)]
    send({
        "op": "show",
        "id": nid,
        "app": app_name,
        "summary": summary,
        "body": body,
        "urgency": int(hints.get("urgency", 1)),
        "icon": icon(app_icon, hints),
        "actions": [p for p in pairs if p[0] != "default"],
        "default": any(p[0] == "default" for p in pairs),
    })


# --- Server ---------------------------------------------------------------

class Server:
    """org.freedesktop.Notifications, passing on to the desktop's server."""

    def __init__(self):
        self.next_id = 1
        self.notes = {}     # our id -> {"desktop": its id there or None, "resident": bool}
        self.by_desktop = {}  # the desktop server's id -> ours
        # Ours closed from the phone: the reason to give when the desktop
        # reports them closed (it says "closed by a call", which was ours).
        self.closing = {}

    def desktop(self):
        """The desktop's server: next in line for the name after us, if any."""
        try:
            queue = bus.call_sync(*DBUS, "ListQueuedOwners", GLib.Variant("(s)", (NAME,)),
                                  None, Gio.DBusCallFlags.NONE, 1000, None).unpack()[0]
        except GLib.Error:
            return None
        others = [o for o in queue if o != bus.get_unique_name()]
        return others[0] if others else None

    def on_call(self, connection, sender, path, interface, method, params, invocation):
        if method == "Notify":
            self.notify(params, invocation)
        elif method == "CloseNotification":
            self.close(params.unpack()[0], CLOSED)
            invocation.return_value(None)
        elif method == "GetCapabilities":
            caps = {"actions", "body", "body-markup", "icon-static", "persistence"}
            d = self.desktop()
            if d:
                try:
                    caps |= set(bus.call_sync(d, PATH, NAME, "GetCapabilities", None, None,
                                              Gio.DBusCallFlags.NONE, 1000, None).unpack()[0])
                except GLib.Error:
                    pass
            invocation.return_value(GLib.Variant("(as)", (sorted(caps),)))
        elif method == "GetServerInformation":
            info = ("Virtola", "Virtola", "1", "1.2")
            d = self.desktop()
            if d:
                try:
                    info = bus.call_sync(d, PATH, NAME, "GetServerInformation", None, None,
                                         Gio.DBusCallFlags.NONE, 1000, None).unpack()
                except GLib.Error:
                    pass
            invocation.return_value(GLib.Variant("(ssss)", info))

    def notify(self, params, invocation):
        app_name, replaces, app_icon, summary, body, actions, hints, timeout = params.unpack()
        nid = replaces if replaces in self.notes else self.next_id
        if nid == self.next_id:
            self.next_id += 1
        note = self.notes.setdefault(nid, {"desktop": None, "resident": False})
        note["resident"] = bool(hints.get("resident", False))
        invocation.return_value(GLib.Variant("(u)", (nid,)))
        shown(nid, app_name, app_icon, summary, body, actions, hints)
        d = self.desktop()
        if not d:
            return
        # The same call (hints keep their types), replacing what the
        # desktop shows for it.
        args = [params.get_child_value(i) for i in range(params.n_children())]
        args[1] = GLib.Variant("u", note["desktop"] or 0)

        def done(source, result):
            try:
                their = bus.call_finish(result).unpack()[0]
            except GLib.Error as e:
                log("the desktop did not take a notification: %s" % e.message)
                return
            if nid in self.notes:
                self.notes[nid]["desktop"] = their
                self.by_desktop[their] = nid

        bus.call(d, PATH, NAME, "Notify", GLib.Variant.new_tuple(*args), GLib.VariantType("(u)"),
                 Gio.DBusCallFlags.NONE, -1, None, done)

    def close(self, nid, reason):
        """Closes ours: on the desktop, which then reports it, or here."""
        note = self.notes.get(nid)
        if note is None:
            return
        if note["desktop"] is not None and self.desktop():
            self.closing[nid] = reason
            bus.call(self.desktop(), PATH, NAME, "CloseNotification", GLib.Variant("(u)", (note["desktop"],)),
                     None, Gio.DBusCallFlags.NONE, -1, None, None)
        else:
            self.closed(nid, reason)

    def closed(self, nid, reason):
        note = self.notes.pop(nid, None)
        if note is None:
            return
        if note["desktop"] is not None:
            self.by_desktop.pop(note["desktop"], None)
        reason = self.closing.pop(nid, reason)
        bus.emit_signal(None, PATH, NAME, "NotificationClosed", GLib.Variant("(uu)", (nid, reason)))
        send({"op": "close", "id": nid})

    def on_desktop_signal(self, connection, sender, path, interface, signal, params):
        if sender != self.desktop():
            return
        their = params.unpack()[0]
        nid = self.by_desktop.get(their)
        if nid is None:
            return
        if signal == "ActionInvoked":
            bus.emit_signal(None, PATH, NAME, "ActionInvoked", GLib.Variant("(us)", (nid, params.unpack()[1])))
        elif signal == "NotificationClosed":
            self.closed(nid, params.unpack()[1])

    def from_phone(self, op, nid, key):
        note = self.notes.get(nid)
        if note is None:
            return
        if op == "action" or op == "clicked":
            bus.emit_signal(None, PATH, NAME, "ActionInvoked",
                            GLib.Variant("(us)", (nid, key if op == "action" else "default")))
            if note["resident"]:
                return
        if op in ("action", "clicked", "dismissed"):
            self.close(nid, DISMISSED)


class Mirror:
    """What the desktop's own server shows, watched as a monitor."""

    def __init__(self):
        self.pending = {}  # (caller, serial) -> the Notify call's arguments

    def start(self, address):
        monitor = Gio.DBusConnection.new_for_address_sync(
            address,
            Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
            None, None)
        monitor.add_filter(self.on_filter)
        rules = [
            "type='method_call',interface='%s',member='Notify'" % NAME,
            # The server's answers (the ids) and its NotificationClosed; the
            # bus matches a well-known sender against its owner at the time.
            "type='method_return',sender='%s'" % NAME,
            "type='error',sender='%s'" % NAME,
            "type='signal',sender='%s',interface='%s',member='NotificationClosed'" % (NAME, NAME),
        ]
        monitor.call_sync(*DBUS[:2], "org.freedesktop.DBus.Monitoring", "BecomeMonitor",
                          GLib.Variant("(asu)", (rules, 0)), None, Gio.DBusCallFlags.NONE, -1, None)
        self.monitor = monitor

    def on_filter(self, connection, message, incoming):
        # Messages for this connection itself (the bus's answer to
        # BecomeMonitor) go on to GDBus.
        if not incoming or message.get_destination() == connection.get_unique_name():
            return message
        # The ones it watches are handled in the main loop (this is GDBus's
        # worker thread), and go no further: a monitor must not answer them.
        GLib.idle_add(self.on_message, message)
        return None

    def on_message(self, message):
        kind = message.get_message_type()
        if kind == Gio.DBusMessageType.METHOD_CALL and message.get_member() == "Notify":
            body = message.get_body()
            if body is not None and len(self.pending) < 256:
                self.pending[(message.get_sender(), message.get_serial())] = body.unpack()
        elif kind == Gio.DBusMessageType.METHOD_RETURN:
            call = self.pending.pop((message.get_destination(), message.get_reply_serial()), None)
            body = message.get_body()
            if call is None or body is None:
                return False
            app_name, _replaces, app_icon, summary, text, _actions, hints, _timeout = call
            # The desktop has the buttons; on the phone, the notification only.
            shown(body.unpack()[0], app_name, app_icon, summary, text, [], hints)
        elif kind == Gio.DBusMessageType.ERROR:
            self.pending.pop((message.get_destination(), message.get_reply_serial()), None)
        elif kind == Gio.DBusMessageType.SIGNAL and message.get_member() == "NotificationClosed":
            body = message.get_body()
            if body is not None:
                send({"op": "close", "id": body.unpack()[0]})
        return False

    def from_phone(self, op, nid, key):
        if op in ("dismissed", "clicked", "action"):
            bus.call(NAME, PATH, NAME, "CloseNotification", GLib.Variant("(u)", (nid,)),
                     None, Gio.DBusCallFlags.NONE, -1, None, None)


server = None


def main(ready):
    global bus, mode, server
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    serving = Server()
    info = Gio.DBusNodeInfo.new_for_xml(INTERFACE).interfaces[0]
    registration = bus.register_object(PATH, info, serving.on_call, None, None)
    # The name, if no one has it yet; not given up to another (the desktop's
    # server then waits in line behind this one, and gets it if this ends).
    granted = bus.call_sync(*DBUS, "RequestName", GLib.Variant("(su)", (NAME, 4)),  # DO_NOT_QUEUE
                            None, Gio.DBusCallFlags.NONE, -1, None).unpack()[0]
    if granted == 1:
        mode, server = "server", serving
        for signal in ("ActionInvoked", "NotificationClosed"):
            bus.signal_subscribe(None, NAME, signal, PATH, None, Gio.DBusSignalFlags.NONE, serving.on_desktop_signal)
    else:
        bus.unregister_object(registration)
        mode, server = "mirror", Mirror()
        server.start(Gio.dbus_address_get_for_bus_sync(Gio.BusType.SESSION, None))
    log("serving notifications" if mode == "server" else "mirroring the desktop's notifications")
    ready()
    if connect():
        GLib.timeout_add_seconds(RETRY_SECONDS, connect)
    GLib.MainLoop().run()


def background():
    """Runs main() in a child process; returns once it has the name (or
    knows it cannot), so that the session goes on with its next phase. A
    session waits for programs of its first phases that keep running."""
    read, write = os.pipe()
    if os.fork() > 0:
        os.close(write)
        ready, _, _ = __import__("select").select([read], [], [], 10)
        os._exit(0 if ready and os.read(read, 1) else 1)
    os.close(read)
    os.setsid()

    def done():
        os.write(write, b"1")
        os.close(write)

    main(done)


if __name__ == "__main__":
    # --foreground: stays the process that was started (for the tests).
    if "--foreground" in sys.argv[1:]:
        main(lambda: None)
    else:
        background()
