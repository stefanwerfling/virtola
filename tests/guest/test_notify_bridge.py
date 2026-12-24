"""notify-bridge.py: the desktop's notifications, served and passed on, on the phone."""

import unittest

from harness import Gio, GLib, ScriptTest, owner, settle, spin

NAME = "org.freedesktop.Notifications"
PATH = "/org/freedesktop/Notifications"

INTERFACE = Gio.DBusNodeInfo.new_for_xml("""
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
""").interfaces[0]


class FakeDesktop:
    """The desktop's own notification server (Cinnamon's), on its own connection."""

    def __init__(self, bus):
        self.connection = bus.connect()
        self.calls = []
        self.next_id = 100
        self.connection.register_object(PATH, INTERFACE, self.on_call, None, None)

    def request_name(self):
        """Asks for the name, waiting in line if it is taken (as Cinnamon does)."""
        return self.connection.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
                                         "RequestName", GLib.Variant("(su)", (NAME, 0)), None,
                                         Gio.DBusCallFlags.NONE, 1000, None).unpack()[0]

    def on_call(self, connection, sender, path, interface, method, params, invocation):
        self.calls.append((method, params))
        if method == "Notify":
            replaces = params.unpack()[1]
            nid = replaces or self.next_id
            if not replaces:
                self.next_id += 1
            invocation.return_value(GLib.Variant("(u)", (nid,)))
        elif method == "CloseNotification":
            invocation.return_value(None)
        elif method == "GetCapabilities":
            invocation.return_value(GLib.Variant("(as)", (["actions", "body", "sound"],)))
        elif method == "GetServerInformation":
            invocation.return_value(GLib.Variant("(ssss)", ("cinnamon", "GNOME", "6.4.10", "1.2")))

    def emit(self, signal, *args):
        types = "(uu)" if signal == "NotificationClosed" else "(us)"
        self.connection.emit_signal(None, PATH, NAME, signal, GLib.Variant(types, args))

    def call(self, method):
        return [p for m, p in self.calls if m == method]


class Program:
    """A program sending notifications and listening for their signals."""

    def __init__(self, bus):
        self.connection = bus.connect()
        self.signals = []
        self.connection.signal_subscribe(None, NAME, None, PATH, None, Gio.DBusSignalFlags.NONE,
                                         lambda c, s, p, i, signal, params: self.signals.append(
                                             (signal, params.unpack())))

    def call(self, method, args=None, reply=None):
        result = []
        self.connection.call(NAME, PATH, NAME, method, args, reply, Gio.DBusCallFlags.NONE, 5000, None,
                             lambda c, r: result.append(c.call_finish(r)))
        spin(lambda: result)
        return result[0].unpack()

    def notify(self, summary, actions=(), hints=None, replaces=0):
        hints = hints if hints is not None else {"urgency": GLib.Variant("y", 1)}
        return self.call("Notify", GLib.Variant("(susssasa{sv}i)", (
            "Mail", replaces, "", summary, "Body", list(actions), hints, -1)))[0]

    def wait(self, signal, args):
        spin(lambda: (signal, args) in self.signals)


class ServerMode(ScriptTest):
    """Started before the desktop: serves the name, passing everything on to the desktop."""

    def setUp(self):
        super().setUp()
        self.virtola = self.app("notify.sock")
        self.start("notify-bridge.py", "--foreground",
                   env={"DBUS_SESSION_BUS_ADDRESS": self.bus.address, "VIRTOLA_NOTIFY_SOCKET": self.virtola.path})
        watcher = self.bus.connect()
        spin(lambda: owner(watcher, NAME))
        self.desktop = FakeDesktop(self.bus)
        self.assertEqual(self.desktop.request_name(), 2)  # in line behind the script
        self.program = Program(self.bus)
        self.assertEqual(self.virtola.wait("hello")["mode"], "server")

    def test_notification_goes_to_phone_and_desktop(self):
        nid = self.program.notify("Hello", ["default", "Open", "reply", "Reply"])
        self.assertEqual(nid, 1)
        shown = self.virtola.wait("show")
        self.assertEqual((shown["id"], shown["summary"], shown["app"]), (1, "Hello", "Mail"))
        self.assertEqual(shown["actions"], [["reply", "Reply"]])
        self.assertTrue(shown["default"])
        spin(lambda: self.desktop.call("Notify"))
        passed = self.desktop.call("Notify")[0]
        # Passed on unchanged, hints with their types (urgency is a byte).
        self.assertEqual(passed.get_child_value(3).unpack(), "Hello")
        self.assertEqual(passed.get_child_value(6).lookup_value("urgency", None).get_type_string(), "y")

    def test_replacing_keeps_the_ids(self):
        nid = self.program.notify("One")
        spin(lambda: self.desktop.call("Notify"))
        again = self.program.notify("Two", replaces=nid)
        self.assertEqual(again, nid)
        spin(lambda: len(self.desktop.call("Notify")) == 2)
        # The desktop is asked to replace its own one.
        self.assertEqual(self.desktop.call("Notify")[1].unpack()[1], 100)

    def test_button_on_phone_reaches_program(self):
        nid = self.program.notify("Hello", ["reply", "Reply"])
        self.virtola.wait("show")
        spin(lambda: self.desktop.call("Notify"))
        self.virtola.send({"op": "action", "id": nid, "key": "reply"})
        self.program.wait("ActionInvoked", (nid, "reply"))
        # Not resident: closed on the desktop too, and reported as dismissed.
        spin(lambda: self.desktop.call("CloseNotification"))
        self.assertEqual(self.desktop.call("CloseNotification")[0].unpack(), (100,))
        self.desktop.emit("NotificationClosed", 100, 3)
        self.program.wait("NotificationClosed", (nid, 2))
        self.virtola.wait("close", id=nid)

    def test_resident_stays_after_button(self):
        nid = self.program.notify("Player", ["pause", "Pause"],
                                  {"urgency": GLib.Variant("y", 1), "resident": GLib.Variant("b", True)})
        self.virtola.wait("show")
        spin(lambda: self.desktop.call("Notify"))
        self.virtola.send({"op": "action", "id": nid, "key": "pause"})
        self.program.wait("ActionInvoked", (nid, "pause"))
        settle()
        self.assertEqual(self.desktop.call("CloseNotification"), [])

    def test_tap_on_phone_is_the_default_action(self):
        nid = self.program.notify("Hello", ["default", "Open"])
        self.virtola.wait("show")
        self.virtola.send({"op": "clicked", "id": nid})
        self.program.wait("ActionInvoked", (nid, "default"))

    def test_button_on_desktop_reaches_program_under_its_id(self):
        self.program.notify("First")
        second = self.program.notify("Second", ["later", "Later"])
        spin(lambda: len(self.desktop.call("Notify")) == 2)
        settle(0.1)  # the desktop's ids are known once its answers came
        self.desktop.emit("ActionInvoked", 101, "later")
        self.program.wait("ActionInvoked", (second, "later"))

    def test_closed_on_desktop_goes_from_phone(self):
        nid = self.program.notify("Hello")
        self.virtola.wait("show")
        spin(lambda: self.desktop.call("Notify"))
        settle(0.1)
        self.desktop.emit("NotificationClosed", 100, 1)
        self.program.wait("NotificationClosed", (nid, 1))
        self.virtola.wait("close", id=nid)

    def test_desktop_information_is_passed_on(self):
        self.assertEqual(self.program.call("GetServerInformation"), ("cinnamon", "GNOME", "6.4.10", "1.2"))
        caps = self.program.call("GetCapabilities")[0]
        self.assertIn("sound", caps)    # the desktop's
        self.assertIn("actions", caps)  # and the script's own

    def test_desktop_takes_over_when_script_ends(self):
        self.processes[0].terminate()
        self.processes[0].wait(5)
        watcher = self.bus.connect()
        spin(lambda: owner(watcher, NAME) == self.desktop.connection.get_unique_name())


class MirrorMode(ScriptTest):
    """Started after the desktop took the name: watches and mirrors."""

    def setUp(self):
        super().setUp()
        self.desktop = FakeDesktop(self.bus)
        self.assertEqual(self.desktop.request_name(), 1)
        self.virtola = self.app("notify.sock")
        self.start("notify-bridge.py", "--foreground",
                   env={"DBUS_SESSION_BUS_ADDRESS": self.bus.address, "VIRTOLA_NOTIFY_SOCKET": self.virtola.path})
        self.assertEqual(self.virtola.wait("hello")["mode"], "mirror")
        self.program = Program(self.bus)

    def test_mirrors_without_buttons(self):
        nid = self.program.notify("Hello", ["reply", "Reply"])
        self.assertEqual(nid, 100)  # the desktop's own id
        shown = self.virtola.wait("show")
        self.assertEqual((shown["id"], shown["summary"], shown["actions"]), (100, "Hello", []))

    def test_dismissed_on_phone_closes_on_desktop(self):
        nid = self.program.notify("Hello")
        self.virtola.wait("show")
        self.virtola.send({"op": "dismissed", "id": nid})
        spin(lambda: self.desktop.call("CloseNotification"))
        self.assertEqual(self.desktop.call("CloseNotification")[0].unpack(), (nid,))


if __name__ == "__main__":
    unittest.main()
