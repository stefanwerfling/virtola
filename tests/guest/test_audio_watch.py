"""virtola-audio-watch: PulseAudio's sinks for the phone's outputs, and the flags for Virtola.

PulseAudio is simulated by fake-pactl (see there); the watcher runs as in
a machine, in a session of its own so that what it leaves behind is seen.
"""

import json
import os
import signal
import subprocess
import tempfile
import time
import unittest

from harness import ROOT

WATCHER = os.path.join(ROOT, "android/app/src/main/assets/guest/usr/local/bin/virtola-audio-watch")
FAKE_PACTL = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fake-pactl")
PHONE_SINK = "0\tvirtola_phone\tmodule-null-sink.c\ts16le 2ch 48000Hz\t%s\n"
MIC_SOURCE = "1\tvirtola_mic\tmodule-pipe-source.c\ts16le 1ch 48000Hz\t%s\n"


def until(check, timeout=8.0):
    end = time.monotonic() + timeout
    while not check():
        if time.monotonic() > end:
            raise AssertionError("timed out waiting")
        time.sleep(0.05)


def session_processes(sid):
    """The command lines of the processes in session sid."""
    found = []
    for pid in os.listdir("/proc"):
        if not pid.isdigit():
            continue
        try:
            with open("/proc/%s/stat" % pid) as f:
                stat = f.read()
            with open("/proc/%s/cmdline" % pid, "rb") as f:
                cmdline = f.read().replace(b"\0", b" ").decode(errors="replace").strip()
        except OSError:
            continue
        # Fields after the command name (which may hold spaces): state, ppid, pgrp, session.
        # Zombies have ended; whoever is PID 1 (in a container, maybe no init
        # at all) reaps them, or not.
        fields = stat.rsplit(")", 1)[1].split()
        if int(fields[3]) == sid and fields[0] != "Z":
            found.append(cmdline)
    return found


class AudioWatch(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = os.path.join(self.tmp.name, "machine-tmp")
        self.pa = os.path.join(self.tmp.name, "pulseaudio")
        bin_dir = os.path.join(self.tmp.name, "bin")
        for d in (self.dir, self.pa, bin_dir):
            os.makedirs(d)
        os.symlink(FAKE_PACTL, os.path.join(bin_dir, "pactl"))
        self.env = dict(os.environ, PATH=bin_dir + os.pathsep + os.environ["PATH"], FAKE_PA=self.pa,
                        VIRTOLA_AUDIO_DIR=self.dir)
        self.watchers = []
        self.generation = 0

    def tearDown(self):
        for p in self.watchers:
            if p.poll() is None:
                os.killpg(p.pid, signal.SIGKILL)
                p.wait(5)

    def watch(self):
        p = subprocess.Popen(["sh", WATCHER], env=self.env, start_new_session=True,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.watchers.append(p)
        return p

    # --- The simulated PulseAudio ----------------------------------------------

    def write(self, name, text):
        with open(os.path.join(self.pa, name + ".tmp"), "w") as f:
            f.write(text)
        os.replace(os.path.join(self.pa, name + ".tmp"), os.path.join(self.pa, name))

    def pulseaudio_starts(self):
        """A new PulseAudio: none of the last one's modules, nothing playing."""
        self.generation += 1
        self.write("modules", "[]")
        self.write("sinks", PHONE_SINK % "SUSPENDED")
        self.write("sources", MIC_SOURCE % "SUSPENDED")
        self.write("running", str(self.generation))

    def pulseaudio_ends(self):
        os.remove(os.path.join(self.pa, "running"))

    def event(self, line):
        with open(os.path.join(self.pa, "events"), "a") as f:
            f.write(line + "\n")

    def modules(self):
        try:
            with open(os.path.join(self.pa, "modules")) as f:
                return [(name, args) for _, name, args in json.load(f)]
        except (OSError, ValueError):
            return []

    def output_sinks(self):
        return sorted(args.split()[0] for name, args in self.modules() if name == "module-null-sink")

    def sockets(self):
        return sorted(args.split()[0] for name, args in self.modules() if name == "module-simple-protocol-unix")

    def outputs(self, text):
        with open(os.path.join(self.dir, "virtola-outputs"), "w") as f:
            f.write(text)

    def flag(self, name):
        try:
            with open(os.path.join(self.dir, "virtola-%s" % name)) as f:
                return f.read().strip()
        except OSError:
            return None

    # --- Tests -----------------------------------------------------------------

    def test_one_watcher_per_machine(self):
        self.pulseaudio_starts()
        first, second = self.watch(), self.watch()
        until(lambda: (first.poll(), second.poll()).count(None) == 1, 3)
        ended = second if second.poll() is not None else first
        self.assertEqual(ended.returncode, 0)
        time.sleep(0.5)
        self.assertIsNone((first if ended is second else second).poll())

    def test_flags_follow_what_plays(self):
        self.pulseaudio_starts()
        self.watch()
        until(lambda: self.flag("speaker-active") == "0" and self.flag("mic-active") == "0")
        self.write("sinks", PHONE_SINK % "RUNNING")
        self.event("Event 'change' on sink #0")
        until(lambda: self.flag("speaker-active") == "1")
        self.write("sources", MIC_SOURCE % "RUNNING")
        self.event("Event 'change' on source #1")
        until(lambda: self.flag("mic-active") == "1")
        self.write("sinks", PHONE_SINK % "IDLE")
        self.event("Event 'change' on sink #0")
        until(lambda: self.flag("speaker-active") == "0")
        # Other events change nothing.
        self.event("Event 'new' on client #7")
        time.sleep(0.3)
        self.assertEqual((self.flag("speaker-active"), self.flag("mic-active")), ("0", "1"))

    def test_outputs_come_and_go(self):
        self.pulseaudio_starts()
        self.outputs("hdmi HDMI\nusb_1 USB \"Audio\"\n")
        self.watch()
        until(lambda: self.output_sinks() == ["sink_name=virtola_out_hdmi", "sink_name=virtola_out_usb_1"]
              and len(self.sockets()) == 2)
        self.assertEqual(self.sockets(), ["socket=%s/virtola-audio-hdmi.sock" % self.dir,
                                          "socket=%s/virtola-audio-usb_1.sock" % self.dir])
        # Quotes would end the description early: they are left out.
        usb = [args for name, args in self.modules() if "virtola_out_usb_1" in args][0]
        self.assertIn("device.description=\"USB Audio\"", usb)
        # A sink of an output that plays is named for Virtola.
        self.write("sinks", PHONE_SINK % "SUSPENDED" + "5\tvirtola_out_usb_1\tmodule-null-sink.c\tx\tRUNNING\n")
        self.event("Event 'change' on sink #5")
        until(lambda: self.flag("sinks-active") == "virtola_out_usb_1")
        # HDMI unplugged: its sink and socket go, USB's stay.
        self.outputs("usb_1 USB Audio\n")
        until(lambda: self.output_sinks() == ["sink_name=virtola_out_usb_1"] and len(self.sockets()) == 1)
        # A new one comes.
        self.outputs("usb_1 USB Audio\nbt_a2dp Bluetooth\n")
        until(lambda: self.output_sinks() == ["sink_name=virtola_out_bt_a2dp", "sink_name=virtola_out_usb_1"])
        # Lines that are no outputs are ignored.
        self.outputs("usb_1 USB Audio\nBad-Key x\n\n")
        until(lambda: self.output_sinks() == ["sink_name=virtola_out_usb_1"])

    def test_a_socket_without_its_sink_goes(self):
        self.pulseaudio_starts()
        self.outputs("hdmi HDMI\n")
        self.watch()
        until(lambda: len(self.sockets()) == 1)
        # Someone unloads the sink: both come back, the socket once.
        with open(os.path.join(self.pa, "modules")) as f:
            loaded = json.load(f)
        self.write("modules", json.dumps([m for m in loaded if m[1] != "module-null-sink"]))
        until(lambda: len(self.output_sinks()) == 1 and len(self.sockets()) == 1)
        time.sleep(2.5)
        self.assertEqual((len(self.output_sinks()), len(self.sockets())), (1, 1))

    def test_pulseaudio_ends_and_comes_back(self):
        self.pulseaudio_starts()
        self.outputs("hdmi HDMI\n")
        watcher = self.watch()
        until(lambda: len(self.sockets()) == 1)
        self.write("sinks", PHONE_SINK % "RUNNING")
        self.event("Event 'change' on sink #0")
        until(lambda: self.flag("speaker-active") == "1")
        self.pulseaudio_ends()
        # Nothing plays without PulseAudio; the watcher waits for the next.
        until(lambda: self.flag("speaker-active") == "0")
        time.sleep(1)
        self.assertIsNone(watcher.poll())
        self.pulseaudio_starts()
        # The new one gets the outputs again, and its flags are read anew.
        until(lambda: len(self.sockets()) == 1 and len(self.output_sinks()) == 1)
        self.write("sinks", PHONE_SINK % "RUNNING")
        self.event("Event 'change' on sink #0")
        until(lambda: self.flag("speaker-active") == "1")

    def test_stopped_cleanly(self):
        self.pulseaudio_starts()
        self.outputs("hdmi HDMI\n")
        watcher = self.watch()
        until(lambda: len(self.sockets()) == 1)
        self.write("sinks", PHONE_SINK % "RUNNING")
        self.event("Event 'change' on sink #0")
        until(lambda: self.flag("speaker-active") == "1")
        self.assertTrue(any("pactl subscribe" in p for p in session_processes(watcher.pid)))
        watcher.send_signal(signal.SIGTERM)
        watcher.wait(3)
        self.assertEqual(watcher.returncode, 0)
        self.assertEqual((self.flag("speaker-active"), self.flag("mic-active"), self.flag("sinks-active")),
                         ("0", "0", ""))
        self.assertFalse(os.path.exists(os.path.join(self.dir, "virtola-audio-watch.events")))
        # No subscription or watcher loop is left; a sleep of the loop ends on its own.
        left = session_processes(watcher.pid)
        self.assertFalse([p for p in left if "pactl" in p or "virtola-audio-watch" in p], left)
        until(lambda: not session_processes(watcher.pid), 4)
        # And the next one may run.
        again = self.watch()
        time.sleep(1)
        self.assertIsNone(again.poll())

    def test_stopped_while_waiting_for_pulseaudio(self):
        watcher = self.watch()
        time.sleep(0.5)
        watcher.send_signal(signal.SIGTERM)
        watcher.wait(4)
        until(lambda: not session_processes(watcher.pid), 4)


if __name__ == "__main__":
    unittest.main()
