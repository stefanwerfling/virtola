#!/usr/bin/python3
"""Virtola UPower bridge.

Provides the org.freedesktop.UPower D-Bus service on the system bus with
the phone's battery, which Virtola writes to /sys/class/power_supply in
the kernel's sysfs format. The real upowerd cannot run here: it needs
udev and a readable /sys, which Android does not allow.
"""

import os

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

SUPPLY = "/sys/class/power_supply"
# How often to read the files: rarely when they are watched (catching a
# change a watch missed), often when they cannot be.
POLL_SECONDS = 5
WATCHED_POLL_SECONDS = 60
PATH = "/org/freedesktop/UPower"
BATTERY = PATH + "/devices/battery_battery"
AC = PATH + "/devices/line_power_ac"
DISPLAY = PATH + "/devices/DisplayDevice"

XML = """
<node>
  <interface name="org.freedesktop.UPower">
    <method name="EnumerateDevices"><arg name="devices" type="ao" direction="out"/></method>
    <method name="GetDisplayDevice"><arg name="device" type="o" direction="out"/></method>
    <method name="GetCriticalAction"><arg name="action" type="s" direction="out"/></method>
    <signal name="DeviceAdded"><arg name="device" type="o"/></signal>
    <signal name="DeviceRemoved"><arg name="device" type="o"/></signal>
    <property name="DaemonVersion" type="s" access="read"/>
    <property name="OnBattery" type="b" access="read"/>
    <property name="LidIsClosed" type="b" access="read"/>
    <property name="LidIsPresent" type="b" access="read"/>
  </interface>
  <interface name="org.freedesktop.UPower.Device">
    <method name="Refresh"/>
    <method name="GetHistory">
      <arg name="type" type="s" direction="in"/>
      <arg name="timespan" type="u" direction="in"/>
      <arg name="resolution" type="u" direction="in"/>
      <arg name="data" type="a(udu)" direction="out"/>
    </method>
    <method name="GetStatistics">
      <arg name="type" type="s" direction="in"/>
      <arg name="data" type="a(dd)" direction="out"/>
    </method>
    <property name="NativePath" type="s" access="read"/>
    <property name="Vendor" type="s" access="read"/>
    <property name="Model" type="s" access="read"/>
    <property name="Serial" type="s" access="read"/>
    <property name="UpdateTime" type="t" access="read"/>
    <property name="Type" type="u" access="read"/>
    <property name="PowerSupply" type="b" access="read"/>
    <property name="HasHistory" type="b" access="read"/>
    <property name="HasStatistics" type="b" access="read"/>
    <property name="Online" type="b" access="read"/>
    <property name="Energy" type="d" access="read"/>
    <property name="EnergyEmpty" type="d" access="read"/>
    <property name="EnergyFull" type="d" access="read"/>
    <property name="EnergyFullDesign" type="d" access="read"/>
    <property name="EnergyRate" type="d" access="read"/>
    <property name="Voltage" type="d" access="read"/>
    <property name="TimeToEmpty" type="x" access="read"/>
    <property name="TimeToFull" type="x" access="read"/>
    <property name="Percentage" type="d" access="read"/>
    <property name="Temperature" type="d" access="read"/>
    <property name="IsPresent" type="b" access="read"/>
    <property name="State" type="u" access="read"/>
    <property name="IsRechargeable" type="b" access="read"/>
    <property name="Capacity" type="d" access="read"/>
    <property name="Technology" type="u" access="read"/>
    <property name="WarningLevel" type="u" access="read"/>
    <property name="BatteryLevel" type="u" access="read"/>
    <property name="IconName" type="s" access="read"/>
  </interface>
</node>
"""

# UPower enums.
TYPE_LINE_POWER, TYPE_BATTERY = 1, 2
STATE_UNKNOWN, STATE_CHARGING, STATE_DISCHARGING = 0, 1, 2
STATE_FULL, STATE_PENDING_CHARGE = 4, 5
WARNING_NONE, WARNING_LOW, WARNING_CRITICAL = 1, 3, 4
TECH_LITHIUM_ION = 1

STATES = {
    "Charging": STATE_CHARGING,
    "Discharging": STATE_DISCHARGING,
    "Full": STATE_FULL,
    "Not charging": STATE_PENDING_CHARGE,
}


def read(device, attribute, default=""):
    try:
        with open(os.path.join(SUPPLY, device, attribute)) as f:
            return f.read().strip()
    except OSError:
        return default


def number(text, default=0.0):
    try:
        return float(text)
    except ValueError:
        return default


def icon_name(percentage, state):
    if state == STATE_FULL:
        return "battery-level-100-charged-symbolic"
    level = int(round(percentage / 10.0)) * 10
    charging = "-charging" if state == STATE_CHARGING else ""
    return "battery-level-%d%s-symbolic" % (level, charging)


def battery_state():
    percentage = max(0.0, min(100.0, number(read("battery", "capacity"), 0)))
    state = STATES.get(read("battery", "status"), STATE_UNKNOWN)
    if percentage <= 5:
        warning = WARNING_CRITICAL
    elif percentage <= 10 and state == STATE_DISCHARGING:
        warning = WARNING_LOW
    else:
        warning = WARNING_NONE
    now = GLib.get_real_time() // 1000000
    return {
        "NativePath": GLib.Variant("s", "battery"),
        "Vendor": GLib.Variant("s", ""),
        "Model": GLib.Variant("s", "Phone battery"),
        "Serial": GLib.Variant("s", ""),
        "UpdateTime": GLib.Variant("t", now),
        "Type": GLib.Variant("u", TYPE_BATTERY),
        "PowerSupply": GLib.Variant("b", True),
        "HasHistory": GLib.Variant("b", False),
        "HasStatistics": GLib.Variant("b", False),
        "Online": GLib.Variant("b", False),
        "Energy": GLib.Variant("d", 0.0),
        "EnergyEmpty": GLib.Variant("d", 0.0),
        "EnergyFull": GLib.Variant("d", 0.0),
        "EnergyFullDesign": GLib.Variant("d", 0.0),
        "EnergyRate": GLib.Variant("d", 0.0),
        "Voltage": GLib.Variant("d", number(read("battery", "voltage_now")) / 1e6),
        "TimeToEmpty": GLib.Variant("x", 0),
        "TimeToFull": GLib.Variant("x", 0),
        "Percentage": GLib.Variant("d", percentage),
        "Temperature": GLib.Variant("d", number(read("battery", "temp")) / 10.0),
        "IsPresent": GLib.Variant("b", read("battery", "present", "1") == "1"),
        "State": GLib.Variant("u", state),
        "IsRechargeable": GLib.Variant("b", True),
        "Capacity": GLib.Variant("d", 100.0),
        "Technology": GLib.Variant("u", TECH_LITHIUM_ION),
        "WarningLevel": GLib.Variant("u", warning),
        "BatteryLevel": GLib.Variant("u", 1),
        "IconName": GLib.Variant("s", icon_name(percentage, state)),
    }


def ac_state():
    online = read("ac", "online", "0") == "1"
    props = dict(battery_state())
    props.update({
        "NativePath": GLib.Variant("s", "ac"),
        "Model": GLib.Variant("s", "Charger"),
        "Type": GLib.Variant("u", TYPE_LINE_POWER),
        "Online": GLib.Variant("b", online),
        "Percentage": GLib.Variant("d", 0.0),
        "State": GLib.Variant("u", STATE_UNKNOWN),
        "IsRechargeable": GLib.Variant("b", False),
        "Technology": GLib.Variant("u", 0),
        "WarningLevel": GLib.Variant("u", WARNING_NONE),
        "IconName": GLib.Variant("s", "ac-adapter-symbolic"),
    })
    return props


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
        self.node = Gio.DBusNodeInfo.new_for_xml(XML)
        self.devices = {}
        self.refresh(emit=False)
        manager = self.node.lookup_interface("org.freedesktop.UPower")
        device = self.node.lookup_interface("org.freedesktop.UPower.Device")
        connection.register_object(PATH, manager, self.on_call, self.on_property, None)
        for path in (BATTERY, AC, DISPLAY):
            connection.register_object(path, device, self.on_call, self.on_property, None)
        self.monitors = watch([os.path.join(SUPPLY, d) for d in ("battery", "ac")], self.refresh)
        seconds = WATCHED_POLL_SECONDS if self.monitors else POLL_SECONDS
        GLib.timeout_add_seconds(seconds, self.poll)

    def manager_props(self):
        on_battery = read("ac", "online", "0") != "1"
        return {
            "DaemonVersion": GLib.Variant("s", "1.90.9-virtola"),
            "OnBattery": GLib.Variant("b", on_battery),
            "LidIsClosed": GLib.Variant("b", False),
            "LidIsPresent": GLib.Variant("b", False),
        }

    def refresh(self, emit=True):
        battery = battery_state()
        new = {
            PATH: self.manager_props(),
            BATTERY: battery,
            AC: ac_state(),
            DISPLAY: battery,
        }
        for path, props in new.items():
            old = self.devices.get(path, {})
            changed = {
                k: v for k, v in props.items()
                if k != "UpdateTime" and (k not in old or old[k] != v)
            }
            self.devices[path] = props
            if emit and changed:
                if path != PATH:
                    changed["UpdateTime"] = props["UpdateTime"]
                iface = "org.freedesktop.UPower" if path == PATH else "org.freedesktop.UPower.Device"
                self.connection.emit_signal(
                    None, path, "org.freedesktop.DBus.Properties", "PropertiesChanged",
                    GLib.Variant("(sa{sv}as)", (iface, changed, [])),
                )

    def poll(self):
        self.refresh()
        return True

    def on_property(self, connection, sender, path, interface, name):
        return self.devices.get(path, {}).get(name)

    def on_call(self, connection, sender, path, interface, method, params, invocation):
        if method == "EnumerateDevices":
            invocation.return_value(GLib.Variant("(ao)", ([BATTERY, AC],)))
        elif method == "GetDisplayDevice":
            invocation.return_value(GLib.Variant("(o)", (DISPLAY,)))
        elif method == "GetCriticalAction":
            # Android handles a flat battery itself.
            invocation.return_value(GLib.Variant("(s)", ("Ignore",)))
        elif method == "Refresh":
            self.refresh()
            invocation.return_value(None)
        elif method == "GetHistory":
            invocation.return_value(GLib.Variant("(a(udu))", ([],)))
        elif method == "GetStatistics":
            invocation.return_value(GLib.Variant("(a(dd))", ([],)))
        else:
            invocation.return_dbus_error(
                "org.freedesktop.DBus.Error.UnknownMethod", method)


def main():
    loop = GLib.MainLoop()
    bridge = []

    def on_bus(connection, name):
        bridge.append(Bridge(connection))

    Gio.bus_own_name(
        Gio.BusType.SYSTEM, "org.freedesktop.UPower",
        Gio.BusNameOwnerFlags.NONE, on_bus, None, lambda *a: loop.quit(),
    )
    loop.run()


if __name__ == "__main__":
    main()
