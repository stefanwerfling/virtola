"""obex-bridge.py: obexd's interface for sending files, through the phone."""

import os
import struct
import unittest

from harness import Gio, GLib, ScriptTest, owner, spin

NAME = "org.bluez.obex"
ROOT = "/org/bluez/obex"
OPP = "00001105-0000-1000-8000-00805f9b34fb"
DEVICE = "AA:BB:CC:DD:EE:01"


class Program:
    """A client of obexd, as blueman-sendto is."""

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

    def call_later(self, path, interface, method, args=None):
        result = []
        self.connection.call(NAME, path, interface, method, args, None, Gio.DBusCallFlags.NONE, 20000, None,
                             lambda c, r: result.append(r))

        def finish():
            spin(lambda: result, 20)
            return self.connection.call_finish(result[0]).unpack()
        return finish

    def call(self, path, interface, method, args=None):
        return self.call_later(path, interface, method, args)()

    def statuses(self, path):
        return [c["Status"] for p, c in self.changes if p == path and "Status" in c]


class Device:
    """The device's Object Push service, behind the fake Virtola's stream."""

    def __init__(self, app, max_packet=1024):
        self.app = app
        self.max_packet = max_packet
        self.data = b""

    def recv(self, n):
        def check():
            while len(self.data) < n:
                try:
                    chunk = self.app.client.recv(65536)
                except BlockingIOError:
                    return False
                if not chunk:
                    raise AssertionError("closed")
                self.data += chunk
            return True
        spin(check, 10)
        data, self.data = self.data[:n], self.data[n:]
        return data

    def packet(self):
        head = self.recv(3)
        length = struct.unpack(">H", head[1:])[0]
        return head[0], self.recv(length - 3)

    def answer(self, code, body=b""):
        self.app.client.sendall(bytes([code]) + struct.pack(">H", 3 + len(body)) + body)

    def accept_connect(self):
        opcode, body = self.packet()
        assert opcode == 0x80 and body[0] == 0x10, (opcode, body)
        self.answer(0xA0, bytes([0x10, 0]) + struct.pack(">H", self.max_packet))

    def receive_file(self, refuse=None):
        """Takes a put; returns its headers (id -> bytes) and its body."""
        headers, body = {}, b""
        while True:
            opcode, data = self.packet()
            assert len(data) + 3 <= self.max_packet
            i = 0
            while i < len(data):
                hid = data[i]
                if hid & 0xC0 == 0xC0:
                    headers[hid] = data[i + 1:i + 5]
                    i += 5
                    continue
                length = struct.unpack(">H", data[i + 1:i + 3])[0]
                value = data[i + 3:i + length]
                if hid in (0x48, 0x49):
                    body += value
                else:
                    headers[hid] = value
                i += length
            if refuse is not None:
                self.answer(refuse)
                return headers, body
            if opcode == 0x82:
                self.answer(0xA0)
                return headers, body
            assert opcode == 0x02, opcode
            self.answer(0x90)


class ObexBridge(ScriptTest):
    def setUp(self):
        super().setUp()
        self.virtola = self.app("bluetooth.sock")
        self.start("obex-bridge.py", env={
            "DBUS_SESSION_BUS_ADDRESS": self.bus.address, "VIRTOLA_BLUETOOTH_SOCKET": self.virtola.path,
            "VIRTOLA_OBEX_TIMEOUT": "5"})
        watcher = self.bus.connect()
        spin(lambda: owner(watcher, NAME))
        self.program = Program(self.bus)

    def session(self, max_packet=1024):
        done = self.program.call_later(ROOT, "org.bluez.obex.Client1", "CreateSession",
                                       GLib.Variant("(sa{sv})", (DEVICE.lower(), {"Target": GLib.Variant("s", "opp")})))
        request = self.virtola.wait("stream", address=DEVICE, uuid=OPP)
        self.assertNotIn("id", request)
        self.virtola.client.sendall(b'{"ok": true}\n')
        device = Device(self.virtola, max_packet)
        device.accept_connect()
        path = done()[0]
        self.assertIn(path, self.program.added)
        return path, device

    def file(self, name, size):
        path = os.path.join(self.tmp.name, name)
        with open(path, "wb") as f:
            f.write(bytes(i % 251 for i in range(size)))
        return path

    def test_send_files(self):
        session, device = self.session()
        props = self.program.call(session, "org.freedesktop.DBus.Properties", "GetAll",
                                  GLib.Variant("(s)", ("org.bluez.obex.Session1",)))[0]
        self.assertEqual((props["Destination"], props["Target"]), (DEVICE, OPP))
        for name, size in (("photo.jpg", 3000), ("empty.txt", 0)):
            source = self.file(name, size)
            transfer, info = self.program.call(session, "org.bluez.obex.ObjectPush1", "SendFile",
                                               GLib.Variant("(s)", (source,)))
            self.assertEqual((info["Name"], info["Size"], info["Filename"], info["Status"]),
                             (name, size, source, "queued"))
            headers, body = device.receive_file()
            self.assertEqual(headers[0x01].decode("utf-16-be"), name + "\0")
            self.assertEqual(struct.unpack(">I", headers[0xC3])[0], size)
            with open(source, "rb") as f:
                self.assertEqual(body, f.read())
            spin(lambda: "complete" in self.program.statuses(transfer))
            self.assertEqual(self.program.statuses(transfer), ["active", "complete"])
            self.assertIn((transfer, {"Transferred": size}), self.program.changes)
            spin(lambda: transfer in self.program.removed)
        self.assertEqual(headers[0x42], b"text/plain\0")
        done = self.program.call_later(ROOT, "org.bluez.obex.Client1", "RemoveSession",
                                       GLib.Variant("(o)", (session,)))
        done()
        self.assertEqual(device.packet()[0], 0x81)
        spin(lambda: session in self.program.removed)

    def test_device_refuses(self):
        session, device = self.session()
        transfer, _ = self.program.call(session, "org.bluez.obex.ObjectPush1", "SendFile",
                                        GLib.Variant("(s)", (self.file("big.iso", 5000),)))
        # Forbidden: the user said no on the device.
        device.receive_file(refuse=0xC3)
        spin(lambda: "error" in self.program.statuses(transfer))
        spin(lambda: session in self.program.removed)

    def test_service_not_reachable(self):
        done = self.program.call_later(ROOT, "org.bluez.obex.Client1", "CreateSession",
                                       GLib.Variant("(sa{sv})", (DEVICE, {"Target": GLib.Variant("s", "opp")})))
        self.virtola.wait("stream")
        self.virtola.client.sendall(b'{"error": "org.bluez.Error.Failed", '
                                    b'"message": "Could not connect to the device\'s service"}\n')
        with self.assertRaises(GLib.Error) as error:
            done()
        self.assertIn("org.bluez.obex.Error.Failed", error.exception.message)
        self.assertIn("Could not connect", error.exception.message)

    def test_only_object_push(self):
        with self.assertRaises(GLib.Error) as error:
            self.program.call(ROOT, "org.bluez.obex.Client1", "CreateSession",
                              GLib.Variant("(sa{sv})", (DEVICE, {"Target": GLib.Variant("s", "ftp")})))
        self.assertIn("opp", error.exception.message)

    def test_missing_file(self):
        session, _ = self.session()
        with self.assertRaises(GLib.Error) as error:
            self.program.call(session, "org.bluez.obex.ObjectPush1", "SendFile",
                              GLib.Variant("(s)", (os.path.join(self.tmp.name, "nothing"),)))
        self.assertIn("InvalidArguments", error.exception.message)

    def test_session_ends_with_its_program(self):
        session, device = self.session()
        self.program.connection.close_sync(None)
        watcher = Program(self.bus)
        spin(lambda: session not in watcher.call("/", "org.freedesktop.DBus.ObjectManager",
                                                  "GetManagedObjects")[0])
        self.assertEqual(device.packet()[0], 0x81)

    def test_agents(self):
        self.program.call(ROOT, "org.bluez.obex.AgentManager1", "RegisterAgent",
                          GLib.Variant("(o)", ("/org/blueman/obex_agent",)))
        with self.assertRaises(GLib.Error):
            self.program.call(ROOT, "org.bluez.obex.AgentManager1", "RegisterAgent",
                              GLib.Variant("(o)", ("/org/blueman/obex_agent",)))
        self.program.call(ROOT, "org.bluez.obex.AgentManager1", "UnregisterAgent",
                          GLib.Variant("(o)", ("/org/blueman/obex_agent",)))


if __name__ == "__main__":
    unittest.main()
