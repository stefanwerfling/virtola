"""bluetooth-bridge.py: BlueZ's interface, with the phone's Bluetooth."""

import json
import os
import subprocess
import sys
import unittest

from harness import ROOT, Gio, GLib, ScriptTest, owner, settle, spin

NAME = "org.bluez"
ADAPTER = "/org/bluez/hci0"
HEADSET = "AA:BB:CC:DD:EE:01"
HEADSET_PATH = ADAPTER + "/dev_AA_BB_CC_DD_EE_01"
SENSOR = "C0:FF:EE:00:00:02"
SENSOR_PATH = ADAPTER + "/dev_C0_FF_EE_00_00_02"

RFCOMM = os.path.join(ROOT, "android/app/src/main/assets/guest/usr/local/bin/rfcomm")

PHONE = {"ev": "adapter", "present": True, "powered": True, "name": "Galaxy S23",
         "address": "02:00:00:00:00:00", "discovering": False, "discoverable": False, "allowed": True}


class Program:
    """A BlueZ client, as Blueman or bluetoothctl uses it."""

    def __init__(self, bus):
        self.connection = bus.connect()
        self.added, self.removed, self.changes = [], [], []
        self.connection.signal_subscribe(
            NAME, "org.freedesktop.DBus.ObjectManager", None, "/", None, Gio.DBusSignalFlags.NONE,
            lambda c, s, p, i, signal, params: (self.added if signal == "InterfacesAdded" else self.removed)
            .append(params.unpack()[0]))
        self.connection.signal_subscribe(
            NAME, "org.freedesktop.DBus.Properties", "PropertiesChanged", None, None, Gio.DBusSignalFlags.NONE,
            lambda c, s, path, i, signal, params: self.changes.append((path, params.unpack()[1])))

    def call(self, path, interface, method, args=None, reply=None):
        result = []
        self.connection.call(NAME, path, interface, method, args, None, Gio.DBusCallFlags.NONE, 10000, None,
                             lambda c, r: result.append(r))
        spin(lambda: result, 10)
        return self.connection.call_finish(result[0]).unpack()

    def call_later(self, path, interface, method, args=None):
        """Starts a call; the returned function waits for its answer."""
        result = []
        self.connection.call(NAME, path, interface, method, args, None, Gio.DBusCallFlags.NONE, 10000, None,
                             lambda c, r: result.append(r))

        def finish():
            spin(lambda: result, 10)
            return self.connection.call_finish(result[0]).unpack()
        return finish

    def objects(self):
        return self.call("/", "org.freedesktop.DBus.ObjectManager", "GetManagedObjects")[0]

    def get(self, path, interface, prop):
        return self.call(path, "org.freedesktop.DBus.Properties", "Get", GLib.Variant("(ss)", (interface, prop)))[0]

    def set(self, path, interface, prop, value):
        self.call(path, "org.freedesktop.DBus.Properties", "Set", GLib.Variant("(ssv)", (interface, prop, value)))


class BluetoothBridge(ScriptTest):
    def setUp(self):
        super().setUp()
        self.state = os.path.join(self.tmp.name, "bluetooth.json")
        self.virtola = self.app("bluetooth.sock")
        self.launch()
        self.program = Program(self.bus)

    def launch(self):
        self.script = self.start("bluetooth-bridge.py", env={
            "DBUS_SYSTEM_BUS_ADDRESS": self.bus.address, "VIRTOLA_BLUETOOTH_SOCKET": self.virtola.path,
            "VIRTOLA_BLUETOOTH_STATE": self.state, "VIRTOLA_BLUETOOTH_TEMPORARY": "1",
            "VIRTOLA_BLUETOOTH_RETRY": "1"})
        watcher = self.bus.connect()
        spin(lambda: owner(watcher, NAME))
        self.virtola.wait("hello")

    def phone(self, **changes):
        self.virtola.send(dict(PHONE, **changes))

    def with_adapter(self):
        self.phone()
        spin(lambda: ADAPTER in self.program.objects())

    def headset(self, **changes):
        device = {"ev": "device", "address": HEADSET, "name": "Headset", "class": 0x240404, "type": "classic",
                  "bonded": True, "connected": False, "uuids": ["0000110b-0000-1000-8000-00805f9b34fb"]}
        device.update(changes)
        self.virtola.send(device)

    def found_headset(self):
        """An unpaired headset, found by a search."""
        self.program.call(ADAPTER, "org.bluez.Adapter1", "StartDiscovery")
        self.virtola.wait("discovery", on=True)
        self.headset(bonded=False)
        spin(lambda: HEADSET_PATH in self.program.objects())

    def reply(self, request, **fields):
        self.virtola.send(dict({"ev": "reply", "id": request["id"]}, **fields))

    def test_no_adapter_until_the_phone_says(self):
        objects = self.program.objects()
        self.assertIn("/org/bluez", objects)
        self.assertIn("org.bluez.AgentManager1", objects["/org/bluez"])
        self.assertNotIn(ADAPTER, objects)
        self.with_adapter()
        adapter = self.program.objects()[ADAPTER]["org.bluez.Adapter1"]
        self.assertEqual((adapter["Name"], adapter["Alias"], adapter["Powered"]), ("Galaxy S23", "Galaxy S23", True))
        self.assertIn(ADAPTER, self.program.added)

    def test_phone_without_bluetooth(self):
        self.phone(present=False)
        settle(0.3)
        self.assertNotIn(ADAPTER, self.program.objects())

    def test_paired_device(self):
        self.with_adapter()
        self.headset()
        spin(lambda: HEADSET_PATH in self.program.objects())
        device = self.program.objects()[HEADSET_PATH]["org.bluez.Device1"]
        self.assertEqual(device["Address"], HEADSET)
        self.assertEqual(device["Alias"], "Headset")
        self.assertEqual(device["Icon"], "audio-headset")
        self.assertTrue(device["Paired"])
        self.assertFalse(device["Connected"])
        self.assertEqual(device["Adapter"], ADAPTER)
        self.assertNotIn("RSSI", device)
        # Changes come as PropertiesChanged.
        self.headset(connected=True)
        spin(lambda: (HEADSET_PATH, {"Connected": True, "ServicesResolved": True}) in self.program.changes)

    def test_discovery_while_anyone_wants_it(self):
        self.with_adapter()
        self.program.call(ADAPTER, "org.bluez.Adapter1", "StartDiscovery")
        self.virtola.wait("discovery", on=True)
        other = Program(self.bus)
        other.call(ADAPTER, "org.bluez.Adapter1", "StartDiscovery")
        with self.assertRaises(GLib.Error) as twice:
            other.call(ADAPTER, "org.bluez.Adapter1", "StartDiscovery")
        self.assertIn("InProgress", twice.exception.message)
        self.program.call(ADAPTER, "org.bluez.Adapter1", "StopDiscovery")
        self.assertTrue(self.virtola.wait("discovery")["on"])
        # A program that leaves the bus stops its discovery.
        other.connection.close_sync(None)
        self.virtola.wait("discovery", on=False)

    def test_found_devices_go_after_discovery(self):
        self.with_adapter()
        self.program.call(ADAPTER, "org.bluez.Adapter1", "StartDiscovery")
        self.virtola.send({"ev": "device", "address": SENSOR, "name": "Sensor", "type": "le", "bonded": False,
                           "rssi": -70, "appearance": 0x03c2})
        self.headset()
        spin(lambda: SENSOR_PATH in self.program.objects())
        sensor = self.program.objects()[SENSOR_PATH]["org.bluez.Device1"]
        self.assertEqual((sensor["RSSI"], sensor["Icon"], sensor["Paired"]), (-70, "input-mouse", False))
        settle(1.5)
        self.assertIn(SENSOR_PATH, self.program.objects())
        self.program.call(ADAPTER, "org.bluez.Adapter1", "StopDiscovery")
        spin(lambda: SENSOR_PATH in self.program.removed, 4)
        self.assertIn(HEADSET_PATH, self.program.objects())

    def test_discovery_needs_power(self):
        self.phone(powered=False)
        spin(lambda: ADAPTER in self.program.objects())
        with self.assertRaises(GLib.Error) as error:
            self.program.call(ADAPTER, "org.bluez.Adapter1", "StartDiscovery")
        self.assertIn("NotReady", error.exception.message)

    def test_pair(self):
        self.with_adapter()
        self.found_headset()
        done = self.program.call_later(HEADSET_PATH, "org.bluez.Device1", "Pair")
        request = self.virtola.wait("pair", address=HEADSET)
        # Pairing twice at once is refused.
        with self.assertRaises(GLib.Error) as twice:
            self.program.call(HEADSET_PATH, "org.bluez.Device1", "Pair")
        self.assertIn("InProgress", twice.exception.message)
        self.headset(bonded=True)
        self.reply(request)
        done()
        self.assertTrue(self.program.get(HEADSET_PATH, "org.bluez.Device1", "Paired"))
        with self.assertRaises(GLib.Error) as again:
            self.program.call(HEADSET_PATH, "org.bluez.Device1", "Pair")
        self.assertIn("AlreadyExists", again.exception.message)

    def test_pairing_refused_on_the_phone(self):
        self.with_adapter()
        self.found_headset()
        done = self.program.call_later(HEADSET_PATH, "org.bluez.Device1", "Pair")
        self.reply(self.virtola.wait("pair"), error="org.bluez.Error.AuthenticationFailed",
                   message="Authentication Failed")
        with self.assertRaises(GLib.Error) as error:
            done()
        self.assertIn("org.bluez.Error.AuthenticationFailed", error.exception.message)
        # It may be tried again.
        self.program.call_later(HEADSET_PATH, "org.bluez.Device1", "Pair")
        self.virtola.wait("pair")

    def test_connect_answers_as_the_phone_does(self):
        self.with_adapter()
        self.headset()
        spin(lambda: HEADSET_PATH in self.program.objects())
        done = self.program.call_later(HEADSET_PATH, "org.bluez.Device1", "Connect")
        self.reply(self.virtola.wait("connect", address=HEADSET), error="org.bluez.Error.NotSupported",
                   message="Connect it in the phone's Bluetooth settings")
        with self.assertRaises(GLib.Error) as error:
            done()
        self.assertIn("phone's Bluetooth settings", error.exception.message)

    def test_remove_paired_device(self):
        self.with_adapter()
        self.headset()
        spin(lambda: HEADSET_PATH in self.program.objects())
        self.program.set(HEADSET_PATH, "org.bluez.Device1", "Trusted", GLib.Variant("b", True))
        done = self.program.call_later(ADAPTER, "org.bluez.Adapter1", "RemoveDevice",
                                       GLib.Variant("(o)", (HEADSET_PATH,)))
        self.reply(self.virtola.wait("remove", address=HEADSET))
        done()
        self.assertIn(HEADSET_PATH, self.program.removed)
        self.assertNotIn(HEADSET_PATH, self.program.objects())
        with open(self.state) as f:
            self.assertNotIn(HEADSET, json.load(f)["devices"])
        # The phone's word that it is no longer paired does not bring it back.
        self.headset(bonded=False)
        settle(0.3)
        self.assertNotIn(HEADSET_PATH, self.program.objects())

    def test_machine_settings_are_kept(self):
        self.with_adapter()
        self.headset()
        spin(lambda: HEADSET_PATH in self.program.objects())
        self.program.set(HEADSET_PATH, "org.bluez.Device1", "Trusted", GLib.Variant("b", True))
        self.program.set(HEADSET_PATH, "org.bluez.Device1", "Alias", GLib.Variant("s", "My headset"))
        self.program.set(ADAPTER, "org.bluez.Adapter1", "Alias", GLib.Variant("s", "Mint on the phone"))
        # Restarted (as D-Bus does when it is asked again).
        self.script.terminate()
        self.script.wait(5)
        self.virtola.close()
        self.virtola = self.app("bluetooth2.sock")
        self.launch()
        self.with_adapter()
        self.headset()
        spin(lambda: HEADSET_PATH in self.program.objects())
        device = self.program.objects()[HEADSET_PATH]["org.bluez.Device1"]
        self.assertEqual((device["Trusted"], device["Alias"]), (True, "My headset"))
        self.assertEqual(self.program.get(ADAPTER, "org.bluez.Adapter1", "Alias"), "Mint on the phone")

    def test_blocked_device_is_not_paired(self):
        self.with_adapter()
        self.found_headset()
        self.program.set(HEADSET_PATH, "org.bluez.Device1", "Blocked", GLib.Variant("b", True))
        with self.assertRaises(GLib.Error):
            self.program.call(HEADSET_PATH, "org.bluez.Device1", "Pair")

    def test_power_and_visibility_are_asked_of_the_phone(self):
        self.with_adapter()
        self.program.set(ADAPTER, "org.bluez.Adapter1", "Discoverable", GLib.Variant("b", True))
        request = self.virtola.wait("discoverable", on=True)
        self.assertEqual(request["seconds"], 180)
        # It changes once the phone says so.
        self.assertFalse(self.program.get(ADAPTER, "org.bluez.Adapter1", "Discoverable"))
        self.phone(discoverable=True)
        spin(lambda: (ADAPTER, {"Discoverable": True}) in self.program.changes)
        self.program.set(ADAPTER, "org.bluez.Adapter1", "Powered", GLib.Variant("b", False))
        self.virtola.wait("power", on=False)

    def test_agents_and_profiles(self):
        manager = "/org/bluez"
        self.program.call(manager, "org.bluez.AgentManager1", "RegisterAgent",
                          GLib.Variant("(os)", ("/blueman/agent", "KeyboardDisplay")))
        self.program.call(manager, "org.bluez.AgentManager1", "RequestDefaultAgent",
                          GLib.Variant("(o)", ("/blueman/agent",)))
        with self.assertRaises(GLib.Error):
            self.program.call(manager, "org.bluez.AgentManager1", "RegisterAgent",
                              GLib.Variant("(os)", ("/blueman/agent", "KeyboardDisplay")))
        uuid = "00001105-0000-1000-8000-00805f9b34fb"
        self.program.call(manager, "org.bluez.ProfileManager1", "RegisterProfile",
                          GLib.Variant("(osa{sv})", ("/org/bluez/obex/opp", uuid, {})))
        self.program.call(manager, "org.bluez.ProfileManager1", "UnregisterProfile",
                          GLib.Variant("(o)", ("/org/bluez/obex/opp",)))
        with self.assertRaises(GLib.Error):
            self.program.call(manager, "org.bluez.ProfileManager1", "UnregisterProfile",
                              GLib.Variant("(o)", ("/org/bluez/obex/opp",)))

    def test_pulseaudio_may_register_endpoints(self):
        self.with_adapter()
        self.program.call(ADAPTER, "org.bluez.Media1", "RegisterEndpoint",
                          GLib.Variant("(oa{sv})", ("/MediaEndpoint/A2DPSink/sbc", {})))
        self.program.call(ADAPTER, "org.bluez.Media1", "UnregisterEndpoint",
                          GLib.Variant("(o)", ("/MediaEndpoint/A2DPSink/sbc",)))

    def test_virtola_going_away(self):
        self.with_adapter()
        self.found_headset()
        done = self.program.call_later(HEADSET_PATH, "org.bluez.Device1", "Pair")
        self.virtola.wait("pair")
        self.virtola.client.close()
        self.virtola.client = None
        # The waiting call fails, and the adapter goes until Virtola is back.
        with self.assertRaises(GLib.Error):
            done()
        spin(lambda: ADAPTER in self.program.removed)
        self.assertNotIn(ADAPTER, self.program.objects())
        self.virtola.wait("hello")
        self.with_adapter()

    def test_bad_lines_are_ignored(self):
        self.virtola.client.sendall(b"not json\n[1]\n{\"ev\": \"device\", \"address\": \"short\"}\n")
        self.with_adapter()
        self.assertEqual(len([p for p in self.program.objects() if p.startswith(ADAPTER + "/")]), 0)
        self.assertIsNone(self.script.poll())

    # --- Bluetooth LE ------------------------------------------------------

    def sensor(self, **changes):
        device = {"ev": "device", "address": SENSOR, "name": "Thermometer", "type": "le", "bonded": True,
                  "connected": False}
        device.update(changes)
        self.virtola.send(device)
        spin(lambda: SENSOR_PATH in self.program.objects())

    def connected_sensor(self):
        """The sensor, connected over GATT: one service, one characteristic with its notify descriptor."""
        self.with_adapter()
        self.sensor()
        done = self.program.call_later(SENSOR_PATH, "org.bluez.Device1", "Connect")
        request = self.virtola.wait("connect", address=SENSOR)
        self.virtola.send({"ev": "services", "address": SENSOR, "mtu": 247, "services": [
            {"handle": 1, "uuid": "0000181A-0000-1000-8000-00805F9B34FB", "primary": True, "characteristics": [
                {"handle": 2, "uuid": "00002a6e-0000-1000-8000-00805f9b34fb", "properties": 0x12,
                 "descriptors": [{"handle": 3, "uuid": "00002902-0000-1000-8000-00805f9b34fb"}]},
                {"handle": 4, "uuid": "0000ffe1-0000-1000-8000-00805f9b34fb", "properties": 0x04}]}]})
        self.reply(request)
        done()

    def test_gatt_services_after_connect(self):
        self.connected_sensor()
        objects = self.program.objects()
        service = objects[SENSOR_PATH + "/service0001"]["org.bluez.GattService1"]
        self.assertEqual((service["UUID"], service["Primary"], service["Device"]),
                         ("0000181a-0000-1000-8000-00805f9b34fb", True, SENSOR_PATH))
        char = objects[SENSOR_PATH + "/service0001/char0002"]["org.bluez.GattCharacteristic1"]
        self.assertEqual((char["Flags"], char["MTU"], char["Notifying"]), (["read", "notify"], 247, False))
        self.assertIn(SENSOR_PATH + "/service0001/char0002/desc0003", objects)
        device = objects[SENSOR_PATH]["org.bluez.Device1"]
        self.assertTrue(device["Connected"] and device["ServicesResolved"])
        # Disconnected: the services go.
        self.virtola.send({"ev": "services", "address": SENSOR, "services": None})
        spin(lambda: SENSOR_PATH + "/service0001" in self.program.removed)
        self.assertFalse(self.program.get(SENSOR_PATH, "org.bluez.Device1", "ServicesResolved"))
        self.assertNotIn(SENSOR_PATH + "/service0001/char0002", self.program.objects())

    def test_gatt_read_and_write(self):
        self.connected_sensor()
        char = SENSOR_PATH + "/service0001/char0002"
        done = self.program.call_later(char, "org.bluez.GattCharacteristic1", "ReadValue",
                                       GLib.Variant("(a{sv})", ({},)))
        self.reply(self.virtola.wait("gatt_read", address=SENSOR, handle=2), value="d209")
        self.assertEqual(bytes(done()[0]), b"\xd2\x09")
        self.assertEqual(bytes(self.program.get(char, "org.bluez.GattCharacteristic1", "Value")), b"\xd2\x09")
        # Written with a response, or without one where that is all it takes.
        done = self.program.call_later(char + "/desc0003", "org.bluez.GattDescriptor1", "WriteValue",
                                       GLib.Variant("(aya{sv})", (b"\x01\x00", {})))
        self.reply(self.virtola.wait("gatt_write", handle=3, value="0100", type="request"))
        done()
        done = self.program.call_later(SENSOR_PATH + "/service0001/char0004", "org.bluez.GattCharacteristic1",
                                       "WriteValue", GLib.Variant("(aya{sv})", (b"go", {})))
        self.reply(self.virtola.wait("gatt_write", handle=4, value="676f", type="command"))
        done()
        # The device's errors are the program's.
        done = self.program.call_later(char, "org.bluez.GattCharacteristic1", "ReadValue",
                                       GLib.Variant("(a{sv})", ({},)))
        self.reply(self.virtola.wait("gatt_read"), error="org.bluez.Error.NotPermitted", message="Read not permitted")
        with self.assertRaises(GLib.Error) as error:
            done()
        self.assertIn("NotPermitted", error.exception.message)

    def test_gatt_notifications(self):
        self.connected_sensor()
        char = SENSOR_PATH + "/service0001/char0002"
        done = self.program.call_later(char, "org.bluez.GattCharacteristic1", "StartNotify")
        self.reply(self.virtola.wait("gatt_notify", handle=2, on=True))
        done()
        self.assertTrue(self.program.get(char, "org.bluez.GattCharacteristic1", "Notifying"))
        # The same value twice is two notifications.
        for _ in range(2):
            self.virtola.send({"ev": "value", "address": SENSOR, "handle": 2, "value": "e803"})
        spin(lambda: self.program.changes.count((char, {"Value": [0xe8, 0x03]})) == 2)
        # A second program shares them; they stop when the last one goes.
        other = Program(self.bus)
        other.call(char, "org.bluez.GattCharacteristic1", "StartNotify")
        self.program.call(char, "org.bluez.GattCharacteristic1", "StopNotify")
        settle(0.2)
        self.virtola.poll()
        self.assertFalse([m for m in self.virtola.messages if m.get("op") == "gatt_notify"])
        other.connection.close_sync(None)
        self.virtola.wait("gatt_notify", handle=2, on=False)
        self.assertFalse(self.program.get(char, "org.bluez.GattCharacteristic1", "Notifying"))
        # Not for a characteristic that does not notify.
        with self.assertRaises(GLib.Error):
            self.program.call(SENSOR_PATH + "/service0001/char0004", "org.bluez.GattCharacteristic1", "StartNotify")

    def test_gatt_after_disconnect(self):
        self.connected_sensor()
        char = SENSOR_PATH + "/service0001/char0002"
        done = self.program.call_later(char, "org.bluez.GattCharacteristic1", "ReadValue",
                                       GLib.Variant("(a{sv})", ({},)))
        read = self.virtola.wait("gatt_read")
        done_disconnect = self.program.call_later(SENSOR_PATH, "org.bluez.Device1", "Disconnect")
        request = self.virtola.wait("disconnect", address=SENSOR)
        self.virtola.send({"ev": "services", "address": SENSOR, "services": None})
        self.reply(read, error="org.bluez.Error.NotConnected", message="Not Connected")
        self.reply(request)
        done_disconnect()
        with self.assertRaises(GLib.Error):
            done()
        self.assertIn(char, self.program.removed)
        # What was its characteristic is no longer there to read.
        with self.assertRaises(GLib.Error):
            self.program.call(char, "org.bluez.GattCharacteristic1", "ReadValue", GLib.Variant("(a{sv})", ({},)))

    def test_advertising_data(self):
        self.with_adapter()
        self.program.call(ADAPTER, "org.bluez.Adapter1", "StartDiscovery")
        self.virtola.send({"ev": "device", "address": SENSOR, "type": "le", "bonded": False, "rssi": -60,
                           "tx_power": -8, "manufacturer": {"117": "0102"},
                           "service_data": {"0000feaa-0000-1000-8000-00805f9b34fb": "10"},
                           "uuids": ["0000feaa-0000-1000-8000-00805f9b34fb"]})
        spin(lambda: SENSOR_PATH in self.program.objects())
        device = self.program.objects()[SENSOR_PATH]["org.bluez.Device1"]
        self.assertEqual(device["TxPower"], -8)
        self.assertEqual(bytes(device["ManufacturerData"][117]), b"\x01\x02")
        self.assertEqual(bytes(device["ServiceData"]["0000feaa-0000-1000-8000-00805f9b34fb"]), b"\x10")
        self.assertEqual(device["Alias"], "C0-FF-EE-00-00-02")

    # --- Serial ports ------------------------------------------------------

    def rfcomm_call(self, method, args=None):
        return self.program.call("/org/bluez", "app.virtola.Rfcomm1", method, args)

    def test_serial_port_binding(self):
        self.with_adapter()
        done = self.program.call_later("/org/bluez", "app.virtola.Rfcomm1", "Bind",
                                       GLib.Variant("(usy)", (0, HEADSET.lower(), 1)))
        self.reply(self.virtola.wait("rfcomm_bind", port=0, address=HEADSET, channel=1))
        done()
        self.assertEqual(self.rfcomm_call("List")[0], [(0, HEADSET, 1, "idle")])
        with self.assertRaises(GLib.Error) as twice:
            self.rfcomm_call("Bind", GLib.Variant("(usy)", (0, HEADSET, 1)))
        self.assertIn("AlreadyExists", twice.exception.message)
        # Virtola tells how the connection goes.
        self.virtola.send({"ev": "rfcomm", "port": 0, "state": "connected"})
        spin(lambda: self.rfcomm_call("List")[0] == [(0, HEADSET, 1, "connected")])
        done = self.program.call_later("/org/bluez", "app.virtola.Rfcomm1", "Release", GLib.Variant("(u)", (0,)))
        self.reply(self.virtola.wait("rfcomm_release", port=0))
        done()
        self.assertEqual(self.rfcomm_call("List")[0], [])
        with self.assertRaises(GLib.Error):
            self.rfcomm_call("Release", GLib.Variant("(u)", (0,)))

    def test_serial_port_the_phone_refuses(self):
        self.with_adapter()
        done = self.program.call_later("/org/bluez", "app.virtola.Rfcomm1", "Bind",
                                       GLib.Variant("(usy)", (5, HEADSET, 0)))
        self.reply(self.virtola.wait("rfcomm_bind", port=5), error="org.bluez.Error.DoesNotExist",
                   message="No such port")
        with self.assertRaises(GLib.Error):
            done()
        self.assertEqual(self.rfcomm_call("List")[0], [])

    def test_serial_ports_are_bound_again_after_virtola_comes_back(self):
        self.with_adapter()
        self.assertEqual(self.virtola.wait("rfcomm_sync")["ports"], {})
        done = self.program.call_later("/org/bluez", "app.virtola.Rfcomm1", "Bind",
                                       GLib.Variant("(usy)", (1, HEADSET, 0)))
        self.reply(self.virtola.wait("rfcomm_bind"))
        done()
        self.virtola.client.close()
        self.virtola.client = None
        self.virtola.wait("hello")
        self.assertEqual(self.virtola.wait("rfcomm_sync")["ports"], {"1": {"address": HEADSET, "channel": 0}})

    def rfcomm(self, *args):
        """Runs the machine's rfcomm command; returns the process (running)."""
        devices = os.path.join(self.tmp.name, "dev")
        os.makedirs(devices, exist_ok=True)
        for n in (0, 1):
            open(os.path.join(devices, "rfcomm%d" % n), "a").close()
        p = subprocess.Popen([sys.executable, RFCOMM, *args], text=True, stdout=subprocess.PIPE,
                             stderr=subprocess.PIPE, env=dict(os.environ, DBUS_SYSTEM_BUS_ADDRESS=self.bus.address,
                                                              VIRTOLA_RFCOMM_DEV=devices,
                                                              VIRTOLA_RFCOMM_TIMEOUT="3"))
        self.addCleanup(lambda: (p.poll() is None and p.kill(), p.wait(), p.stdout.close(), p.stderr.close()))
        return p

    def finish(self, p):
        spin(lambda: p.poll() is not None, 10)
        return p.returncode, p.stdout.read(), p.stderr.read()

    def test_rfcomm_command(self):
        self.with_adapter()
        p = self.rfcomm("bind", "/dev/rfcomm0", HEADSET.lower())
        self.reply(self.virtola.wait("rfcomm_bind", port=0, address=HEADSET, channel=0))
        self.assertEqual(self.finish(p)[0], 0)
        p = self.rfcomm()
        self.assertEqual(self.finish(p), (0, "rfcomm0: %s channel spp clean\n" % HEADSET, ""))
        p = self.rfcomm("bind", "rfcomm0", HEADSET)
        code, _, error = self.finish(p)
        self.assertEqual((code, error), (1, "rfcomm: Address already in use\n"))
        p = self.rfcomm("bind", "7", HEADSET)
        self.assertIn("No such device", self.finish(p)[2])
        p = self.rfcomm("release", "all")
        self.reply(self.virtola.wait("rfcomm_release", port=0))
        self.assertEqual(self.finish(p)[0], 0)

    def test_rfcomm_connect(self):
        self.with_adapter()
        p = self.rfcomm("connect", "1", HEADSET, "3")
        self.reply(self.virtola.wait("rfcomm_bind", port=1, channel=3))
        self.virtola.send({"ev": "rfcomm", "port": 1, "state": "connecting"})
        settle(0.5)
        self.virtola.send({"ev": "rfcomm", "port": 1, "state": "connected"})
        spin(lambda: self.rfcomm_call("List")[0] == [(1, HEADSET, 3, "connected")])
        settle(0.5)
        self.assertIsNone(p.poll())
        # The device hangs up: it ends, and the port is released.
        self.virtola.send({"ev": "rfcomm", "port": 1, "state": "failed"})
        self.reply(self.virtola.wait("rfcomm_release", port=1))
        code, out, _ = self.finish(p)
        self.assertEqual(code, 0)
        self.assertEqual(out, "Connected /dev/rfcomm1 to %s on channel 3\nPress CTRL-C for hangup\nDisconnected\n"
                         % HEADSET)

    def test_rfcomm_connect_refused(self):
        self.with_adapter()
        p = self.rfcomm("connect", "0", HEADSET)
        self.reply(self.virtola.wait("rfcomm_bind", port=0))
        self.virtola.send({"ev": "rfcomm", "port": 0, "state": "failed"})
        self.reply(self.virtola.wait("rfcomm_release", port=0))
        code, _, error = self.finish(p)
        self.assertEqual((code, error), (1, "rfcomm: Can't connect RFCOMM socket: Connection refused\n"))


if __name__ == "__main__":
    unittest.main()
