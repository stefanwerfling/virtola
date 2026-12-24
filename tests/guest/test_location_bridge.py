"""location-bridge.py: GeoClue's interface, with the phone's location."""

import time
import unittest

from harness import Gio, GLib, ScriptTest, owner, settle, spin

NAME = "org.freedesktop.GeoClue2"
MANAGER = "/org/freedesktop/GeoClue2/Manager"
CLIENT = NAME + ".Client"


class Program:
    """A GeoClue client, as Firefox or the portal uses it."""

    def __init__(self, bus):
        self.connection = bus.connect()
        self.updates = []
        self.connection.signal_subscribe(None, CLIENT, "LocationUpdated", None, None, Gio.DBusSignalFlags.NONE,
                                         lambda c, s, p, i, signal, params: self.updates.append(params.unpack()[1]))

    def call(self, path, interface, method, args=None):
        result = []
        self.connection.call(NAME, path, interface, method, args, None, Gio.DBusCallFlags.NONE, 5000, None,
                             lambda c, r: result.append(r))
        spin(lambda: result)
        return self.connection.call_finish(result[0]).unpack()

    def get(self, path, interface, prop):
        return self.call(path, "org.freedesktop.DBus.Properties", "Get", GLib.Variant("(ss)", (interface, prop)))[0]

    def set(self, path, prop, value):
        self.call(path, "org.freedesktop.DBus.Properties", "Set", GLib.Variant("(ssv)", (CLIENT, prop, value)))

    def client(self, desktop_id="test", accuracy=8):
        path = self.call(MANAGER, NAME + ".Manager", "GetClient")[0]
        if desktop_id:
            self.set(path, "DesktopId", GLib.Variant("s", desktop_id))
        self.set(path, "RequestedAccuracyLevel", GLib.Variant("u", accuracy))
        return path

    def location(self, path):
        return {p: self.get(path, NAME + ".Location", p) for p in ("Latitude", "Longitude", "Accuracy", "Altitude")}


def fix(lat, lon, accuracy=10.0, **extra):
    return dict(lat=lat, lon=lon, accuracy=accuracy, time=time.time(), **extra)


class LocationBridge(ScriptTest):
    def setUp(self):
        super().setUp()
        self.virtola = self.app("location.sock")
        self.start("location-bridge.py",
                   env={"DBUS_SYSTEM_BUS_ADDRESS": self.bus.address, "VIRTOLA_LOCATION_SOCKET": self.virtola.path})
        watcher = self.bus.connect()
        spin(lambda: owner(watcher, NAME))
        self.program = Program(self.bus)

    def started(self, **kwargs):
        path = self.program.client(**kwargs)
        self.program.call(path, CLIENT, "Start")
        return path, self.virtola.wait("start")

    def test_asks_phone_only_when_started(self):
        self.program.client()
        settle(0.3)
        self.virtola.poll()
        self.assertIsNone(self.virtola.client)
        _, request = self.started(desktop_id="firefox", accuracy=4)
        self.assertEqual((request["accuracy"], request["apps"]), (4, ["firefox"]))

    def test_start_needs_a_desktop_id(self):
        path = self.program.client(desktop_id="")
        with self.assertRaises(GLib.Error) as error:
            self.program.call(path, CLIENT, "Start")
        self.assertIn("DesktopId", error.exception.message)

    def test_location_reaches_program(self):
        path, _ = self.started()
        self.virtola.send(fix(50.98, 11.03, 12.0, altitude=230.0))
        spin(lambda: self.program.updates)
        location = self.program.location(self.program.updates[-1])
        self.assertAlmostEqual(location["Latitude"], 50.98)
        self.assertAlmostEqual(location["Longitude"], 11.03)
        self.assertAlmostEqual(location["Accuracy"], 12.0)
        self.assertAlmostEqual(location["Altitude"], 230.0)
        self.assertEqual(self.program.get(path, CLIENT, "Location"), self.program.updates[-1])

    def test_unknown_altitude(self):
        self.started()
        self.virtola.send(fix(50.0, 11.0))
        spin(lambda: self.program.updates)
        self.assertLess(self.program.location(self.program.updates[-1])["Altitude"], -1e300)

    def test_distance_threshold(self):
        path = self.program.client()
        self.program.set(path, "DistanceThreshold", GLib.Variant("u", 1000))
        self.program.call(path, CLIENT, "Start")
        self.virtola.wait("start")
        self.virtola.send(fix(50.0, 11.0))
        spin(lambda: len(self.program.updates) == 1)
        self.virtola.send(fix(50.0001, 11.0))  # about 11 m
        settle(0.3)
        self.assertEqual(len(self.program.updates), 1)
        self.virtola.send(fix(50.02, 11.0))  # about 2.2 km
        spin(lambda: len(self.program.updates) == 2)

    def test_stop_ends_asking(self):
        path, _ = self.started()
        self.assertTrue(self.program.get(MANAGER, NAME + ".Manager", "InUse"))
        self.program.call(path, CLIENT, "Stop")
        spin(lambda: (self.virtola.poll(), self.virtola.closed)[1])
        self.assertFalse(self.program.get(MANAGER, NAME + ".Manager", "InUse"))

    def test_program_leaving_the_bus_ends_asking(self):
        self.started()
        self.program.connection.close_sync(None)
        spin(lambda: (self.virtola.poll(), self.virtola.closed)[1])

    def test_last_location_for_a_later_client(self):
        self.started()
        self.virtola.send(fix(50.5, 11.5))
        spin(lambda: self.program.updates)
        other = Program(self.bus)
        path = other.client(desktop_id="portal")
        other.call(path, CLIENT, "Start")
        spin(lambda: other.updates)
        self.assertAlmostEqual(other.location(other.updates[-1])["Latitude"], 50.5)

    def test_others_may_not_use_a_client(self):
        path = self.program.client()
        stranger = Program(self.bus)
        with self.assertRaises(GLib.Error):
            stranger.call(path, CLIENT, "Start")


if __name__ == "__main__":
    unittest.main()
