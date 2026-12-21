#!/usr/bin/python3
"""Virtola NetworkManager stand-in.

Provides a read-only org.freedesktop.NetworkManager on the system bus that
shows how the phone is connected (Wi-Fi, Ethernet, mobile), so the desktop's
network indicator works. Virtola writes the phone's state to STATE_FILE.
The real NetworkManager cannot run here: Android owns the interfaces.
"""

import os
import uuid

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

STATE_FILE = "/var/lib/virtola/network/state"
# How often to read the files: rarely when they are watched (catching a
# change a watch missed), often when they cannot be.
POLL_SECONDS = 3
WATCHED_POLL_SECONDS = 60
VERSION = (1, 52, 1)

NM = "/org/freedesktop/NetworkManager"
SETTINGS = NM + "/Settings"
AGENT_MANAGER = NM + "/AgentManager"

I_NM = "org.freedesktop.NetworkManager"
I_SETTINGS = I_NM + ".Settings"
I_CONNECTION = I_SETTINGS + ".Connection"
I_AGENT_MANAGER = I_NM + ".AgentManager"
I_DEVICE = I_NM + ".Device"
I_WIRELESS = I_DEVICE + ".Wireless"
I_WIRED = I_DEVICE + ".Wired"
I_MODEM = I_DEVICE + ".Modem"
I_GENERIC = I_DEVICE + ".Generic"
I_AP = I_NM + ".AccessPoint"
I_ACTIVE = I_NM + ".Connection.Active"

# Properties per interface: name -> D-Bus signature.
PROPS = {
    I_NM: {
        "Devices": "ao", "AllDevices": "ao", "Checkpoints": "ao",
        "NetworkingEnabled": "b", "WirelessEnabled": "b", "WirelessHardwareEnabled": "b",
        "WwanEnabled": "b", "WwanHardwareEnabled": "b", "WimaxEnabled": "b",
        "WimaxHardwareEnabled": "b", "RadioFlags": "u", "ActiveConnections": "ao",
        "PrimaryConnection": "o", "PrimaryConnectionType": "s", "Metered": "u",
        "ActivatingConnection": "o", "Startup": "b", "Version": "s", "VersionInfo": "au",
        "Capabilities": "au", "State": "u", "Connectivity": "u",
        "ConnectivityCheckAvailable": "b", "ConnectivityCheckEnabled": "b",
        "ConnectivityCheckUri": "s", "GlobalDnsConfiguration": "a{sv}",
    },
    I_SETTINGS: {"Connections": "ao", "Hostname": "s", "CanModify": "b", "VersionId": "t"},
    I_CONNECTION: {"Unsaved": "b", "Flags": "u", "Filename": "s", "VersionId": "t"},
    I_AGENT_MANAGER: {},
    I_DEVICE: {
        "Udi": "s", "Path": "s", "Interface": "s", "IpInterface": "s", "Driver": "s",
        "DriverVersion": "s", "FirmwareVersion": "s", "Capabilities": "u",
        "Ip4Address": "u", "State": "u", "StateReason": "(uu)", "ActiveConnection": "o",
        "Ip4Config": "o", "Dhcp4Config": "o", "Ip6Config": "o", "Dhcp6Config": "o",
        "Managed": "b", "Autoconnect": "b", "FirmwareMissing": "b", "NmPluginMissing": "b",
        "DeviceType": "u", "AvailableConnections": "ao", "PhysicalPortId": "s",
        "Mtu": "u", "Metered": "u", "LldpNeighbors": "aa{sv}", "Real": "b",
        "Ip4Connectivity": "u", "Ip6Connectivity": "u", "InterfaceFlags": "u",
        "HwAddress": "s", "Ports": "ao",
    },
    I_WIRELESS: {
        "HwAddress": "s", "PermHwAddress": "s", "Mode": "u", "Bitrate": "u",
        "AccessPoints": "ao", "ActiveAccessPoint": "o", "WirelessCapabilities": "u",
        "LastScan": "x",
    },
    I_WIRED: {"HwAddress": "s", "PermHwAddress": "s", "Speed": "u",
              "S390Subchannels": "as", "Carrier": "b"},
    I_MODEM: {"ModemCapabilities": "u", "CurrentCapabilities": "u", "DeviceId": "s",
              "OperatorCode": "s", "Apn": "s"},
    I_GENERIC: {"HwAddress": "s", "TypeDescription": "s"},
    I_AP: {
        "Flags": "u", "WpaFlags": "u", "RsnFlags": "u", "Ssid": "ay", "Frequency": "u",
        "HwAddress": "s", "Mode": "u", "MaxBitrate": "u", "Bandwidth": "u",
        "Strength": "y", "LastSeen": "i",
    },
    I_ACTIVE: {
        "Connection": "o", "SpecificObject": "o", "Id": "s", "Uuid": "s", "Type": "s",
        "Devices": "ao", "State": "u", "StateFlags": "u", "Default": "b",
        "Ip4Config": "o", "Dhcp4Config": "o", "Default6": "b", "Ip6Config": "o",
        "Dhcp6Config": "o", "Vpn": "b", "Controller": "o", "Master": "o",
    },
}

# Methods per interface: name -> (in signature, out signature).
METHODS = {
    I_NM: {
        "GetDevices": ("", "ao"), "GetAllDevices": ("", "ao"),
        "GetPermissions": ("", "a{ss}"), "state": ("", "u"),
        "CheckConnectivity": ("", "u"), "GetLogging": ("", "ss"),
        "ActivateConnection": ("ooo", "o"), "DeactivateConnection": ("o", ""),
        "AddAndActivateConnection": ("a{sa{sv}}oo", "oo"),
        "Enable": ("b", ""), "Sleep": ("b", ""), "Reload": ("u", ""),
    },
    I_SETTINGS: {
        "ListConnections": ("", "ao"), "GetConnectionByUuid": ("s", "o"),
        "AddConnection": ("a{sa{sv}}", "o"), "ReloadConnections": ("", "b"),
        "SaveHostname": ("s", ""),
    },
    I_CONNECTION: {
        "GetSettings": ("", "a{sa{sv}}"), "GetSecrets": ("s", "a{sa{sv}}"),
        "Update": ("a{sa{sv}}", ""), "Delete": ("", ""), "Save": ("", ""),
        "ClearSecrets": ("", ""),
    },
    I_AGENT_MANAGER: {
        "Register": ("s", ""), "RegisterWithCapabilities": ("su", ""), "Unregister": ("", ""),
    },
    I_DEVICE: {"Disconnect": ("", ""), "Delete": ("", "")},
    I_WIRELESS: {
        "GetAccessPoints": ("", "ao"), "GetAllAccessPoints": ("", "ao"),
        "RequestScan": ("a{sv}", ""),
    },
    I_WIRED: {}, I_MODEM: {}, I_GENERIC: {}, I_AP: {}, I_ACTIVE: {},
}

SIGNALS = {
    I_NM: {"CheckPermissions": "", "StateChanged": "u", "DeviceAdded": "o",
           "DeviceRemoved": "o"},
    I_SETTINGS: {"NewConnection": "o", "ConnectionRemoved": "o"},
    I_CONNECTION: {"Updated": "", "Removed": ""},
    I_DEVICE: {"StateChanged": "uuu"},
    I_WIRELESS: {"AccessPointAdded": "o", "AccessPointRemoved": "o"},
    I_ACTIVE: {"StateChanged": "uu"},
}

# NetworkManager enums.
NM_STATE_DISCONNECTED, NM_STATE_CONNECTED_GLOBAL = 20, 70
CONNECTIVITY_NONE, CONNECTIVITY_LIMITED, CONNECTIVITY_FULL = 1, 3, 4
METERED_YES, METERED_NO = 1, 2
DEVICE_ETHERNET, DEVICE_WIFI, DEVICE_MODEM, DEVICE_GENERIC = 1, 2, 8, 14
DEVICE_STATE_ACTIVATED = 100
ACTIVE_STATE_ACTIVATED = 2
MODEM_LTE = 8
WIFI_MODE_INFRA = 2
RADIO_WLAN, RADIO_WWAN = 1, 2

# Phone connection type -> (device type, device interface, connection type, name).
KINDS = {
    "wifi": (DEVICE_WIFI, I_WIRELESS, "802-11-wireless", "Wi-Fi"),
    "ethernet": (DEVICE_ETHERNET, I_WIRED, "802-3-ethernet", "Ethernet"),
    "cellular": (DEVICE_MODEM, I_MODEM, "gsm", "Mobile data"),
    "other": (DEVICE_GENERIC, I_GENERIC, "generic", "Network"),
}

READ_ONLY = "org.freedesktop.NetworkManager.PermissionDenied"
READ_ONLY_MESSAGE = "Virtola: the phone manages its network connections; change them in Android."


def interface_xml(name):
    parts = ['<interface name="%s">' % name]
    for method, (ins, outs) in METHODS.get(name, {}).items():
        args = "".join('<arg type="%s" direction="in"/>' % t for t in split_signature(ins))
        args += "".join('<arg type="%s" direction="out"/>' % t for t in split_signature(outs))
        parts.append('<method name="%s">%s</method>' % (method, args))
    for signal, sig in SIGNALS.get(name, {}).items():
        args = "".join('<arg type="%s"/>' % t for t in split_signature(sig))
        parts.append('<signal name="%s">%s</signal>' % (signal, args))
    for prop, sig in PROPS[name].items():
        parts.append('<property name="%s" type="%s" access="read"/>' % (prop, sig))
    parts.append("</interface>")
    return "".join(parts)


def split_signature(sig):
    """Splits a D-Bus signature into complete types."""
    types, i = [], 0
    while i < len(sig):
        j = i
        while sig[j] == "a":
            j += 1
        if sig[j] in "({":
            depth, k = 0, j
            while True:
                depth += sig[k] in "({"
                depth -= sig[k] in ")}"
                k += 1
                if depth == 0:
                    break
            j = k
        else:
            j += 1
        types.append(sig[i:j])
        i = j
    return types


NODE = Gio.DBusNodeInfo.new_for_xml(
    "<node>%s</node>" % "".join(interface_xml(name) for name in PROPS))
OBJECT_MANAGER = Gio.DBusNodeInfo.new_for_xml("""
<node><interface name="org.freedesktop.DBus.ObjectManager">
  <method name="GetManagedObjects">
    <arg type="a{oa{sa{sv}}}" direction="out"/>
  </method>
  <signal name="InterfacesAdded"><arg type="o"/><arg type="a{sa{sv}}"/></signal>
  <signal name="InterfacesRemoved"><arg type="o"/><arg type="as"/></signal>
</interface></node>""").interfaces[0]


def read_state():
    state = {"type": "none", "interface": "", "signal": "-1", "validated": "0", "metered": "0"}
    try:
        with open(STATE_FILE) as f:
            for line in f:
                key, _, value = line.strip().partition("=")
                if key:
                    state[key] = value
    except OSError:
        pass
    if state["type"] not in KINDS:
        state["type"] = "none"
    return state


def watch(folders, callback):
    """Calls callback shortly after a file in one of folders changes (Virtola
    replaces them by renaming). Each look at a file costs a stop in proot, so
    this beats reading them every few seconds. Returns the monitors, which
    must be kept."""
    monitors = []
    pending = []

    def fire():
        pending.clear()
        callback()
        return False

    def changed(*_):
        if not pending:
            pending.append(GLib.timeout_add(100, fire))

    for folder in folders:
        try:
            monitor = Gio.File.new_for_path(folder).monitor_directory(
                Gio.FileMonitorFlags.WATCH_MOVES, None)
        except GLib.Error:
            continue
        monitor.connect("changed", changed)
        monitors.append(monitor)
    return monitors


class Bridge:
    def __init__(self, connection):
        self.connection = connection
        # path -> {interface: {prop: python value}}
        self.objects = {}
        self.registrations = {}
        self.generation = 0
        self.state = None
        self.settings_of = {}
        connection.register_object("/org/freedesktop", OBJECT_MANAGER,
                                   self.on_object_manager, None, None)
        self.refresh()
        self.monitors = watch([os.path.dirname(STATE_FILE)], self.refresh)
        seconds = WATCHED_POLL_SECONDS if self.monitors else POLL_SECONDS
        GLib.timeout_add_seconds(seconds, self.poll)

    # --- Model -------------------------------------------------------------

    def build(self, state):
        """All objects for the phone's state: path -> {interface: props}."""
        kind = KINDS.get(state["type"])
        connected = kind is not None
        validated = state["validated"] == "1"
        metered = METERED_YES if state["metered"] == "1" else METERED_NO
        signal = int(state["signal"]) if state["signal"].lstrip("-").isdigit() else -1
        objects, settings_of = {}, {}

        devices, actives, connections = [], [], []
        primary, primary_type = "/", ""
        if connected:
            # New paths whenever the connection changes, so clients see a
            # clean remove and add rather than an object changing its type.
            g = self.generation
            device_type, device_iface, conn_type, name = kind
            device = "%s/Devices/%d" % (NM, g)
            active = "%s/ActiveConnection/%d" % (NM, g)
            setting = "%s/%d" % (SETTINGS, g)
            ap = "%s/AccessPoint/%d" % (NM, g)
            ifname = state["interface"] or state["type"]
            conn_uuid = str(uuid.uuid5(uuid.NAMESPACE_URL, "virtola:" + state["type"]))
            devices, actives, connections = [device], [active], [setting]
            primary, primary_type = active, conn_type

            device_props = {
                "Udi": "/virtola/" + ifname, "Path": "", "Interface": ifname,
                "IpInterface": ifname, "Driver": "android", "DriverVersion": "",
                "FirmwareVersion": "", "Capabilities": 0, "Ip4Address": 0,
                "State": DEVICE_STATE_ACTIVATED, "StateReason": (DEVICE_STATE_ACTIVATED, 0),
                "ActiveConnection": active, "Ip4Config": "/", "Dhcp4Config": "/",
                "Ip6Config": "/", "Dhcp6Config": "/", "Managed": True, "Autoconnect": True,
                "FirmwareMissing": False, "NmPluginMissing": False, "DeviceType": device_type,
                "AvailableConnections": [setting], "PhysicalPortId": "", "Mtu": 1500,
                "Metered": metered, "LldpNeighbors": [], "Real": True,
                "Ip4Connectivity": CONNECTIVITY_FULL if validated else CONNECTIVITY_LIMITED,
                "Ip6Connectivity": CONNECTIVITY_NONE, "InterfaceFlags": 0x10001,
                "HwAddress": "", "Ports": [],
            }
            specific = {
                I_WIRELESS: {
                    "HwAddress": "", "PermHwAddress": "", "Mode": WIFI_MODE_INFRA,
                    "Bitrate": 0, "AccessPoints": [ap], "ActiveAccessPoint": ap,
                    "WirelessCapabilities": 0, "LastScan": -1,
                },
                I_WIRED: {"HwAddress": "", "PermHwAddress": "", "Speed": 0,
                          "S390Subchannels": [], "Carrier": True},
                I_MODEM: {"ModemCapabilities": MODEM_LTE, "CurrentCapabilities": MODEM_LTE,
                          "DeviceId": "", "OperatorCode": "", "Apn": ""},
                I_GENERIC: {"HwAddress": "", "TypeDescription": "android"},
            }[device_iface]
            objects[device] = {I_DEVICE: device_props, device_iface: specific}

            ssid = name.encode()
            if device_iface == I_WIRELESS:
                objects[ap] = {I_AP: {
                    "Flags": 1, "WpaFlags": 0, "RsnFlags": 0x188, "Ssid": list(ssid),
                    "Frequency": 0, "HwAddress": "", "Mode": WIFI_MODE_INFRA,
                    "MaxBitrate": 0, "Bandwidth": 0,
                    "Strength": max(0, min(100, signal)) if signal >= 0 else 100,
                    "LastSeen": -1,
                }}

            objects[setting] = {I_CONNECTION: {
                "Unsaved": False, "Flags": 0, "Filename": "", "VersionId": 0}}
            section = {"802-11-wireless": {"ssid": GLib.Variant("ay", ssid),
                                           "mode": GLib.Variant("s", "infrastructure")},
                       "802-3-ethernet": {}, "gsm": {}, "generic": {}}[conn_type]
            settings_of[setting] = {
                "connection": {
                    "id": GLib.Variant("s", name),
                    "uuid": GLib.Variant("s", conn_uuid),
                    "type": GLib.Variant("s", conn_type),
                    "interface-name": GLib.Variant("s", ifname),
                    "autoconnect": GLib.Variant("b", True),
                },
                conn_type: section,
                "ipv4": {"method": GLib.Variant("s", "auto")},
                "ipv6": {"method": GLib.Variant("s", "auto")},
            }

            objects[active] = {I_ACTIVE: {
                "Connection": setting,
                "SpecificObject": ap if device_iface == I_WIRELESS else "/",
                "Id": name, "Uuid": conn_uuid, "Type": conn_type, "Devices": [device],
                "State": ACTIVE_STATE_ACTIVATED, "StateFlags": 0, "Default": True,
                "Ip4Config": "/", "Dhcp4Config": "/", "Default6": False,
                "Ip6Config": "/", "Dhcp6Config": "/", "Vpn": False,
                "Controller": "/", "Master": "/",
            }}

        major, minor, micro = VERSION
        objects[NM] = {I_NM: {
            "Devices": devices, "AllDevices": devices, "Checkpoints": [],
            "NetworkingEnabled": True, "WirelessEnabled": True,
            "WirelessHardwareEnabled": True, "WwanEnabled": True,
            "WwanHardwareEnabled": True, "WimaxEnabled": False,
            "WimaxHardwareEnabled": False, "RadioFlags": RADIO_WLAN | RADIO_WWAN,
            "ActiveConnections": actives, "PrimaryConnection": primary,
            "PrimaryConnectionType": primary_type, "Metered": metered if connected else 0,
            "ActivatingConnection": "/", "Startup": False,
            "Version": "%d.%d.%d" % VERSION,
            "VersionInfo": [(major << 16) | (minor << 8) | micro],
            "Capabilities": [],
            "State": NM_STATE_CONNECTED_GLOBAL if connected else NM_STATE_DISCONNECTED,
            "Connectivity": (CONNECTIVITY_FULL if validated else CONNECTIVITY_LIMITED)
            if connected else CONNECTIVITY_NONE,
            "ConnectivityCheckAvailable": False, "ConnectivityCheckEnabled": False,
            "ConnectivityCheckUri": "", "GlobalDnsConfiguration": {},
        }}
        objects[SETTINGS] = {I_SETTINGS: {
            "Connections": connections, "Hostname": GLib.get_host_name(),
            "CanModify": False, "VersionId": 0}}
        objects[AGENT_MANAGER] = {I_AGENT_MANAGER: {}}
        return objects, settings_of

    # --- Publishing --------------------------------------------------------

    @staticmethod
    def variants(iface, props):
        return {k: GLib.Variant(PROPS[iface][k], v) for k, v in props.items()}

    def register(self, path, objects):
        ids = []
        for iface in objects[path]:
            ids.append(self.connection.register_object(
                path, NODE.lookup_interface(iface), self.on_call, self.on_property, None))
        self.registrations[path] = ids

    def refresh(self):
        state = read_state()
        key = (state["type"], state["interface"])
        if self.state is not None and key != (self.state["type"], self.state["interface"]):
            self.generation += 1
        self.state = state
        new, settings_of = self.build(state)
        old = self.objects
        added = [p for p in new if p not in old]
        removed = [p for p in old if p not in new]

        # Publish new objects before anything refers to them.
        self.settings_of.update(settings_of)
        for path in added:
            self.objects[path] = new[path]
            self.register(path, new)
            self.emit("/org/freedesktop", "org.freedesktop.DBus.ObjectManager",
                      "InterfacesAdded", "(oa{sa{sv}})",
                      (path, {i: self.variants(i, p) for i, p in new[path].items()}))
            if path.startswith(NM + "/Devices/"):
                self.emit(NM, I_NM, "DeviceAdded", "(o)", (path,))
            if path.startswith(NM + "/AccessPoint/"):
                for device in new[NM][I_NM]["Devices"]:
                    self.emit(device, I_WIRELESS, "AccessPointAdded", "(o)", (path,))
            if path.startswith(SETTINGS + "/"):
                self.emit(SETTINGS, I_SETTINGS, "NewConnection", "(o)", (path,))

        for path in new:
            if path in added:
                continue
            for iface, props in new[path].items():
                before = old[path].get(iface, {})
                changed = {k: v for k, v in props.items() if before.get(k) != v}
                if changed:
                    old[path][iface] = props
                    self.emit(path, "org.freedesktop.DBus.Properties", "PropertiesChanged",
                              "(sa{sv}as)", (iface, self.variants(iface, changed), []))
                    if path == NM and "State" in changed:
                        self.emit(NM, I_NM, "StateChanged", "(u)", (props["State"],))

        for path in removed:
            if path.startswith(NM + "/Devices/"):
                self.emit(NM, I_NM, "DeviceRemoved", "(o)", (path,))
            if path.startswith(SETTINGS + "/"):
                self.emit(path, I_CONNECTION, "Removed", "()", ())
                self.emit(SETTINGS, I_SETTINGS, "ConnectionRemoved", "(o)", (path,))
                self.settings_of.pop(path, None)
            ifaces = list(old[path])
            for reg in self.registrations.pop(path, []):
                self.connection.unregister_object(reg)
            del self.objects[path]
            self.emit("/org/freedesktop", "org.freedesktop.DBus.ObjectManager",
                      "InterfacesRemoved", "(oas)", (path, ifaces))

    def emit(self, path, iface, name, sig, args):
        self.connection.emit_signal(None, path, iface, name, GLib.Variant(sig, args))

    def poll(self):
        self.refresh()
        return True

    # --- D-Bus handlers ----------------------------------------------------

    def on_object_manager(self, connection, sender, path, iface, method, params, invocation):
        managed = {p: {i: self.variants(i, props) for i, props in ifaces.items()}
                   for p, ifaces in self.objects.items()}
        invocation.return_value(GLib.Variant("(a{oa{sa{sv}}})", (managed,)))

    def on_property(self, connection, sender, path, iface, name):
        value = self.objects.get(path, {}).get(iface, {}).get(name)
        return None if value is None else GLib.Variant(PROPS[iface][name], value)

    def on_call(self, connection, sender, path, iface, method, params, invocation):
        nm = self.objects[NM][I_NM]
        if method in ("GetDevices", "GetAllDevices"):
            invocation.return_value(GLib.Variant("(ao)", (nm["Devices"],)))
        elif method == "GetPermissions":
            invocation.return_value(GLib.Variant("(a{ss})", ({},)))
        elif method in ("state",):
            invocation.return_value(GLib.Variant("(u)", (nm["State"],)))
        elif method == "CheckConnectivity":
            invocation.return_value(GLib.Variant("(u)", (nm["Connectivity"],)))
        elif method == "GetLogging":
            invocation.return_value(GLib.Variant("(ss)", ("INFO", "")))
        elif method == "ListConnections":
            invocation.return_value(GLib.Variant(
                "(ao)", (self.objects[SETTINGS][I_SETTINGS]["Connections"],)))
        elif method == "GetSettings" and path in self.settings_of:
            invocation.return_value(GLib.Variant("(a{sa{sv}})", (self.settings_of[path],)))
        elif method == "GetSecrets":
            invocation.return_value(GLib.Variant("(a{sa{sv}})", ({},)))
        elif method in ("GetAccessPoints", "GetAllAccessPoints"):
            aps = self.objects.get(path, {}).get(I_WIRELESS, {}).get("AccessPoints", [])
            invocation.return_value(GLib.Variant("(ao)", (aps,)))
        elif method in ("RequestScan", "Register", "RegisterWithCapabilities",
                        "Unregister", "ClearSecrets"):
            invocation.return_value(None)
        else:
            invocation.return_dbus_error(READ_ONLY, READ_ONLY_MESSAGE)


def main():
    loop = GLib.MainLoop()
    bridges = []
    Gio.bus_own_name(
        Gio.BusType.SYSTEM, "org.freedesktop.NetworkManager", Gio.BusNameOwnerFlags.NONE,
        lambda connection, name: bridges.append(Bridge(connection)), None,
        lambda *a: loop.quit(),
    )
    loop.run()


if __name__ == "__main__":
    main()
