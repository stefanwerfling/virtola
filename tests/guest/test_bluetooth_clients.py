"""bluetooth-bridge.py with real BlueZ clients: bluetoothctl, Blueman's library and PulseAudio.

The simulated tests (test_bluetooth_bridge.py) check BlueZ's interface as
documented; these check that the programs Mint runs get along with it,
including what the phone cannot do (connecting classic profiles), which
they must show as an error the user understands, not hang or crash.

Each part runs when its program is installed (CI installs all; set
VIRTOLA_REQUIRE_CLIENTS=1 to fail instead of skipping). Blueman's library
may also come from VIRTOLA_BLUEMAN_PATH (a dist-packages folder).
"""

import os
import shutil
import subprocess
import sys
import tempfile
import time
import unittest

from harness import Gio, GLib, ScriptTest, owner, spin
from test_obex_bridge import Device as ObjectPushService

NAME = "org.bluez"
ADAPTER = "/org/bluez/hci0"
HEADSET = "AA:BB:CC:DD:EE:01"
HEADSET_PATH = ADAPTER + "/dev_AA_BB_CC_DD_EE_01"
SENSOR = "C0:FF:EE:00:00:02"
SENSOR_PATH = ADAPTER + "/dev_C0_FF_EE_00_00_02"
A2DP_SINK = "0000110b-0000-1000-8000-00805f9b34fb"
PHONE = {"ev": "adapter", "present": True, "powered": True, "name": "Galaxy S23",
         "address": "02:00:00:00:00:00", "discovering": False, "discoverable": False, "allowed": True}
HEADSET_EVENT = {"ev": "device", "address": HEADSET, "name": "Headset", "class": 0x240404, "type": "classic",
                 "bonded": True, "connected": False, "uuids": [A2DP_SINK]}
REQUIRED = os.environ.get("VIRTOLA_REQUIRE_CLIENTS") == "1"


def need(program):
    """Skips (or fails, in CI) without program."""
    path = shutil.which(program)
    if path is None:
        if REQUIRED:
            raise AssertionError("%s is not installed" % program)
        raise unittest.SkipTest("%s is not installed" % program)
    return path


class Clients(ScriptTest):
    def setUp(self):
        super().setUp()
        self.virtola = self.app("bluetooth.sock")
        self.start("bluetooth-bridge.py", env={
            "DBUS_SYSTEM_BUS_ADDRESS": self.bus.address, "VIRTOLA_BLUETOOTH_SOCKET": self.virtola.path,
            "VIRTOLA_BLUETOOTH_STATE": os.path.join(self.tmp.name, "bluetooth.json"),
            "VIRTOLA_BLUETOOTH_TEMPORARY": "1", "VIRTOLA_BLUETOOTH_RETRY": "1"})
        watcher = self.bus.connect()
        spin(lambda: owner(watcher, NAME))
        self.virtola.wait("hello")
        self.virtola.send(PHONE)
        self.virtola.send(HEADSET_EVENT)
        spin(lambda: HEADSET_PATH in self.objects(watcher))
        self.env = dict(os.environ, DBUS_SYSTEM_BUS_ADDRESS=self.bus.address, LC_ALL="C", NO_COLOR="1")

    def objects(self, connection):
        return connection.call_sync(NAME, "/", "org.freedesktop.DBus.ObjectManager", "GetManagedObjects", None, None,
                                    Gio.DBusCallFlags.NONE, 2000, None).unpack()[0]

    def reply(self, request, **fields):
        self.virtola.send(dict({"ev": "reply", "id": request["id"]}, **fields))

    # --- bluetoothctl ----------------------------------------------------------

    def bluetoothctl(self, *args, serve=None, timeout=15):
        """Runs bluetoothctl; serve() answers for the phone meanwhile. Returns its output."""
        # Line buffered: BlueZ 5.72's bluetoothctl (Ubuntu 24.04, the CI) may
        # crash on its way out, after the command has finished (bt_shell_cleanup
        # frees the inputs queue, then the D-Bus client's disconnect handler
        # uses it; fixed by 5.79, Debian 13 has 5.82). Its output, all still in
        # stdio's buffer for a pipe, would be lost with it.
        p = subprocess.Popen(["stdbuf", "-oL", need("bluetoothctl"), *args], env=self.env, stdout=subprocess.PIPE,
                             stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
        try:
            if serve:
                serve()
            spin(lambda: p.poll() is not None, timeout)
            out = p.stdout.read().decode(errors="replace")
        finally:
            if p.poll() is None:
                p.kill()
                p.wait()
            p.stdout.close()
        # Without colours and prompts, as a user reads it.
        for noise in ("\x1b[0;94m", "\x1b[0;92m", "\x1b[0;93m", "\x1b[0;91m", "\x1b[0m", "\x1b[K", "\r",
                      "\x01", "\x02"):
            out = out.replace(noise, "")
        return out

    def test_bluetoothctl_sees_the_phone(self):
        out = self.bluetoothctl("show")
        self.assertIn("Controller 02:00:00:00:00:00", out)
        self.assertIn("Name: Galaxy S23", out)
        self.assertIn("Powered: yes", out)
        out = self.bluetoothctl("info", HEADSET)
        self.assertIn("Name: Headset", out)
        self.assertIn("Icon: audio-headset", out)
        self.assertIn("Paired: yes", out)
        self.assertIn("Audio Sink", out)

    def test_bluetoothctl_connect_is_refused_understandably(self):
        def serve():
            self.reply(self.virtola.wait("connect", address=HEADSET), error="org.bluez.Error.NotSupported",
                       message="Connect it in the phone's Bluetooth settings")
        out = self.bluetoothctl("connect", HEADSET, serve=serve)
        self.assertIn("Failed to connect", out)
        self.assertIn("Connect it in the phone's Bluetooth settings", out)

    def test_bluetoothctl_scans_and_pairs(self):
        def serve():
            self.virtola.wait("discovery", on=True)
            self.virtola.send(dict(HEADSET_EVENT, address=SENSOR, name="Sensor", type="le", bonded=False,
                                   rssi=-60, uuids=[]))
        out = self.bluetoothctl("--timeout", "2", "scan", "on", serve=serve)
        self.assertIn("Discovery started", out)
        self.assertIn("[NEW] Device %s Sensor" % SENSOR, out)

        def pair():
            request = self.virtola.wait("pair", address=HEADSET.replace("01", "03"))
            self.virtola.send(dict(HEADSET_EVENT, address=HEADSET.replace("01", "03"), bonded=True))
            self.reply(request)
        # A device found just now (the search keeps it while it runs).
        self.virtola.send(dict(HEADSET_EVENT, address=HEADSET.replace("01", "03"), bonded=False, connected=True))
        out = self.bluetoothctl("pair", HEADSET.replace("01", "03"), serve=pair)
        self.assertIn("Pairing successful", out)

    def test_bluetoothctl_reads_gatt(self):
        self.virtola.send(dict(HEADSET_EVENT, address=SENSOR, name="Sensor", type="le", uuids=[]))

        def serve():
            request = self.virtola.wait("connect", address=SENSOR)
            self.virtola.send({"ev": "services", "address": SENSOR, "mtu": 247, "services": [
                {"handle": 1, "uuid": "0000180f-0000-1000-8000-00805f9b34fb", "primary": True,
                 "characteristics": [{"handle": 2, "uuid": "00002a19-0000-1000-8000-00805f9b34fb",
                                      "properties": 0x12, "descriptors": []}]}]})
            self.reply(request)
        out = self.bluetoothctl("connect", SENSOR, serve=serve)
        self.assertIn("Connection successful", out)
        out = self.bluetoothctl("gatt.list-attributes", SENSOR)
        self.assertIn(SENSOR_PATH + "/service0001", out)
        self.assertIn("Battery Level", out)

    # --- Blueman ---------------------------------------------------------------

    def blueman(self, code):
        """Runs Python code with Blueman's library on the test bus; returns its output."""
        path = os.environ.get("VIRTOLA_BLUEMAN_PATH")
        env = dict(self.env, PYTHONPATH=path) if path else self.env
        check = subprocess.run([sys.executable, "-c", "import blueman.bluez.Manager"], env=env,
                               capture_output=True)
        if check.returncode != 0:
            if REQUIRED:
                raise AssertionError("Blueman's library is not installed")
            raise unittest.SkipTest("Blueman's library is not installed")
        script = os.path.join(self.tmp.name, "blueman-client.py")
        with open(script, "w") as f:
            f.write(code)
        p = subprocess.Popen([sys.executable, script], env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        return p

    def finish(self, p, timeout=15):
        try:
            spin(lambda: p.poll() is not None, timeout)
            return p.stdout.read().decode(errors="replace")
        finally:
            if p.poll() is None:
                p.kill()
                p.wait()
            p.stdout.close()

    def test_blueman_lists_and_connects(self):
        p = self.blueman("""
from gi.repository import GLib
from blueman.bluez.Manager import Manager
from blueman.bluez.Device import Device
from blueman.bluez.errors import BluezDBusException
manager = Manager()
adapter = manager.get_adapter()
print("adapter", adapter["Name"], adapter["Powered"])
for device in manager.get_devices(adapter.get_object_path()):
    print("device", device["Alias"], device["Icon"], device["Paired"])
loop = GLib.MainLoop()
def done(*args):
    print("connected")
    loop.quit()
def failed(error):
    print("error", type(error).__name__, error.reason if hasattr(error, "reason") else error)
    loop.quit()
Device(obj_path="%s").connect(reply_handler=done, error_handler=failed)
loop.run()
""" % HEADSET_PATH)
        self.reply(self.virtola.wait("connect", address=HEADSET), error="org.bluez.Error.NotSupported",
                   message="Connect it in the phone's Bluetooth settings")
        out = self.finish(p)
        self.assertIn("adapter Galaxy S23 True", out)
        self.assertIn("device Headset audio-headset True", out)
        self.assertIn("error", out)
        self.assertIn("Connect it in the phone's Bluetooth settings", out)
        self.assertNotIn("Traceback", out)

    def test_blueman_sends_a_file(self):
        """blueman-sendto's way, with obex-bridge.py standing in for obexd."""
        obex_app = self.app("obex.sock")
        self.start("obex-bridge.py", env={"DBUS_SESSION_BUS_ADDRESS": self.bus.address,
                                          "VIRTOLA_BLUETOOTH_SOCKET": obex_app.path, "VIRTOLA_OBEX_TIMEOUT": "5"})
        watcher = self.bus.connect()
        spin(lambda: owner(watcher, "org.bluez.obex"))
        source = os.path.join(self.tmp.name, "notes.txt")
        with open(source, "w") as f:
            f.write("Hello from the machine\n" * 200)
        self.env["DBUS_SESSION_BUS_ADDRESS"] = self.bus.address
        p = self.blueman("""
from gi.repository import GLib
from blueman.bluez.obex.Manager import Manager
from blueman.bluez.obex.Client import Client
from blueman.bluez.obex.ObjectPush import ObjectPush
from blueman.bluez.obex.Transfer import Transfer
loop = GLib.MainLoop()
manager = Manager()
client = Client()
keep = []
def started(push, transfer_path, filename):
    print("started", filename)
    transfer = Transfer(obj_path=transfer_path)
    keep.append(transfer)
    transfer.connect("completed", lambda t: (print("completed"), loop.quit()))
    transfer.connect("error", lambda t: (print("transfer error"), loop.quit()))
def session_added(manager, path):
    push = ObjectPush(obj_path=path)
    keep.append(push)
    push.connect("transfer-started", started)
    push.send_file("%s")
manager.connect_signal("session-added", session_added)
client.connect("session-failed", lambda c, e: (print("session failed", e), loop.quit()))
client.create_session("%s", "00:00:00:00:00:00")
GLib.timeout_add_seconds(10, loop.quit)
loop.run()
""" % (source, HEADSET))
        obex_app.wait("stream", address=HEADSET)
        obex_app.client.sendall(b'{"ok": true}\n')
        device = ObjectPushService(obex_app)
        device.accept_connect()
        headers, body = device.receive_file()
        out = self.finish(p)
        self.assertEqual(body, b"Hello from the machine\n" * 200)
        self.assertIn("started %s" % source, out)
        self.assertIn("completed", out)
        self.assertNotIn("Traceback", out)

    # --- PulseAudio ------------------------------------------------------------

    def test_pulseaudio_bluetooth_modules_get_along(self):
        pulseaudio = need("pulseaudio")
        calls = []
        monitor = self.bus.connect()
        monitor.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus.Monitoring",
                          "BecomeMonitor", GLib.Variant("(asu)", (["type='method_call',destination='org.bluez'"], 0)),
                          None, Gio.DBusCallFlags.NONE, 2000, None)

        def seen(connection, message, incoming):
            if message.get_message_type() == Gio.DBusMessageType.METHOD_CALL:
                calls.append(message.get_member())
            return None
        monitor.add_filter(seen)
        runtime = tempfile.mkdtemp(dir=self.tmp.name)
        env = dict(self.env, XDG_RUNTIME_DIR=runtime, HOME=runtime, PULSE_RUNTIME_PATH=runtime,
                   DBUS_SESSION_BUS_ADDRESS=self.bus.address)
        p = subprocess.Popen([pulseaudio, "-n", "--daemonize=no", "--exit-idle-time=-1", "--use-pid-file=no",
                              "--disallow-module-loading=no", "-L", "module-null-sink",
                              "-L", "module-bluetooth-policy", "-L", "module-bluetooth-discover"],
                             env=env, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
        try:
            # PulseAudio asks BlueZ for its devices and offers its codecs.
            spin(lambda: "RegisterEndpoint" in calls or "RegisterApplication" in calls or p.poll() is not None, 15)
            self.assertIsNone(p.poll())
            # A headset connected on the phone: PulseAudio waits for a transport
            # that never comes (the phone plays it), and keeps running.
            self.virtola.send(dict(HEADSET_EVENT, connected=True))
            time.sleep(1)
            self.assertIsNone(p.poll())
        finally:
            p.terminate()
            try:
                p.wait(5)
            except subprocess.TimeoutExpired:
                p.kill()
                p.wait()
            log = p.stderr.read().decode(errors="replace")
            p.stderr.close()
            monitor.close_sync(None)
        self.assertNotIn("Assertion", log)
        self.assertIn("GetManagedObjects", calls)
        self.assertTrue({"RegisterEndpoint", "RegisterApplication"} & set(calls), calls)


if __name__ == "__main__":
    unittest.main()
