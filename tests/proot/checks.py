"""Checks the ownership and other changes to our proot (git log third_party/proot).

Runs as fake root inside the proot that tests/proot/run.sh builds for the
host. argv[1] is a writable directory that belongs to the host user.
"""
import errno
import os
import shutil
import socket
import struct
import subprocess
import sys
import threading
import unittest

SO_PEERGROUPS = 59  # Linux, not in Python's socket module


def status(pid="self"):
    """The Uid, Gid and Groups lines of /proc/PID/status, as int lists."""
    ids = {}
    with open(f"/proc/{pid}/status") as f:
        for line in f:
            key, _, value = line.partition(":")
            if key in ("Uid", "Gid", "Groups"):
                ids[key] = [int(v) for v in value.split()]
    return ids


def in_child(fn):
    """Runs fn in a forked child (which may drop root) and returns its result."""
    r, w = os.pipe()
    pid = os.fork()
    if pid == 0:
        os.close(r)
        try:
            out = repr(fn()).encode()
        except BaseException as e:  # reported to the parent
            out = repr(("error", type(e).__name__, str(e))).encode()
        os.write(w, out)
        os._exit(0)
    os.close(w)
    with os.fdopen(r, "rb") as f:
        out = f.read()
    os.waitpid(pid, 0)
    return eval(out)  # repr of plain data written by our own child


class Ownership(unittest.TestCase):
    dir = sys.argv[1] if len(sys.argv) > 1 else "/tmp"

    def setUp(self):
        self.file = os.path.join(self.dir, "file")
        open(self.file, "w").close()

    def test_root_sees_itself_as_root(self):
        self.assertEqual(status()["Uid"], [0, 0, 0, 0])
        self.assertEqual(status()["Gid"], [0, 0, 0, 0])
        self.assertEqual(os.stat(self.file).st_uid, 0)

    def test_user_after_setuid(self):
        def drop():
            os.setgroups([27, 1000])
            os.setgid(1000)
            os.setuid(1000)
            return status(), os.getgroups(), os.stat(self.file).st_uid
        ids, groups, owner = in_child(drop)
        self.assertEqual(ids["Uid"], [1000] * 4)
        self.assertEqual(ids["Gid"], [1000] * 4)
        self.assertEqual(ids["Groups"], [27, 1000])
        self.assertEqual(groups, [27, 1000])
        self.assertEqual(owner, 1000)

    def test_owner_follows_euid(self):
        # A root daemon checking what a user handed it (aptkit).
        def look():
            os.seteuid(1000)
            owner = os.stat(self.file).st_uid
            os.seteuid(0)
            return owner, os.stat(self.file).st_uid
        self.assertEqual(in_child(look), (1000, 0))

    def test_other_process_status(self):
        # What polkit reads about the process that calls it.
        def peer():
            ready_r, ready_w = os.pipe()
            hold_r, hold_w = os.pipe()
            pid = os.fork()
            if pid == 0:
                os.close(hold_w)
                os.setgroups([44])
                os.setgid(1001)
                os.setuid(1001)
                os.write(ready_w, b"x")
                os.read(hold_r, 1)  # until the parent closes hold_w
                os._exit(0)
            os.close(hold_r)
            os.read(ready_r, 1)
            seen = status(pid)
            os.close(hold_w)
            os.waitpid(pid, 0)
            return seen
        seen = in_child(peer)
        self.assertEqual(seen["Uid"], [1001] * 4)
        self.assertEqual(seen["Groups"], [44])

    def test_setgroups_needs_root(self):
        def try_it():
            os.setuid(1000)
            try:
                os.setgroups([27])
            except PermissionError:
                return "EPERM"
            return "allowed"
        self.assertEqual(in_child(try_it), "EPERM")

    def test_keep_caps(self):
        # Android refuses PR_SET_KEEPCAPS to apps, proot emulates it (our
        # change "fake_id0: emulate prctl(PR_SET_KEEPCAPS)"); man-db's
        # trigger drops to its user with setpriv, which needs it.
        import ctypes
        libc = ctypes.CDLL(None, use_errno=True)
        PR_GET_KEEPCAPS, PR_SET_KEEPCAPS = 7, 8

        def keep():
            set_result = libc.prctl(PR_SET_KEEPCAPS, 1, 0, 0, 0)
            get_result = libc.prctl(PR_GET_KEEPCAPS, 0, 0, 0, 0)
            invalid = libc.prctl(PR_SET_KEEPCAPS, 2, 0, 0, 0)
            return set_result, get_result, invalid, ctypes.get_errno()
        self.assertEqual(in_child(keep), (0, 1, -1, 22))  # EINVAL
        if shutil.which("setpriv"):
            out = subprocess.run(["setpriv", "--reuid", "1000", "--regid", "1000",
                                  "--clear-groups", "--", "id", "-u"],
                                 capture_output=True, text=True)
            self.assertEqual((out.returncode, out.stdout.strip()), (0, "1000"), out.stderr)

    def test_setuid_program_runs_as_root(self):
        prog = os.path.join(self.dir, "suid-python")
        shutil.copy(sys.executable, prog)
        os.chmod(prog, 0o4755)
        code = ("import os, sys; "
                "uid = [l.split()[1:] for l in open('/proc/self/status') if l.startswith('Uid:')]; "
                "print(uid[0], os.stat(sys.argv[1]).st_uid)")

        def run():
            os.setgid(1000)
            os.setuid(1000)
            return subprocess.run([prog, "-I", "-c", code, self.file],
                                  capture_output=True, text=True).stdout.strip()
        self.assertEqual(in_child(run), "['1000', '0', '0', '0'] 0")

    def test_peer_groups(self):
        path = f"\0virtola-proot-test-{os.getpid()}"  # abstract: no length limit
        srv = socket.socket(socket.AF_UNIX)
        srv.bind(path)
        srv.listen()
        pid = os.fork()
        if pid == 0:
            os.setgroups([27, 1000])
            os.setgid(1000)
            os.setuid(1000)
            c = socket.socket(socket.AF_UNIX)
            c.connect(path)
            c.recv(1)
            os._exit(0)
        conn, _ = srv.accept()
        raw = conn.getsockopt(socket.SOL_SOCKET, SO_PEERGROUPS, 256)
        cred = conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12)
        conn.send(b"x")
        os.waitpid(pid, 0)
        conn.close()
        srv.close()
        self.assertEqual(sorted(struct.unpack(f"{len(raw) // 4}I", raw)), [27, 1000])
        self.assertEqual(struct.unpack("3i", cred)[1:], (1000, 1000))


class Clone3(unittest.TestCase):
    """proot refuses clone3(2) (our change "syscall: refuse clone3(2) with ENOSYS"):
    some vendor kernels' clone3 ignores its arguments and forks."""

    def test_refused(self):
        import ctypes
        libc = ctypes.CDLL(None, use_errno=True)
        libc.syscall.restype = ctypes.c_long
        # A real clone3 fails with EFAULT on NULL; if it forked anyway,
        # the child ends here.
        r = libc.syscall(ctypes.c_long(435), None, ctypes.c_size_t(88))
        if r == 0:
            os._exit(0)
        self.assertEqual((r, ctypes.get_errno()), (-1, errno.ENOSYS))

    def test_threads_still_share_the_process(self):
        # The C library falls back to clone(2); a thread must still be
        # one: same process, and it sees a descriptor opened after it
        # started.
        started, opened = threading.Event(), threading.Event()
        seen = {}
        fd = []

        def worker():
            started.set()
            opened.wait(10)
            seen["pid"] = os.getpid()
            try:
                os.fstat(fd[0])
                seen["fd"] = True
            except OSError:
                seen["fd"] = False

        t = threading.Thread(target=worker)
        t.start()
        started.wait(10)
        fd.append(os.open("/dev/null", os.O_RDONLY))
        opened.set()
        t.join(10)
        os.close(fd[0])
        self.assertEqual(seen, {"pid": os.getpid(), "fd": True})


if __name__ == "__main__":
    unittest.main(argv=sys.argv[:1], verbosity=2)
