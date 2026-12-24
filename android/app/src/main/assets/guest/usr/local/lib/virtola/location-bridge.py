#!/usr/bin/python3
"""Virtola GeoClue stand-in.

Provides org.freedesktop.GeoClue2 on the system bus with the phone's
location, which is what Firefox, the desktop portal (and so Flatpak apps)
and the desktop's night light ask for where they are. The real geoclue
finds the location from Wi-Fi networks and a GPS it cannot reach here;
the phone knows it already.

The location is asked of the phone only while a program wants it: when
the first client starts, this connects to Virtola
(app/virtola/LocationBridge.kt) over SOCKET and says how exactly, one
JSON object per line:

    {"op": "start", "accuracy": 8, "apps": ["firefox"]}

and Virtola sends each location it gets:

    {"lat": 50.98, "lon": 11.32, "accuracy": 12.0, "altitude": 230.0,
     "speed": 0.0, "heading": -1, "time": 1798122050.9}

When the last client stops, the connection closes, and Virtola stops
asking. Whether Virtola may know the location at all is up to the user
on the phone (Android's location permission).
"""

import json
import math
import os
import socket
import sys
import time

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

# Elsewhere only for the tests (tests/guest).
SOCKET = os.environ.get("VIRTOLA_LOCATION_SOCKET", "/tmp/virtola-location.sock")
NAME = "org.freedesktop.GeoClue2"
MANAGER = "/org/freedesktop/GeoClue2/Manager"
# The stand-in ends this long after its last client, as geoclue does.
IDLE_SECONDS = 60
UNKNOWN = -1.7976931348623157e308  # altitude unknown (geoclue's -G_MAXDOUBLE)

# GClueAccuracyLevel
NONE, COUNTRY, CITY, NEIGHBORHOOD, STREET, EXACT = 0, 1, 4, 5, 6, 8

XML = """
<node>
  <interface name="org.freedesktop.GeoClue2.Manager">
    <property name="InUse" type="b" access="read"/>
    <property name="AvailableAccuracyLevel" type="u" access="read"/>
    <method name="GetClient"><arg name="client" type="o" direction="out"/></method>
    <method name="CreateClient"><arg name="client" type="o" direction="out"/></method>
    <method name="DeleteClient"><arg name="client" type="o" direction="in"/></method>
    <method name="AddAgent"><arg name="id" type="s" direction="in"/></method>
  </interface>
  <interface name="org.freedesktop.GeoClue2.Client">
    <property name="Location" type="o" access="read"/>
    <property name="DistanceThreshold" type="u" access="readwrite"/>
    <property name="TimeThreshold" type="u" access="readwrite"/>
    <property name="DesktopId" type="s" access="readwrite"/>
    <property name="RequestedAccuracyLevel" type="u" access="readwrite"/>
    <property name="Active" type="b" access="read"/>
    <method name="Start"/>
    <method name="Stop"/>
    <signal name="LocationUpdated">
      <arg name="old" type="o"/>
      <arg name="new" type="o"/>
    </signal>
  </interface>
  <interface name="org.freedesktop.GeoClue2.Location">
    <property name="Latitude" type="d" access="read"/>
    <property name="Longitude" type="d" access="read"/>
    <property name="Accuracy" type="d" access="read"/>
    <property name="Altitude" type="d" access="read"/>
    <property name="Speed" type="d" access="read"/>
    <property name="Heading" type="d" access="read"/>
    <property name="Description" type="s" access="read"/>
    <property name="Timestamp" type="(tt)" access="read"/>
  </interface>
</node>
"""

NODE = Gio.DBusNodeInfo.new_for_xml(XML)
I_MANAGER, I_CLIENT, I_LOCATION = (NODE.lookup_interface(NAME + "." + n) for n in ("Manager", "Client", "Location"))

bus = None
clients = {}  # path -> Client
next_client = 1
app = None  # the connection to Virtola, while a client is active
buffered = b""
asked = None  # what was last asked of Virtola
idle = 0


def log(message):
    print("virtola-location: " + message, file=sys.stderr, flush=True)


def changed(path, interface, props):
    bus.emit_signal(None, path, "org.freedesktop.DBus.Properties", "PropertiesChanged",
                    GLib.Variant("(sa{sv}as)", (interface, props, [])))


def distance(a, b):
    """Metres between two fixes (haversine)."""
    la1, la2 = math.radians(a["lat"]), math.radians(b["lat"])
    dla, dlo = la2 - la1, math.radians(b["lon"] - a["lon"])
    h = math.sin(dla / 2) ** 2 + math.cos(la1) * math.cos(la2) * math.sin(dlo / 2) ** 2
    return 2 * 6371000 * math.asin(min(1, math.sqrt(h)))


class Client:
    def __init__(self, path, owner):
        self.path = path
        self.owner = owner
        self.desktop_id = ""
        self.accuracy = EXACT
        self.distance = 0
        self.time = 0
        self.active = False
        self.fix = None  # what the program was last given
        self.locations = []  # exported Location objects (registration, path)
        self.serial = 0
        self.registration = bus.register_object(path, I_CLIENT, self.on_call, self.get, self.set)
        self.watch = Gio.bus_watch_name_on_connection(bus, owner, Gio.BusNameWatcherFlags.NONE, None,
                                                      lambda *a: delete(self.path))

    def location_path(self):
        return self.locations[-1][1] if self.locations else "/"

    def get(self, connection, sender, path, interface, prop):
        return {
            "Location": GLib.Variant("o", self.location_path()),
            "DistanceThreshold": GLib.Variant("u", self.distance),
            "TimeThreshold": GLib.Variant("u", self.time),
            "DesktopId": GLib.Variant("s", self.desktop_id),
            "RequestedAccuracyLevel": GLib.Variant("u", self.accuracy),
            "Active": GLib.Variant("b", self.active),
        }.get(prop)

    def set(self, connection, sender, path, interface, prop, value):
        if prop == "DistanceThreshold":
            self.distance = value.unpack()
        elif prop == "TimeThreshold":
            self.time = value.unpack()
        elif prop == "DesktopId":
            self.desktop_id = value.unpack()
        elif prop == "RequestedAccuracyLevel":
            self.accuracy = value.unpack()
        else:
            return False
        changed(path, interface, {prop: value})
        if self.active:
            ask()
        return True

    def on_call(self, connection, sender, path, interface, method, params, invocation):
        if sender != self.owner:
            invocation.return_dbus_error("org.freedesktop.DBus.Error.AccessDenied", "not your client")
            return
        if method == "Start":
            # The desktop id names the program; without one geoclue refuses.
            if not self.desktop_id:
                invocation.return_dbus_error("org.freedesktop.DBus.Error.AccessDenied",
                                             "'DesktopId' property must be set")
                return
            self.active = True
            changed(self.path, I_CLIENT.name, {"Active": GLib.Variant("b", True)})
            invocation.return_value(None)
            ask()
            if last is not None:
                GLib.idle_add(self.update, last)
        elif method == "Stop":
            self.stop()
            invocation.return_value(None)

    def stop(self):
        if not self.active:
            return
        self.active = False
        changed(self.path, I_CLIENT.name, {"Active": GLib.Variant("b", False)})
        ask()

    def update(self, fix):
        """Gives the program a new location, if it moved and waited enough for it."""
        if not self.active:
            return False
        if self.fix is not None:
            if self.distance and distance(self.fix, fix) < self.distance:
                return False
            if self.time and fix["time"] - self.fix["time"] < self.time:
                return False
        self.fix = fix
        old = self.location_path()
        new = "%s/Location/%d" % (self.path, self.serial)
        self.serial += 1
        values = {
            "Latitude": GLib.Variant("d", fix["lat"]),
            "Longitude": GLib.Variant("d", fix["lon"]),
            "Accuracy": GLib.Variant("d", fix["accuracy"]),
            "Altitude": GLib.Variant("d", fix["altitude"] if fix.get("altitude") is not None else UNKNOWN),
            "Speed": GLib.Variant("d", fix["speed"] if fix.get("speed") is not None else -1.0),
            "Heading": GLib.Variant("d", fix["heading"] if fix.get("heading") is not None else -1.0),
            "Description": GLib.Variant("s", "Phone"),
            "Timestamp": GLib.Variant("(tt)", (int(fix["time"]), int((fix["time"] % 1) * 1e6))),
        }
        registration = bus.register_object(new, I_LOCATION, None, lambda c, s, p, i, prop: values.get(prop), None)
        self.locations.append((registration, new))
        bus.emit_signal(None, self.path, I_CLIENT.name, "LocationUpdated", GLib.Variant("(oo)", (old, new)))
        changed(self.path, I_CLIENT.name, {"Location": GLib.Variant("o", new)})
        # The program may still read the one before; older ones go.
        while len(self.locations) > 2:
            bus.unregister_object(self.locations.pop(0)[0])
        return False

    def remove(self):
        self.stop()
        Gio.bus_unwatch_name(self.watch)
        for registration, _ in self.locations:
            bus.unregister_object(registration)
        bus.unregister_object(self.registration)


last = None  # the last location Virtola sent


def new_client(owner):
    global next_client
    path = "/org/freedesktop/GeoClue2/Client/%d" % next_client
    next_client += 1
    clients[path] = Client(path, owner)
    return path


def delete(path):
    global idle
    client = clients.pop(path, None)
    if client is not None:
        client.remove()
    if not clients and not idle:
        idle = GLib.timeout_add_seconds(IDLE_SECONDS, quit_if_idle)


def on_manager(connection, sender, path, interface, method, params, invocation):
    if method == "GetClient":
        mine = [p for p, c in clients.items() if c.owner == sender]
        invocation.return_value(GLib.Variant("(o)", (mine[0] if mine else new_client(sender),)))
    elif method == "CreateClient":
        invocation.return_value(GLib.Variant("(o)", (new_client(sender),)))
    elif method == "DeleteClient":
        target = params.unpack()[0]
        if target in clients and clients[target].owner == sender:
            delete(target)
        invocation.return_value(None)
    elif method == "AddAgent":
        # The phone asks the user (Android's permission), so no agent is needed.
        invocation.return_value(None)


def manager_property(connection, sender, path, interface, prop):
    if prop == "InUse":
        return GLib.Variant("b", any(c.active for c in clients.values()))
    if prop == "AvailableAccuracyLevel":
        return GLib.Variant("u", EXACT)
    return None


# --- Virtola --------------------------------------------------------------

def ask():
    """Tells Virtola what the active clients want, connecting or closing as needed."""
    global asked, idle
    active = [c for c in clients.values() if c.active]
    changed(MANAGER, I_MANAGER.name, {"InUse": GLib.Variant("b", bool(active))})
    if not active:
        disconnect(retry=False)
        if not idle:
            idle = GLib.timeout_add_seconds(IDLE_SECONDS, quit_if_idle)
        return
    want = {"op": "start", "accuracy": max(c.accuracy for c in active),
            "apps": sorted({c.desktop_id for c in active})}
    if app is None and not connect():
        GLib.timeout_add_seconds(5, retry)
        return
    if want != asked:
        asked = want
        send(want)


def retry():
    if app is None and any(c.active for c in clients.values()):
        ask()
    return False


def quit_if_idle():
    global idle
    idle = 0
    # Ends with no client left (D-Bus starts it again for the next).
    if not clients:
        loop.quit()
    return False


def connect():
    global app, buffered
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        s.connect(SOCKET)
    except OSError:
        s.close()
        return False
    app, buffered = s, b""
    GLib.io_add_watch(s.fileno(), GLib.IO_IN | GLib.IO_HUP | GLib.IO_ERR, on_app)
    return True


def disconnect(retry=True):
    global app, asked, last
    if app is not None:
        app.close()
    # A later client gets a new location, not one from back then.
    app, asked, last = None, None, None
    if retry:
        GLib.timeout_add_seconds(5, globals()["retry"])


def send(message):
    try:
        app.sendall((json.dumps(message) + "\n").encode())
    except OSError:
        disconnect()


def on_app(fd, condition):
    global buffered, last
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
            fix = json.loads(line)
            fix = {
                "lat": float(fix["lat"]), "lon": float(fix["lon"]),
                "accuracy": float(fix.get("accuracy", 0)),
                "altitude": fix.get("altitude"), "speed": fix.get("speed"), "heading": fix.get("heading"),
                "time": float(fix.get("time", time.time())),
            }
        except (ValueError, KeyError, TypeError):
            continue
        last = fix
        for client in list(clients.values()):
            client.update(fix)
    return True


loop = GLib.MainLoop()


def main():
    global bus
    bus = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
    bus.register_object(MANAGER, I_MANAGER, on_manager, manager_property, None)
    Gio.bus_own_name_on_connection(bus, NAME, Gio.BusNameOwnerFlags.NONE, None,
                                   lambda *a: loop.quit())
    GLib.timeout_add_seconds(IDLE_SECONDS, quit_if_idle)
    loop.run()


if __name__ == "__main__":
    main()
