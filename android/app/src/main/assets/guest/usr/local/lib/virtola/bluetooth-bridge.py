#!/usr/bin/python3
"""Virtola BlueZ stand-in.

Provides org.bluez on the system bus with the phone's Bluetooth, which is
what Blueman (Mint's Bluetooth tool), bluetoothctl and other programs use.
bluetoothd itself cannot run here: it needs the kernel's Bluetooth sockets,
which Android gives no app. Android's Bluetooth does the work instead,
through Virtola (app/virtola/BluetoothBridge.kt), over SOCKET, one JSON
object per line.

This side asks ("op"), with an "id" where it waits for the answer:

    {"op": "hello"}
    {"op": "discovery", "on": true}
    {"op": "pair", "address": "AA:BB:CC:DD:EE:FF", "id": 3}
    {"op": "cancel_pair", "address": "..."}
    {"op": "remove", "address": "...", "id": 4}
    {"op": "connect", "address": "...", "id": 5}
    {"op": "disconnect", "address": "...", "id": 6}
    {"op": "power", "on": true, "id": 7}
    {"op": "discoverable", "on": true, "seconds": 180, "id": 8}

and, for Bluetooth LE devices (GATT; a handle names a characteristic or
descriptor of the services Virtola sent, values are hex):

    {"op": "gatt_read", "address": "...", "handle": 3, "id": 9}
    {"op": "gatt_write", "address": "...", "handle": 3, "value": "0100",
     "type": "request", "id": 10}  ("command": without response)
    {"op": "gatt_notify", "address": "...", "handle": 3, "on": true, "id": 11}

and for the serial ports (/dev/rfcomm<port>; channel 0: the device's
Serial Port service):

    {"op": "rfcomm_bind", "port": 0, "address": "...", "channel": 1, "id": 12}
    {"op": "rfcomm_release", "port": 0, "id": 13}
    {"op": "rfcomm_sync", "ports": {"0": {"address": "...", "channel": 0}}}
        (all bindings, after connecting)

Virtola says what there is ("ev"):

    {"ev": "adapter", "present": true, "powered": true, "name": "Galaxy S23",
     "address": "02:00:00:00:00:00", "discovering": false,
     "discoverable": false, "allowed": true}
    {"ev": "device", "address": "...", "name": "Headset", "class": 2360324,
     "type": "classic", "bonded": true, "connected": false, "rssi": -60,
     "uuids": ["0000110b-0000-1000-8000-00805f9b34fb"],
     "manufacturer": {"117": "0102"}, "service_data": {"<uuid>": "0a"},
     "tx_power": -8}  (the last three from LE advertising)
    {"ev": "lost", "address": "..."}
    {"ev": "reply", "id": 3, "error": "org.bluez.Error.AuthenticationFailed",
     "message": "..."}  (no "error" if it worked; "value" for gatt_read)
    {"ev": "services", "address": "...", "mtu": 247, "services": [
        {"handle": 1, "uuid": "...", "primary": true, "characteristics": [
            {"handle": 2, "uuid": "...", "properties": 18,
             "descriptors": [{"handle": 3, "uuid": "..."}]}]}]}
        (connected over GATT; "services": null once disconnected)
    {"ev": "value", "address": "...", "handle": 2, "value": "64"}
        (a notification or indication)
    {"ev": "rfcomm", "port": 0, "state": "connected"}
        (or "idle", "connecting", "failed")

The serial ports are bound through app.virtola.Rfcomm1 on /org/bluez,
which the machine's rfcomm command (/usr/local/bin/rfcomm) uses. "connect"
connects an LE device over GATT; Virtola answers once its
services are sent. A device event names only what changed, besides its
address. Pairing is confirmed on the phone (Android's own dialog), so
agents are taken but not asked. What is only the machine's (the adapter's
alias, devices' alias, trusted, blocked) is kept in STATE.
"""

import json
import os
import socket
import sys

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

# Elsewhere only for the tests (tests/guest).
SOCKET = os.environ.get("VIRTOLA_BLUETOOTH_SOCKET", "/tmp/virtola-bluetooth.sock")
STATE = os.environ.get("VIRTOLA_BLUETOOTH_STATE", "/var/lib/virtola/bluetooth.json")
NAME = "org.bluez"
ROOT = "/org/bluez"
ADAPTER = ROOT + "/hci0"
# Found devices that are not paired go this long after discovery ends (BlueZ's TemporaryTimeout).
TEMPORARY_SECONDS = int(os.environ.get("VIRTOLA_BLUETOOTH_TEMPORARY", "30"))
RETRY_SECONDS = int(os.environ.get("VIRTOLA_BLUETOOTH_RETRY", "5"))

XML = """
<node>
  <interface name="org.freedesktop.DBus.ObjectManager">
    <method name="GetManagedObjects">
      <arg name="objects" type="a{oa{sa{sv}}}" direction="out"/>
    </method>
    <signal name="InterfacesAdded">
      <arg name="object" type="o"/>
      <arg name="interfaces" type="a{sa{sv}}"/>
    </signal>
    <signal name="InterfacesRemoved">
      <arg name="object" type="o"/>
      <arg name="interfaces" type="as"/>
    </signal>
  </interface>
  <interface name="org.bluez.AgentManager1">
    <method name="RegisterAgent">
      <arg name="agent" type="o" direction="in"/><arg name="capability" type="s" direction="in"/>
    </method>
    <method name="UnregisterAgent"><arg name="agent" type="o" direction="in"/></method>
    <method name="RequestDefaultAgent"><arg name="agent" type="o" direction="in"/></method>
  </interface>
  <interface name="org.bluez.ProfileManager1">
    <method name="RegisterProfile">
      <arg name="profile" type="o" direction="in"/><arg name="UUID" type="s" direction="in"/>
      <arg name="options" type="a{sv}" direction="in"/>
    </method>
    <method name="UnregisterProfile"><arg name="profile" type="o" direction="in"/></method>
  </interface>
  <interface name="app.virtola.Rfcomm1">
    <method name="Bind">
      <arg name="port" type="u" direction="in"/><arg name="address" type="s" direction="in"/>
      <arg name="channel" type="y" direction="in"/>
    </method>
    <method name="Release"><arg name="port" type="u" direction="in"/></method>
    <method name="List"><arg name="ports" type="a(usys)" direction="out"/></method>
  </interface>
  <interface name="org.bluez.Adapter1">
    <method name="StartDiscovery"/>
    <method name="StopDiscovery"/>
    <method name="RemoveDevice"><arg name="device" type="o" direction="in"/></method>
    <method name="SetDiscoveryFilter"><arg name="properties" type="a{sv}" direction="in"/></method>
    <method name="GetDiscoveryFilters"><arg name="filters" type="as" direction="out"/></method>
    <property name="Address" type="s" access="read"/>
    <property name="AddressType" type="s" access="read"/>
    <property name="Name" type="s" access="read"/>
    <property name="Alias" type="s" access="readwrite"/>
    <property name="Class" type="u" access="read"/>
    <property name="Connectable" type="b" access="readwrite"/>
    <property name="Powered" type="b" access="readwrite"/>
    <property name="PowerState" type="s" access="read"/>
    <property name="Discoverable" type="b" access="readwrite"/>
    <property name="DiscoverableTimeout" type="u" access="readwrite"/>
    <property name="Pairable" type="b" access="readwrite"/>
    <property name="PairableTimeout" type="u" access="readwrite"/>
    <property name="Discovering" type="b" access="read"/>
    <property name="UUIDs" type="as" access="read"/>
    <property name="Modalias" type="s" access="read"/>
    <property name="Roles" type="as" access="read"/>
  </interface>
  <interface name="org.bluez.Media1">
    <method name="RegisterEndpoint">
      <arg name="endpoint" type="o" direction="in"/><arg name="properties" type="a{sv}" direction="in"/>
    </method>
    <method name="UnregisterEndpoint"><arg name="endpoint" type="o" direction="in"/></method>
    <method name="RegisterApplication">
      <arg name="root" type="o" direction="in"/><arg name="options" type="a{sv}" direction="in"/>
    </method>
    <method name="UnregisterApplication"><arg name="root" type="o" direction="in"/></method>
    <property name="SupportedUUIDs" type="as" access="read"/>
  </interface>
  <interface name="org.bluez.Device1">
    <method name="Connect"/>
    <method name="Disconnect"/>
    <method name="ConnectProfile"><arg name="UUID" type="s" direction="in"/></method>
    <method name="DisconnectProfile"><arg name="UUID" type="s" direction="in"/></method>
    <method name="Pair"/>
    <method name="CancelPairing"/>
    <property name="Address" type="s" access="read"/>
    <property name="AddressType" type="s" access="read"/>
    <property name="Name" type="s" access="read"/>
    <property name="Icon" type="s" access="read"/>
    <property name="Class" type="u" access="read"/>
    <property name="Appearance" type="q" access="read"/>
    <property name="UUIDs" type="as" access="read"/>
    <property name="Paired" type="b" access="read"/>
    <property name="Bonded" type="b" access="read"/>
    <property name="Connected" type="b" access="read"/>
    <property name="Trusted" type="b" access="readwrite"/>
    <property name="Blocked" type="b" access="readwrite"/>
    <property name="WakeAllowed" type="b" access="readwrite"/>
    <property name="Alias" type="s" access="readwrite"/>
    <property name="Adapter" type="o" access="read"/>
    <property name="LegacyPairing" type="b" access="read"/>
    <property name="RSSI" type="n" access="read"/>
    <property name="TxPower" type="n" access="read"/>
    <property name="ManufacturerData" type="a{qv}" access="read"/>
    <property name="ServiceData" type="a{sv}" access="read"/>
    <property name="ServicesResolved" type="b" access="read"/>
  </interface>
  <interface name="org.bluez.GattService1">
    <property name="UUID" type="s" access="read"/>
    <property name="Primary" type="b" access="read"/>
    <property name="Device" type="o" access="read"/>
    <property name="Includes" type="ao" access="read"/>
    <property name="Handle" type="q" access="read"/>
  </interface>
  <interface name="org.bluez.GattCharacteristic1">
    <method name="ReadValue">
      <arg name="options" type="a{sv}" direction="in"/><arg name="value" type="ay" direction="out"/>
    </method>
    <method name="WriteValue">
      <arg name="value" type="ay" direction="in"/><arg name="options" type="a{sv}" direction="in"/>
    </method>
    <method name="StartNotify"/>
    <method name="StopNotify"/>
    <property name="UUID" type="s" access="read"/>
    <property name="Service" type="o" access="read"/>
    <property name="Value" type="ay" access="read"/>
    <property name="Notifying" type="b" access="read"/>
    <property name="Flags" type="as" access="read"/>
    <property name="Handle" type="q" access="read"/>
    <property name="MTU" type="q" access="read"/>
  </interface>
  <interface name="org.bluez.GattDescriptor1">
    <method name="ReadValue">
      <arg name="options" type="a{sv}" direction="in"/><arg name="value" type="ay" direction="out"/>
    </method>
    <method name="WriteValue">
      <arg name="value" type="ay" direction="in"/><arg name="options" type="a{sv}" direction="in"/>
    </method>
    <property name="UUID" type="s" access="read"/>
    <property name="Characteristic" type="o" access="read"/>
    <property name="Value" type="ay" access="read"/>
    <property name="Flags" type="as" access="read"/>
    <property name="Handle" type="q" access="read"/>
  </interface>
</node>
"""

NODE = Gio.DBusNodeInfo.new_for_xml(XML)
I = {i.name: i for i in NODE.interfaces}
OBJECT_MANAGER = "org.freedesktop.DBus.ObjectManager"
I_AGENTS, I_PROFILES, I_ADAPTER, I_MEDIA, I_DEVICE = (
    "org.bluez.AgentManager1", "org.bluez.ProfileManager1", "org.bluez.Adapter1", "org.bluez.Media1",
    "org.bluez.Device1")
I_SERVICE, I_CHARACTERISTIC, I_DESCRIPTOR = (
    "org.bluez.GattService1", "org.bluez.GattCharacteristic1", "org.bluez.GattDescriptor1")
I_RFCOMM = "app.virtola.Rfcomm1"
ERROR = "org.bluez.Error."
# Characteristic properties (Bluetooth Core, Vol 3, Part G, 3.3.1.1), as BlueZ names them.
FLAGS = [(0x01, "broadcast"), (0x02, "read"), (0x04, "write-without-response"), (0x08, "write"),
         (0x10, "notify"), (0x20, "indicate"), (0x40, "authenticated-signed-writes"),
         (0x80, "extended-properties")]

bus = None
adapter = None  # the Adapter, while the phone has one
devices = {}  # address -> Device
agents = {}  # (owner, path) -> capability
default_agent = None
profiles = {}  # (owner, path) -> (uuid, options); used by later stages
endpoints = set()  # (owner, path) of Media1 registrations
app = None  # the connection to Virtola
buffered = b""
waiting = {}  # id -> (invocation, on_success)
next_id = 1
seekers = {}  # owner -> watch id, programs that started discovery
ports = {}  # rfcomm port -> {"address", "channel", "state"}
saved = {"alias": None, "devices": {}}


def log(message):
    print("virtola-bluetooth: " + message, file=sys.stderr, flush=True)


def load():
    global saved
    try:
        with open(STATE) as f:
            data = json.load(f)
        if isinstance(data, dict) and isinstance(data.get("devices"), dict):
            saved = {"alias": data.get("alias"), "devices": data["devices"]}
    except (OSError, ValueError):
        pass


def save():
    try:
        os.makedirs(os.path.dirname(STATE), exist_ok=True)
        tmp = STATE + ".tmp"
        with open(tmp, "w") as f:
            json.dump(saved, f)
        os.replace(tmp, STATE)
    except OSError as e:
        log("cannot save %s: %s" % (STATE, e))


def remembered(address):
    return saved["devices"].setdefault(address, {})


def changed(path, interface, props, gone=()):
    if props or gone:
        bus.emit_signal(None, path, "org.freedesktop.DBus.Properties", "PropertiesChanged",
                        GLib.Variant("(sa{sv}as)", (interface, props, list(gone))))


def error(invocation, name, message):
    invocation.return_dbus_error(ERROR + name, message)


# --- Icons, from the class of device (BlueZ's class_to_icon) ----------------

def icon_for(cls, appearance=None):
    major, minor = (cls >> 8) & 0x1f, (cls >> 2) & 0x3f
    if major == 1:
        return "computer"
    if major == 2:
        return "modem" if minor in (3, 4) else "phone"
    if major == 3:
        return "network-wireless"
    if major == 4:
        return {1: "audio-headset", 2: "audio-headset", 6: "audio-headphones", 11: "camera-video",
                12: "camera-video", 13: "camera-video", 14: "video-display", 15: "video-display",
                16: "video-display"}.get(minor, "audio-card")
    if major == 5:
        kind = (minor >> 4) & 0x03
        if kind == 1:
            return "input-keyboard"
        if kind == 2:
            return "input-mouse"
        return {1: "input-gaming", 2: "input-gaming", 5: "input-tablet"}.get(minor & 0x0f, "input-keyboard"
                                                                             if kind == 3 else None)
    if major == 6:
        if minor & 0x20:
            return "printer"
        if minor & 0x08:
            return "camera-photo"
        return "scanner" if minor & 0x10 else None
    if appearance is not None:
        return {0x03c1: "input-keyboard", 0x03c2: "input-mouse", 0x03c3: "input-gaming", 0x03c4: "input-gaming",
                0x0941: "audio-headset", 0x0942: "audio-headphones"}.get(appearance)
    return None


def device_path(address):
    return ADAPTER + "/dev_" + address.replace(":", "_")


# --- Objects ----------------------------------------------------------------

class Exported:
    """An object on the bus with some of the interfaces above."""

    def __init__(self, path, interfaces):
        self.path = path
        self.interfaces = interfaces
        self.registrations = [bus.register_object(path, I[name], self.call, self.get, self.set)
                              for name in interfaces]

    def properties(self, interface):
        values = {}
        for prop in I[interface].properties:
            value = self.get(bus, None, self.path, interface, prop.name)
            if value is not None:
                values[prop.name] = value
        return values

    def all(self):
        return {name: self.properties(name) for name in self.interfaces}

    def added(self):
        bus.emit_signal(None, "/", OBJECT_MANAGER, "InterfacesAdded",
                        GLib.Variant("(oa{sa{sv}})", (self.path, self.all())))

    def remove(self):
        for registration in self.registrations:
            bus.unregister_object(registration)
        bus.emit_signal(None, "/", OBJECT_MANAGER, "InterfacesRemoved",
                        GLib.Variant("(oas)", (self.path, self.interfaces)))

    def call(self, connection, sender, path, interface, method, params, invocation):
        invocation.return_dbus_error("org.freedesktop.DBus.Error.UnknownMethod", method)

    def get(self, connection, sender, path, interface, prop):
        return None

    def set(self, connection, sender, path, interface, prop, value):
        return False


class Adapter(Exported):
    def __init__(self, state):
        self.state = state
        self.discoverable_timeout = 180
        self.pairable = True
        super().__init__(ADAPTER, [I_ADAPTER, I_MEDIA])

    def alias(self):
        return saved["alias"] or self.state.get("name") or "Phone"

    def get(self, connection, sender, path, interface, prop):
        s = self.state
        if interface == I_MEDIA:
            return GLib.Variant("as", []) if prop == "SupportedUUIDs" else None
        value = {
            "Address": ("s", s.get("address") or "02:00:00:00:00:00"),
            "AddressType": ("s", "public"),
            "Name": ("s", s.get("name") or "Phone"),
            "Alias": ("s", self.alias()),
            # A phone (smartphone), as the phone says it is to others.
            "Class": ("u", 0x5a020c),
            "Connectable": ("b", bool(s.get("powered"))),
            "Powered": ("b", bool(s.get("powered"))),
            "PowerState": ("s", "on" if s.get("powered") else "off"),
            "Discoverable": ("b", bool(s.get("discoverable"))),
            "DiscoverableTimeout": ("u", self.discoverable_timeout),
            "Pairable": ("b", self.pairable),
            "PairableTimeout": ("u", 0),
            "Discovering": ("b", bool(s.get("discovering"))),
            "UUIDs": ("as", []),
            "Modalias": ("s", "usb:v1D6Bp0246d0552"),
            "Roles": ("as", ["central", "peripheral"]),
        }.get(prop)
        return GLib.Variant(*value) if value else None

    def set(self, connection, sender, path, interface, prop, value):
        if prop == "Alias":
            saved["alias"] = value.unpack() or None
            save()
            changed(self.path, I_ADAPTER, {"Alias": GLib.Variant("s", self.alias())})
            return True
        if prop == "Pairable":
            self.pairable = value.unpack()
            changed(self.path, I_ADAPTER, {"Pairable": value})
            return True
        if prop == "DiscoverableTimeout":
            self.discoverable_timeout = value.unpack()
            changed(self.path, I_ADAPTER, {"DiscoverableTimeout": value})
            return True
        if prop in ("Powered", "Discoverable"):
            # Android asks the user (or refuses); the property changes when the phone says so.
            op = "power" if prop == "Powered" else "discoverable"
            request({"op": op, "on": value.unpack(), "seconds": self.discoverable_timeout}, None)
            return True
        return False

    def update(self, state):
        old = self.all()[I_ADAPTER]
        self.state = state
        new = self.all()[I_ADAPTER]
        changed(self.path, I_ADAPTER, {k: v for k, v in new.items() if old.get(k) != v})

    def call(self, connection, sender, path, interface, method, params, invocation):
        if interface == I_MEDIA:
            key = (sender, params.unpack()[0])
            if method.startswith("Register"):
                endpoints.add(key)
            else:
                endpoints.discard(key)
            invocation.return_value(None)
            return
        if method == "StartDiscovery":
            if not self.state.get("powered"):
                error(invocation, "NotReady", "Resource Not Ready")
                return
            if sender in seekers:
                error(invocation, "InProgress", "Operation already in progress")
                return
            seekers[sender] = Gio.bus_watch_name_on_connection(
                bus, sender, Gio.BusNameWatcherFlags.NONE, None, lambda *a: stop_seeking(sender))
            want_discovery()
            invocation.return_value(None)
        elif method == "StopDiscovery":
            if sender not in seekers:
                error(invocation, "Failed", "No discovery started")
                return
            stop_seeking(sender)
            invocation.return_value(None)
        elif method == "SetDiscoveryFilter":
            # Android finds classic and LE devices in one discovery.
            invocation.return_value(None)
        elif method == "GetDiscoveryFilters":
            invocation.return_value(GLib.Variant("(as)", (["UUIDs", "RSSI", "Pathloss", "Transport",
                                                           "DuplicateData", "Discoverable", "Pattern"],)))
        elif method == "RemoveDevice":
            target = params.unpack()[0]
            device = next((d for d in devices.values() if d.path == target), None)
            if device is None:
                error(invocation, "DoesNotExist", "Does Not Exist")
                return
            if device.state.get("bonded"):
                request({"op": "remove", "address": device.address}, invocation,
                        lambda reply: forget(device.address, keep_saved=False))
            else:
                forget(device.address, keep_saved=False)
                invocation.return_value(None)
        else:
            super().call(connection, sender, path, interface, method, params, invocation)


class Device(Exported):
    def __init__(self, address, state):
        self.address = address
        self.state = state
        self.pairing = None  # the Pair call, while it runs
        self.temporary = 0  # timer to forget it, if found only
        self.services = None  # its GATT objects (services first), while connected over GATT
        self.handles = {}  # handle -> Characteristic or Descriptor
        super().__init__(device_path(address), [I_DEVICE])

    def resolved(self, message):
        """The services Virtola found (or None: disconnected)."""
        old = self.properties(I_DEVICE)
        self.drop_services()
        found = message.get("services")
        if isinstance(found, list):
            mtu = int(message.get("mtu") or 23)
            self.services = []
            for s in found:
                service = Service(self, s)
                self.services.append(service)
                for c in s.get("characteristics") or []:
                    characteristic = Characteristic(service, c, mtu)
                    self.services.append(characteristic)
                    self.handles[characteristic.handle] = characteristic
                    for d in c.get("descriptors") or []:
                        descriptor = Descriptor(characteristic, d)
                        self.services.append(descriptor)
                        self.handles[descriptor.handle] = descriptor
            for exported in self.services:
                exported.added()
        new = self.properties(I_DEVICE)
        changed(self.path, I_DEVICE, {k: v for k, v in new.items() if old.get(k) != v})

    def drop_services(self):
        if self.services is None:
            return
        for exported in reversed(self.services):
            exported.remove()
        self.services = None
        self.handles = {}

    def remove(self):
        self.drop_services()
        super().remove()

    def get(self, connection, sender, path, interface, prop):
        s, mine = self.state, saved["devices"].get(self.address, {})
        cls = s.get("class")
        uuids = s.get("uuids") or []
        value = {
            "Address": ("s", self.address),
            "AddressType": ("s", "random" if s.get("type") == "le" and s.get("random") else "public"),
            "Name": ("s", s["name"]) if s.get("name") else None,
            "Icon": ("s", icon_for(cls or 0, s.get("appearance"))) if icon_for(cls or 0, s.get("appearance")) else None,
            "Class": ("u", cls) if cls else None,
            "Appearance": ("q", s["appearance"]) if s.get("appearance") is not None else None,
            "UUIDs": ("as", uuids),
            "Paired": ("b", bool(s.get("bonded"))),
            "Bonded": ("b", bool(s.get("bonded"))),
            "Connected": ("b", bool(s.get("connected") or self.services is not None)),
            "Trusted": ("b", bool(mine.get("trusted"))),
            "Blocked": ("b", bool(mine.get("blocked"))),
            "WakeAllowed": ("b", bool(mine.get("wake"))),
            "Alias": ("s", mine.get("alias") or s.get("name") or self.address.replace(":", "-")),
            "Adapter": ("o", ADAPTER),
            "LegacyPairing": ("b", False),
            "RSSI": ("n", s["rssi"]) if s.get("rssi") is not None else None,
            "TxPower": ("n", s["tx_power"]) if s.get("tx_power") is not None else None,
            "ManufacturerData": ("a{qv}", {int(k): GLib.Variant("ay", unhex(v))
                                           for k, v in s["manufacturer"].items()}) if s.get("manufacturer") else None,
            "ServiceData": ("a{sv}", {k: GLib.Variant("ay", unhex(v))
                                      for k, v in s["service_data"].items()}) if s.get("service_data") else None,
            # Classic devices: their profiles are the phone's, connected as soon as it is.
            "ServicesResolved": ("b", self.services is not None or (bool(s.get("connected"))
                                                                    and s.get("type") == "classic")),
        }.get(prop)
        return GLib.Variant(*value) if value else None

    def set(self, connection, sender, path, interface, prop, value):
        keys = {"Trusted": "trusted", "Blocked": "blocked", "WakeAllowed": "wake", "Alias": "alias"}
        if prop not in keys:
            return False
        remembered(self.address)[keys[prop]] = value.unpack()
        save()
        changed(self.path, I_DEVICE, {prop: self.get(None, None, self.path, I_DEVICE, prop)})
        return True

    def update(self, state):
        old = self.properties(I_DEVICE)
        self.state = state
        new = self.properties(I_DEVICE)
        changed(self.path, I_DEVICE, {k: v for k, v in new.items() if old.get(k) != v},
                [k for k in old if k not in new])

    def call(self, connection, sender, path, interface, method, params, invocation):
        if saved["devices"].get(self.address, {}).get("blocked") and method in ("Connect", "ConnectProfile", "Pair"):
            error(invocation, "Failed", "Device is blocked")
            return
        if method == "Pair":
            if self.state.get("bonded"):
                error(invocation, "AlreadyExists", "Already Exists")
                return
            if self.pairing is not None:
                error(invocation, "InProgress", "In Progress")
                return
            self.pairing = invocation

            def done(reply=None):
                self.pairing = None
            request({"op": "pair", "address": self.address}, invocation, done, on_error=done)
        elif method == "CancelPairing":
            if self.pairing is None:
                error(invocation, "DoesNotExist", "Does Not Exist")
                return
            send({"op": "cancel_pair", "address": self.address})
            invocation.return_value(None)
        elif method in ("Connect", "ConnectProfile"):
            message = {"op": "connect", "address": self.address}
            if method == "ConnectProfile":
                message["uuid"] = params.unpack()[0]
            request(message, invocation)
        elif method in ("Disconnect", "DisconnectProfile"):
            request({"op": "disconnect", "address": self.address}, invocation)
        else:
            super().call(connection, sender, path, interface, method, params, invocation)


# --- GATT (Bluetooth LE devices, connected through the phone) --------------

def unhex(value):
    try:
        return bytes.fromhex(str(value))
    except ValueError:
        return b""


def option(params, name):
    """An option of ReadValue or WriteValue (their last argument)."""
    return params.unpack()[-1].get(name)


class Service(Exported):
    def __init__(self, device, info):
        self.device = device
        self.handle = int(info.get("handle", 0))
        self.uuid = str(info.get("uuid", "")).lower()
        self.primary = bool(info.get("primary", True))
        super().__init__(device.path + "/service%04x" % self.handle, [I_SERVICE])

    def get(self, connection, sender, path, interface, prop):
        value = {
            "UUID": ("s", self.uuid),
            "Primary": ("b", self.primary),
            "Device": ("o", self.device.path),
            "Includes": ("ao", []),
            "Handle": ("q", self.handle & 0xffff),
        }.get(prop)
        return GLib.Variant(*value) if value else None


class Attribute(Exported):
    """A characteristic or descriptor: its value is read and written on the device."""

    interface = None

    def __init__(self, device, path, info):
        self.device = device
        self.handle = int(info.get("handle", 0))
        self.uuid = str(info.get("uuid", "")).lower()
        self.value = b""
        super().__init__(path, [self.interface])

    def set_value(self, value, always=False):
        """always: for a notification, which programs want even if the value is the same."""
        if always or value != self.value:
            self.value = value
            changed(self.path, self.interface, {"Value": GLib.Variant("ay", value)})

    def call(self, connection, sender, path, interface, method, params, invocation):
        if method == "ReadValue":
            offset = option(params, "offset") or 0

            def read(reply):
                self.set_value(unhex(reply.get("value", "")))
                return GLib.Variant("(ay)", (self.value[offset:],))
            self.ask({"op": "gatt_read"}, invocation, read)
        elif method == "WriteValue":
            value, options = params.unpack()
            if options.get("offset"):
                error(invocation, "NotSupported", "Writing at an offset is not supported")
                return
            kind = options.get("type") or self.write_type()
            if kind == "reliable":
                kind = "request"
            data = bytes(value)
            self.ask({"op": "gatt_write", "value": data.hex(), "type": kind}, invocation,
                     lambda reply: self.set_value(data))
        else:
            super().call(connection, sender, path, interface, method, params, invocation)

    def write_type(self):
        return "request"

    def ask(self, message, invocation, on_success=None):
        if self.device.services is None or self.device.handles.get(self.handle) is not self:
            error(invocation, "NotConnected", "Not Connected")
            return
        message.update({"address": self.device.address, "handle": self.handle})
        request(message, invocation, on_success)


class Characteristic(Attribute):
    interface = I_CHARACTERISTIC

    def __init__(self, service, info, mtu):
        self.service = service
        self.properties_mask = int(info.get("properties", 0))
        self.mtu = mtu
        self.notifiers = {}  # owner -> watch id, programs that started notifications
        self.notifying = False
        super().__init__(service.device, service.path + "/char%04x" % int(info.get("handle", 0)), info)

    def flags(self):
        return [name for bit, name in FLAGS if self.properties_mask & bit]

    def write_type(self):
        return "command" if self.properties_mask & 0x0c == 0x04 else "request"

    def get(self, connection, sender, path, interface, prop):
        value = {
            "UUID": ("s", self.uuid),
            "Service": ("o", self.service.path),
            "Value": ("ay", self.value),
            "Notifying": ("b", self.notifying),
            "Flags": ("as", self.flags()),
            "Handle": ("q", self.handle & 0xffff),
            "MTU": ("q", self.mtu & 0xffff),
        }.get(prop)
        return GLib.Variant(*value) if value else None

    def set_notifying(self, on):
        if on != self.notifying:
            self.notifying = on
            changed(self.path, I_CHARACTERISTIC, {"Notifying": GLib.Variant("b", on)})

    def call(self, connection, sender, path, interface, method, params, invocation):
        if method == "StartNotify":
            if not self.properties_mask & 0x30:
                error(invocation, "NotSupported", "Operation is not supported")
                return
            if sender in self.notifiers:
                invocation.return_value(None)
                return
            if self.notifiers or self.notifying:
                self.watch(sender)
                invocation.return_value(None)
                return

            def started(reply):
                self.watch(sender)
                self.set_notifying(True)
            self.ask({"op": "gatt_notify", "on": True}, invocation, started)
        elif method == "StopNotify":
            if sender not in self.notifiers:
                error(invocation, "Failed", "No notify session started")
                return
            self.unwatch(sender)
            invocation.return_value(None)
        else:
            super().call(connection, sender, path, interface, method, params, invocation)

    def watch(self, owner):
        self.notifiers[owner] = Gio.bus_watch_name_on_connection(
            bus, owner, Gio.BusNameWatcherFlags.NONE, None, lambda *a: self.unwatch(owner))

    def unwatch(self, owner):
        watch = self.notifiers.pop(owner, None)
        if watch is None:
            return
        Gio.bus_unwatch_name(watch)
        if not self.notifiers and self.notifying:
            self.set_notifying(False)
            if self.device.handles.get(self.handle) is self:
                request({"op": "gatt_notify", "address": self.device.address, "handle": self.handle,
                         "on": False}, None)

    def remove(self):
        for watch in self.notifiers.values():
            Gio.bus_unwatch_name(watch)
        self.notifiers = {}
        super().remove()


class Descriptor(Attribute):
    interface = I_DESCRIPTOR

    def __init__(self, characteristic, info):
        self.characteristic = characteristic
        super().__init__(characteristic.device, characteristic.path + "/desc%04x" % int(info.get("handle", 0)),
                         info)

    def get(self, connection, sender, path, interface, prop):
        value = {
            "UUID": ("s", self.uuid),
            "Characteristic": ("o", self.characteristic.path),
            "Value": ("ay", self.value),
            "Flags": ("as", ["read", "write"]),
            "Handle": ("q", self.handle & 0xffff),
        }.get(prop)
        return GLib.Variant(*value) if value else None


def on_services(message):
    device = devices.get(str(message.get("address", "")).upper())
    if device is not None:
        device.resolved(message)


def on_value(message):
    device = devices.get(str(message.get("address", "")).upper())
    attribute = device.handles.get(message.get("handle")) if device is not None else None
    if attribute is not None:
        attribute.set_value(unhex(message.get("value", "")), always=True)


class Root(Exported):
    """/org/bluez: agents, profiles and serial ports."""

    def __init__(self):
        super().__init__(ROOT, [I_AGENTS, I_PROFILES, I_RFCOMM])

    def call(self, connection, sender, path, interface, method, params, invocation):
        global default_agent
        args = params.unpack()
        if interface == I_RFCOMM:
            self.rfcomm(method, args, invocation)
            return
        key = (sender, args[0])
        if method == "RegisterAgent":
            if key in agents:
                error(invocation, "AlreadyExists", "Already Exists")
                return
            agents[key] = args[1]
        elif method == "UnregisterAgent":
            if agents.pop(key, None) is None:
                error(invocation, "DoesNotExist", "Does Not Exist")
                return
            if default_agent == key:
                default_agent = None
        elif method == "RequestDefaultAgent":
            if key not in agents:
                error(invocation, "DoesNotExist", "Does Not Exist")
                return
            default_agent = key
        elif method == "RegisterProfile":
            if key in profiles:
                error(invocation, "AlreadyExists", "Already Exists")
                return
            profiles[key] = (args[1].lower(), args[2])
        elif method == "UnregisterProfile":
            if profiles.pop(key, None) is None:
                error(invocation, "DoesNotExist", "Does Not Exist")
                return
        invocation.return_value(None)


    def rfcomm(self, method, args, invocation):
        if method == "List":
            invocation.return_value(GLib.Variant("(a(usys))", ([
                (port, p["address"], p["channel"], p["state"]) for port, p in sorted(ports.items())],)))
            return
        port = args[0]
        if method == "Bind":
            address, channel = args[1].upper(), args[2]
            if port in ports:
                error(invocation, "AlreadyExists", "Address already in use")
                return
            if len(address) != 17:
                error(invocation, "InvalidArguments", "Not a Bluetooth address")
                return

            def bound(reply):
                ports[port] = {"address": address, "channel": channel, "state": "idle"}
            request({"op": "rfcomm_bind", "port": port, "address": address, "channel": channel}, invocation, bound)
        elif method == "Release":
            if port not in ports:
                error(invocation, "DoesNotExist", "No such device")
                return
            def released(reply):
                ports.pop(port, None)
            request({"op": "rfcomm_release", "port": port}, invocation, released)


def on_rfcomm(message):
    port = ports.get(message.get("port"))
    if port is not None and isinstance(message.get("state"), str):
        port["state"] = message["state"]


def get_managed_objects(connection, sender, path, interface, method, params, invocation):
    objects = {}
    everything = [root] + ([adapter] if adapter else [])
    for device in devices.values():
        everything += [device] + (device.services or [])
    for exported in everything:
        objects[exported.path] = exported.all()
    invocation.return_value(GLib.Variant("(a{oa{sa{sv}}})", (objects,)))


def bus_gone(owner):
    """Drops what a program that left the bus registered."""
    global default_agent
    for table in (agents, profiles):
        for key in [k for k in table if k[0] == owner]:
            del table[key]
    endpoints.difference_update({k for k in endpoints if k[0] == owner})
    if default_agent and default_agent[0] == owner:
        default_agent = None


# --- Discovery --------------------------------------------------------------

def want_discovery():
    send({"op": "discovery", "on": bool(seekers)})


def stop_seeking(owner):
    watch = seekers.pop(owner, None)
    if watch is not None:
        Gio.bus_unwatch_name(watch)
    want_discovery()
    if not seekers:
        for device in devices.values():
            forget_later(device)


def forget_later(device):
    if device.state.get("bonded") or device.state.get("connected") or device.temporary:
        return

    def gone():
        device.temporary = 0
        if not seekers and not device.state.get("bonded") and not device.state.get("connected"):
            forget(device.address)
        return False
    device.temporary = GLib.timeout_add_seconds(TEMPORARY_SECONDS, gone)


def forget(address, keep_saved=True):
    device = devices.pop(address, None)
    if device is not None:
        if device.temporary:
            GLib.source_remove(device.temporary)
        device.remove()
    if not keep_saved and saved["devices"].pop(address, None) is not None:
        save()


# --- Virtola --------------------------------------------------------------

def request(message, invocation, on_success=None, on_error=None):
    """Asks Virtola; answers invocation (if any) when it replies, with what
    on_success(reply) returns (a GLib.Variant, or None for no value)."""
    global next_id
    if app is None:
        if on_error:
            on_error()
        if invocation is not None:
            error(invocation, "NotReady", "Virtola is not reachable")
        return
    message["id"] = next_id
    waiting[next_id] = (invocation, on_success, on_error)
    next_id += 1
    send(message)


def on_reply(message):
    invocation, on_success, on_error = waiting.pop(message.get("id"), (None, None, None))
    if message.get("error"):
        if on_error:
            on_error()
        if invocation is not None:
            name = str(message["error"])
            invocation.return_dbus_error(name if name.startswith(ERROR) else ERROR + "Failed",
                                         str(message.get("message") or name))
        return
    result = on_success(message) if on_success else None
    if invocation is not None:
        invocation.return_value(result)


def on_adapter(state):
    global adapter
    if not state.get("present"):
        if adapter is not None:
            for address in list(devices):
                forget(address)
            adapter.remove()
            adapter = None
        return
    if adapter is None:
        adapter = Adapter(state)
        adapter.added()
    else:
        adapter.update(state)


def on_device(state):
    if adapter is None:
        return
    address = str(state.get("address", "")).upper()
    if len(address) != 17:
        return
    device = devices.get(address)
    if device is None:
        # Only paired, connected or just found devices are shown: a device
        # just removed is not brought back by the phone's last word on it.
        if not (state.get("bonded") or state.get("connected") or seekers):
            return
        device = Device(address, {k: v for k, v in state.items() if k != "address"})
        devices[address] = device
        device.added()
    else:
        merged = dict(device.state)
        merged.update({k: v for k, v in state.items() if k != "address"})
        device.update(merged)
    if device.temporary and (device.state.get("bonded") or seekers):
        GLib.source_remove(device.temporary)
        device.temporary = 0
    if not seekers:
        forget_later(device)


def on_event(message):
    ev = message.get("ev")
    if ev == "adapter":
        on_adapter(message)
    elif ev == "device":
        on_device(message)
    elif ev == "lost":
        forget(str(message.get("address", "")).upper())
    elif ev == "reply":
        on_reply(message)
    elif ev == "services":
        on_services(message)
    elif ev == "value":
        on_value(message)
    elif ev == "rfcomm":
        on_rfcomm(message)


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
    send({"op": "hello"})
    send({"op": "rfcomm_sync", "ports": {str(port): {"address": p["address"], "channel": p["channel"]}
                                         for port, p in ports.items()}})
    if seekers:
        want_discovery()
    return True


def retry():
    return app is None and not connect()


def disconnect():
    global app
    if app is not None:
        app.close()
    app = None
    for invocation, _, on_error in waiting.values():
        if on_error:
            on_error()
        if invocation is not None:
            error(invocation, "Failed", "Virtola went away")
    waiting.clear()
    # Without Virtola there is no adapter, until it is back.
    on_adapter({"present": False})
    GLib.timeout_add_seconds(RETRY_SECONDS, retry)


def send(message):
    if app is None:
        return
    try:
        app.sendall((json.dumps(message) + "\n").encode())
    except OSError:
        disconnect()


def on_app(fd, condition):
    global buffered
    if app is None or fd != app.fileno():
        return False
    data = b""
    if condition & GLib.IO_IN:
        try:
            data = app.recv(65536)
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
        if isinstance(message, dict):
            on_event(message)
    return True


loop = GLib.MainLoop()
root = None


def main():
    global bus, root
    load()
    bus = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
    bus.register_object("/", I[OBJECT_MANAGER], get_managed_objects, None, None)
    root = Root()
    bus.signal_subscribe("org.freedesktop.DBus", "org.freedesktop.DBus", "NameOwnerChanged", "/org/freedesktop/DBus",
                         None, Gio.DBusSignalFlags.NONE,
                         lambda c, s, p, i, n, params: bus_gone(params[0]) if not params[2] else None)
    Gio.bus_own_name_on_connection(bus, NAME, Gio.BusNameOwnerFlags.NONE, None, lambda *a: loop.quit())
    if not connect():
        GLib.timeout_add_seconds(RETRY_SECONDS, retry)
    loop.run()


if __name__ == "__main__":
    main()
