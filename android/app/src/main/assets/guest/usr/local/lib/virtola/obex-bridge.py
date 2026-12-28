#!/usr/bin/python3
"""Virtola obexd stand-in: sends files to Bluetooth devices.

Provides org.bluez.obex on the session bus, which Blueman's "Send a file"
(blueman-sendto) and the file manager's "Send to Bluetooth device" use.
obexd itself cannot run here: it opens Bluetooth sockets in the kernel,
which Android gives no app. Instead Virtola (app/virtola/BluetoothBridge.kt)
connects to the device's Object Push service and passes the bytes through
SOCKET: this sends {"op": "stream", "address": ..., "uuid": ...} as the
first line, reads {"ok": true} (or {"error": ..., "message": ...}), and then
speaks OBEX over the connection itself.

Only Object Push ("opp") sessions are offered. Files sent to the phone are
received by Android itself (in Downloads, which the machine sees on the
phone's storage), so agents are taken but never asked.
"""

import json
import mimetypes
import os
import socket
import struct
import sys
import threading
import time

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

# Elsewhere only for the tests (tests/guest).
SOCKET = os.environ.get("VIRTOLA_BLUETOOTH_SOCKET", "/tmp/virtola-bluetooth.sock")
# How long a device may take to answer: phones ask their user first.
ANSWER_SECONDS = float(os.environ.get("VIRTOLA_OBEX_TIMEOUT", "120"))
NAME = "org.bluez.obex"
ROOT = "/org/bluez/obex"
OPP = "00001105-0000-1000-8000-00805f9b34fb"
ERROR = "org.bluez.obex.Error."

XML = """
<node>
  <interface name="org.freedesktop.DBus.ObjectManager">
    <method name="GetManagedObjects">
      <arg name="objects" type="a{oa{sa{sv}}}" direction="out"/>
    </method>
    <signal name="InterfacesAdded">
      <arg name="object" type="o"/><arg name="interfaces" type="a{sa{sv}}"/>
    </signal>
    <signal name="InterfacesRemoved">
      <arg name="object" type="o"/><arg name="interfaces" type="as"/>
    </signal>
  </interface>
  <interface name="org.bluez.obex.Client1">
    <method name="CreateSession">
      <arg name="destination" type="s" direction="in"/><arg name="args" type="a{sv}" direction="in"/>
      <arg name="session" type="o" direction="out"/>
    </method>
    <method name="RemoveSession"><arg name="session" type="o" direction="in"/></method>
  </interface>
  <interface name="org.bluez.obex.AgentManager1">
    <method name="RegisterAgent"><arg name="agent" type="o" direction="in"/></method>
    <method name="UnregisterAgent"><arg name="agent" type="o" direction="in"/></method>
  </interface>
  <interface name="org.bluez.obex.Session1">
    <method name="GetCapabilities"><arg name="capabilities" type="s" direction="out"/></method>
    <property name="Source" type="s" access="read"/>
    <property name="Destination" type="s" access="read"/>
    <property name="Channel" type="y" access="read"/>
    <property name="Target" type="s" access="read"/>
  </interface>
  <interface name="org.bluez.obex.ObjectPush1">
    <method name="SendFile">
      <arg name="sourcefile" type="s" direction="in"/>
      <arg name="transfer" type="o" direction="out"/><arg name="properties" type="a{sv}" direction="out"/>
    </method>
    <method name="PullBusinessCard">
      <arg name="targetfile" type="s" direction="in"/>
      <arg name="transfer" type="o" direction="out"/><arg name="properties" type="a{sv}" direction="out"/>
    </method>
    <method name="ExchangeBusinessCards">
      <arg name="clientfile" type="s" direction="in"/><arg name="targetfile" type="s" direction="in"/>
      <arg name="transfer" type="o" direction="out"/><arg name="properties" type="a{sv}" direction="out"/>
    </method>
  </interface>
  <interface name="org.bluez.obex.Transfer1">
    <method name="Cancel"/>
    <method name="Suspend"/>
    <method name="Resume"/>
    <property name="Status" type="s" access="read"/>
    <property name="Session" type="o" access="read"/>
    <property name="Name" type="s" access="read"/>
    <property name="Type" type="s" access="read"/>
    <property name="Size" type="t" access="read"/>
    <property name="Filename" type="s" access="read"/>
    <property name="Transferred" type="t" access="read"/>
  </interface>
</node>
"""

NODE = Gio.DBusNodeInfo.new_for_xml(XML)
I = {i.name: i for i in NODE.interfaces}
OBJECT_MANAGER = "org.freedesktop.DBus.ObjectManager"
I_CLIENT, I_AGENTS, I_SESSION, I_PUSH, I_TRANSFER = (
    "org.bluez.obex.Client1", "org.bluez.obex.AgentManager1", "org.bluez.obex.Session1",
    "org.bluez.obex.ObjectPush1", "org.bluez.obex.Transfer1")

bus = None
sessions = {}  # path -> Session
agents = set()  # (owner, path)
counter = {"session": 0, "transfer": 0}

# --- OBEX (IrDA OBEX 1.5 as Bluetooth uses it) -------------------------------

CONNECT, DISCONNECT, PUT, PUT_FINAL, ABORT = 0x80, 0x81, 0x02, 0x82, 0xFF
CONTINUE, SUCCESS = 0x90, 0xA0
H_NAME, H_TYPE, H_LENGTH, H_BODY, H_END_OF_BODY = 0x01, 0x42, 0xC3, 0x48, 0x49
# What a device answers instead of success, as obexd says it.
REFUSALS = {0xC0: "Bad Request", 0xC1: "Unauthorized", 0xC3: "Forbidden", 0xC4: "Not Found",
            0xC6: "Not Acceptable", 0xCB: "Length Required", 0xCD: "Request Entity Too Large",
            0xCF: "Unsupported Media Type", 0xD0: "Internal Server Error", 0xD1: "Not Implemented",
            0xD3: "Service Unavailable"}
# Our largest packet; the device says its own.
MAX_PACKET = 0x7FFF


class ObexError(Exception):
    pass


def log(message):
    print("virtola-obex: " + message, file=sys.stderr, flush=True)


def header(hid, data):
    return bytes([hid]) + struct.pack(">H", 3 + len(data)) + data


def unicode_header(hid, text):
    return header(hid, (text + "\0").encode("utf-16-be"))


def packet(opcode, body=b""):
    return bytes([opcode]) + struct.pack(">H", 3 + len(body)) + body


class Connection:
    """An OBEX client connection to a device's service, through Virtola."""

    def __init__(self, address, uuid):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(ANSWER_SECONDS)
        try:
            self.sock.connect(SOCKET)
        except OSError:
            self.sock.close()
            raise ObexError("Virtola is not reachable")
        self.sock.sendall((json.dumps({"op": "stream", "address": address, "uuid": uuid}) + "\n").encode())
        answer = b""
        while not answer.endswith(b"\n"):
            answer += self.recv(1)
        try:
            reply = json.loads(answer)
        except ValueError:
            reply = {}
        if not reply.get("ok"):
            self.close()
            raise ObexError(str(reply.get("message") or reply.get("error") or "Connection refused"))
        self.max_packet = 255

    def recv(self, n):
        data = b""
        while len(data) < n:
            try:
                chunk = self.sock.recv(n - len(data))
            except socket.timeout:
                raise ObexError("The device did not answer")
            except OSError as e:
                raise ObexError(str(e))
            if not chunk:
                raise ObexError("The device closed the connection")
            data += chunk
        return data

    def request(self, opcode, body=b""):
        try:
            self.sock.sendall(packet(opcode, body))
        except OSError as e:
            raise ObexError(str(e))
        head = self.recv(3)
        length = struct.unpack(">H", head[1:3])[0]
        rest = self.recv(length - 3) if length > 3 else b""
        return head[0], rest

    def connect(self):
        code, rest = self.request(CONNECT, bytes([0x10, 0x00]) + struct.pack(">H", MAX_PACKET))
        if code != SUCCESS:
            raise ObexError(REFUSALS.get(code, "Connection refused (0x%02x)" % code))
        if len(rest) >= 4:
            self.max_packet = max(255, min(MAX_PACKET, struct.unpack(">H", rest[2:4])[0]))

    def put(self, name, size, kind, chunks, progress, cancelled):
        """Sends a file: chunks yields its bytes; progress(sent) is told along the way."""
        # Length is a 4-byte header: no length field of its own.
        first = unicode_header(H_NAME, name) + bytes([H_LENGTH]) + struct.pack(">I", size & 0xFFFFFFFF)
        if kind:
            first += header(H_TYPE, kind.encode() + b"\0")
        room = self.max_packet - 3 - 3
        sent = 0
        pending = first
        for data in chunks:
            while data:
                if cancelled():
                    self.request(ABORT)
                    raise ObexError("Cancelled")
                take = max(0, room - len(pending))
                piece, data = data[:take], data[take:]
                code, _ = self.request(PUT, pending + header(H_BODY, piece))
                pending = b""
                if code != CONTINUE:
                    raise ObexError(REFUSALS.get(code, "Refused (0x%02x)" % code))
                sent += len(piece)
                progress(sent)
        code, _ = self.request(PUT_FINAL, pending + header(H_END_OF_BODY, b""))
        if code != SUCCESS:
            raise ObexError(REFUSALS.get(code, "Refused (0x%02x)" % code))
        progress(sent)

    def disconnect(self):
        try:
            self.request(DISCONNECT)
        except ObexError:
            pass
        self.close()

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


# --- Objects ----------------------------------------------------------------

class Exported:
    def __init__(self, path, interfaces):
        self.path = path
        self.interfaces = interfaces
        self.registrations = [bus.register_object(path, I[name], self.call, self.get, None) for name in interfaces]

    def all(self):
        values = {}
        for name in self.interfaces:
            props = {}
            for prop in I[name].properties:
                value = self.get(bus, None, self.path, name, prop.name)
                if value is not None:
                    props[prop.name] = value
            values[name] = props
        return values

    def added(self):
        bus.emit_signal(None, "/", OBJECT_MANAGER, "InterfacesAdded",
                        GLib.Variant("(oa{sa{sv}})", (self.path, self.all())))

    def remove(self):
        for registration in self.registrations:
            bus.unregister_object(registration)
        self.registrations = []
        bus.emit_signal(None, "/", OBJECT_MANAGER, "InterfacesRemoved",
                        GLib.Variant("(oas)", (self.path, self.interfaces)))

    def changed(self, interface, props):
        bus.emit_signal(None, self.path, "org.freedesktop.DBus.Properties", "PropertiesChanged",
                        GLib.Variant("(sa{sv}as)", (interface, props, [])))

    def call(self, connection, sender, path, interface, method, params, invocation):
        invocation.return_dbus_error("org.freedesktop.DBus.Error.UnknownMethod", method)

    def get(self, connection, sender, path, interface, prop):
        return None


class Transfer(Exported):
    def __init__(self, session, filename):
        counter["transfer"] += 1
        self.session = session
        self.filename = filename
        self.name = os.path.basename(filename)
        self.size = os.path.getsize(filename)
        self.kind = mimetypes.guess_type(filename)[0] or ""
        self.status = "queued"
        self.transferred = 0
        self.cancelled = False
        self.last_progress = 0.0
        super().__init__("%s/transfer%d" % (session.path, counter["transfer"]), [I_TRANSFER])

    def get(self, connection, sender, path, interface, prop):
        value = {
            "Status": ("s", self.status),
            "Session": ("o", self.session.path),
            "Name": ("s", self.name),
            "Type": ("s", self.kind) if self.kind else None,
            "Size": ("t", self.size),
            "Filename": ("s", self.filename),
            "Transferred": ("t", self.transferred),
        }.get(prop)
        return GLib.Variant(*value) if value else None

    def call(self, connection, sender, path, interface, method, params, invocation):
        if method == "Cancel":
            if self.status in ("complete", "error"):
                invocation.return_dbus_error(ERROR + "NotInProgress", "Not in progress")
                return
            self.cancelled = True
            invocation.return_value(None)
        else:
            invocation.return_dbus_error(ERROR + "NotSupported", "Not supported")

    def set_status(self, status):
        if status != self.status:
            self.status = status
            self.changed(I_TRANSFER, {"Status": GLib.Variant("s", status)})
        if status in ("complete", "error"):
            # As obexd: a finished transfer goes.
            GLib.timeout_add(500, self.gone)

    def gone(self):
        if self.session.transfers.pop(self.path, None) is not None:
            self.remove()
        return False

    def progress(self, sent, final=False):
        now = time.monotonic()
        if final or now - self.last_progress > 0.25:
            self.last_progress = now
            self.transferred = sent
            self.changed(I_TRANSFER, {"Transferred": GLib.Variant("t", sent)})


class Session(Exported):
    def __init__(self, owner, destination, connection):
        counter["session"] += 1
        self.owner = owner
        self.destination = destination
        self.connection = connection
        self.queue = []
        self.transfers = {}  # path -> Transfer, until it goes
        self.lock = threading.Condition()
        self.closed = False
        super().__init__("%s/client/session%d" % (ROOT, counter["session"]), [I_SESSION, I_PUSH])
        self.watch = Gio.bus_watch_name_on_connection(bus, owner, Gio.BusNameWatcherFlags.NONE, None,
                                                      lambda *a: close_session(self))
        threading.Thread(target=self.work, daemon=True).start()

    def get(self, connection, sender, path, interface, prop):
        value = {
            "Source": ("s", "00:00:00:00:00:00"),
            "Destination": ("s", self.destination),
            "Channel": ("y", 0),
            "Target": ("s", OPP),
        }.get(prop)
        return GLib.Variant(*value) if value else None

    def call(self, connection, sender, path, interface, method, params, invocation):
        if method == "SendFile":
            filename = params.unpack()[0]
            if not os.path.isfile(filename) or not os.access(filename, os.R_OK):
                invocation.return_dbus_error(ERROR + "InvalidArguments", "Invalid arguments in method call")
                return
            transfer = Transfer(self, os.path.abspath(filename))
            self.transfers[transfer.path] = transfer
            transfer.added()
            invocation.return_value(GLib.Variant("(oa{sv})", (transfer.path, transfer.all()[I_TRANSFER])))
            with self.lock:
                self.queue.append(transfer)
                self.lock.notify()
        elif method == "GetCapabilities":
            invocation.return_dbus_error(ERROR + "NotSupported", "Not supported")
        else:
            invocation.return_dbus_error(ERROR + "NotImplemented", "Only sending files is supported")

    def work(self):
        """Sends the queued files in turn."""
        while True:
            with self.lock:
                while not self.queue and not self.closed:
                    self.lock.wait()
                if self.closed:
                    break
                transfer = self.queue.pop(0)
            GLib.idle_add(transfer.set_status, "active")
            try:
                with open(transfer.filename, "rb") as f:
                    chunks = iter(lambda: f.read(65536), b"")
                    self.connection.put(transfer.name, transfer.size, transfer.kind, chunks,
                                        lambda sent: GLib.idle_add(transfer.progress, sent),
                                        lambda: transfer.cancelled or self.closed)
                GLib.idle_add(lambda: (transfer.progress(transfer.size, True), transfer.set_status("complete")))
            except (ObexError, OSError) as e:
                log("%s: %s" % (transfer.name, e))
                GLib.idle_add(transfer.set_status, "error")
                if not isinstance(e, ObexError) or str(e) != "Cancelled":
                    # The connection is not to be trusted after a failed put.
                    GLib.idle_add(close_session, self)
                    break
        with self.lock:
            failed = self.queue
            self.queue = []
        for transfer in failed:
            GLib.idle_add(transfer.set_status, "error")

    def close(self):
        with self.lock:
            self.closed = True
            self.lock.notify()
        Gio.bus_unwatch_name(self.watch)
        threading.Thread(target=self.connection.disconnect, daemon=True).start()
        for transfer in list(self.transfers.values()):
            if transfer.status not in ("complete", "error"):
                transfer.set_status("error")
            transfer.gone()
        self.remove()


def close_session(session):
    if sessions.pop(session.path, None) is not None:
        session.close()
    return False


class Root(Exported):
    def __init__(self):
        super().__init__(ROOT, [I_CLIENT, I_AGENTS])

    def call(self, connection, sender, path, interface, method, params, invocation):
        args = params.unpack()
        if method == "CreateSession":
            self.create(sender, args[0], args[1], invocation)
        elif method == "RemoveSession":
            session = sessions.get(args[0])
            if session is None or session.owner != sender:
                invocation.return_dbus_error(ERROR + "NotAuthorized", "Not Authorized")
                return
            close_session(session)
            invocation.return_value(None)
        elif method == "RegisterAgent":
            if (sender, args[0]) in agents:
                invocation.return_dbus_error(ERROR + "AlreadyExists", "Already Exists")
                return
            agents.add((sender, args[0]))
            invocation.return_value(None)
        elif method == "UnregisterAgent":
            if (sender, args[0]) not in agents:
                invocation.return_dbus_error(ERROR + "DoesNotExist", "Does Not Exist")
                return
            agents.discard((sender, args[0]))
            invocation.return_value(None)

    def create(self, sender, destination, options, invocation):
        target = str(options.get("Target", "")).lower()
        if target not in ("opp", OPP):
            invocation.return_dbus_error(ERROR + "Failed", "Only sending files (opp) is supported")
            return
        address = destination.upper()
        if len(address) != 17:
            invocation.return_dbus_error(ERROR + "InvalidArguments", "Invalid arguments in method call")
            return

        def connect():
            try:
                connection = Connection(address, OPP)
                try:
                    connection.connect()
                except ObexError:
                    connection.close()
                    raise
            except ObexError as e:
                log("%s: %s" % (address, e))
                message = str(e)
                GLib.idle_add(lambda: invocation.return_dbus_error(ERROR + "Failed", message))
                return

            def created():
                session = Session(sender, address, connection)
                sessions[session.path] = session
                session.added()
                invocation.return_value(GLib.Variant("(o)", (session.path,)))
            GLib.idle_add(created)
        threading.Thread(target=connect, daemon=True).start()


def get_managed_objects(connection, sender, path, interface, method, params, invocation):
    objects = {ROOT: root.all()}
    for session in sessions.values():
        objects[session.path] = session.all()
        for transfer in session.transfers.values():
            objects[transfer.path] = transfer.all()
    invocation.return_value(GLib.Variant("(a{oa{sa{sv}}})", (objects,)))


loop = GLib.MainLoop()
root = None


def main():
    global bus, root
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    bus.register_object("/", I[OBJECT_MANAGER], get_managed_objects, None, None)
    root = Root()
    bus.signal_subscribe("org.freedesktop.DBus", "org.freedesktop.DBus", "NameOwnerChanged", "/org/freedesktop/DBus",
                         None, Gio.DBusSignalFlags.NONE,
                         lambda c, s, p, i, n, params: agents.difference_update(
                             {a for a in agents if a[0] == params[0]}) if not params[2] else None)
    Gio.bus_own_name_on_connection(bus, NAME, Gio.BusNameOwnerFlags.NONE, None, lambda *a: loop.quit())
    loop.run()


if __name__ == "__main__":
    main()
