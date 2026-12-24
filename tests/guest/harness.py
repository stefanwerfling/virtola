"""Helpers for testing Virtola's guest scripts without a phone.

Each test gets a private D-Bus daemon (standing in for the machine's
session or system bus) and a fake Virtola: a Unix socket server where the
script connects, as it does to the app in a machine.
"""

import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import unittest

# No GVfs: the tests need local files only, and none of the host's services.
os.environ["GIO_USE_VFS"] = "local"

import gi  # noqa: E402

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SCRIPTS = os.path.join(ROOT, "android/app/src/main/assets/guest/usr/local/lib/virtola")


def spin(until, timeout=5.0):
    """Runs the default main context until until() is true; fails after timeout seconds."""
    context = GLib.MainContext.default()
    end = time.monotonic() + timeout
    while not until():
        if time.monotonic() > end:
            raise AssertionError("timed out waiting")
        context.iteration(False)
        time.sleep(0.005)


def settle(seconds=0.3):
    """Runs the main context for a while (to see that nothing comes)."""
    end = time.monotonic() + seconds
    context = GLib.MainContext.default()
    while time.monotonic() < end:
        context.iteration(False)
        time.sleep(0.005)


# A bus like a session bus, but starting none of the host's services.
CONFIG = """<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN"
 "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
  <type>session</type>
  <listen>unix:tmpdir=/tmp</listen>
  <auth>EXTERNAL</auth>
  <policy context="default">
    <allow send_destination="*" eavesdrop="true"/>
    <allow eavesdrop="true"/>
    <allow own="*"/>
  </policy>
</busconfig>
"""


class Bus:
    """A private dbus-daemon, for the machine's session or system bus."""

    def __init__(self, directory):
        config = os.path.join(directory, "bus.conf")
        with open(config, "w") as f:
            f.write(CONFIG)
        self.process = subprocess.Popen(
            ["dbus-daemon", "--config-file=" + config, "--nofork", "--nopidfile", "--print-address=1"],
            stdout=subprocess.PIPE, text=True)
        self.address = self.process.stdout.readline().strip()
        if not self.address:
            raise RuntimeError("dbus-daemon did not start")

    def connect(self):
        return Gio.DBusConnection.new_for_address_sync(
            self.address,
            Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
            None, None)

    def close(self):
        self.process.terminate()
        self.process.wait(5)
        self.process.stdout.close()


def owner(connection, name):
    try:
        return connection.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
                                    "GetNameOwner", GLib.Variant("(s)", (name,)), None,
                                    Gio.DBusCallFlags.NONE, 1000, None).unpack()[0]
    except GLib.Error:
        return None


class FakeApp:
    """Virtola's end of a bridge socket: takes one connection, reads JSON lines."""

    def __init__(self, path):
        self.path = path
        self.server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.server.bind(path)
        self.server.listen(1)
        self.server.setblocking(False)
        self.client = None
        self.buffer = b""
        self.messages = []
        self.closed = False

    def poll(self):
        if self.client is None:
            try:
                self.client, _ = self.server.accept()
                self.client.setblocking(False)
            except BlockingIOError:
                return
        try:
            data = self.client.recv(65536)
        except BlockingIOError:
            return
        if not data:
            self.closed = True
            self.client.close()
            self.client = None
            return
        self.buffer += data
        while b"\n" in self.buffer:
            line, self.buffer = self.buffer.split(b"\n", 1)
            self.messages.append(json.loads(line))

    def wait(self, op, timeout=5.0, **match):
        """The next message with this op (and fields), taken from the list."""
        found = []

        def check():
            self.poll()
            for m in self.messages:
                if m.get("op") == op and all(m.get(k) == v for k, v in match.items()):
                    found.append(m)
                    self.messages.remove(m)
                    return True
            return False

        spin(check, timeout)
        return found[0]

    def send(self, message):
        self.client.sendall((json.dumps(message) + "\n").encode())

    def close(self):
        if self.client is not None:
            self.client.close()
        self.server.close()


class ScriptTest(unittest.TestCase):
    """A test with a private bus, a fake app and the script under test."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.bus = Bus(self.tmp.name)
        self.addCleanup(self.bus.close)
        self.processes = []

    def tearDown(self):
        for p in self.processes:
            if p.poll() is None:
                p.terminate()
                p.wait(5)
            log = p.stderr.read() if p.stderr else ""
            if log and os.environ.get("VIRTOLA_TEST_VERBOSE"):
                print(log, file=sys.stderr)
            if p.stderr:
                p.stderr.close()
        self.tmp.cleanup()

    def app(self, name):
        app = FakeApp(os.path.join(self.tmp.name, name))
        self.addCleanup(app.close)
        return app

    def start(self, script, *args, env=None):
        environment = dict(os.environ, **(env or {}))
        p = subprocess.Popen([sys.executable, os.path.join(SCRIPTS, script), *args],
                             env=environment, stderr=subprocess.PIPE, text=True)
        self.processes.append(p)
        return p
