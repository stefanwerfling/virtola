"""What the stat(2) family reports in proot, for tests/proot/run.sh.

proot makes these calls itself at their enter stage (our change "fake_id0:
make stat(2) calls at the syscall entry"); with PROOT_NO_STAT_AT_ENTER set it
leaves them to the kernel as before. run.sh runs "dump" both ways and compares the output, which
must be the same.

    stat_cases.py setup DIR       makes the files to look at in DIR
    stat_cases.py dump DIR        prints what each case reports, as JSON
    stat_cases.py check DIR       checks what must hold either way
    stat_cases.py compare A B     compares two dumps: proot's, the kernel's

Runs as fake root, with --link2symlink, like a machine.
"""
import ctypes
import errno
import json
import os
import platform
import socket
import stat
import sys

libc = ctypes.CDLL(None, use_errno=True)
SYS_NEWFSTATAT = {"x86_64": 262, "aarch64": 79}[platform.machine()]
AT_FDCWD = -100
AT_SYMLINK_NOFOLLOW = 0x100
AT_EMPTY_PATH = 0x1000
STATX_BASIC_STATS = 0x7FF
STATX_ALL = 0xFFF
STATX_SIZE = 0x200
# struct statx: stx_atime at 0x40, stx_btime, stx_ctime, stx_mtime, 16 bytes each.
STATX_ATIME, STATX_CTIME = 0x40, 0x60


def fields(st, all_fields=True):
    """The fields of an os.stat_result, but atime (which reading changes) and
    ctime (which fake root changes: it lets root into a closed directory by
    opening it for a moment)."""
    if not all_fields:  # a file of this run only: other inode, other times
        return [st.st_mode, st.st_nlink, st.st_uid, st.st_gid, st.st_size]
    return [st.st_mode, st.st_ino, st.st_dev, st.st_nlink, st.st_uid, st.st_gid,
            st.st_size, st.st_blocks, st.st_mtime_ns, st.st_rdev]


def call(fn, *args, all_fields=True):
    try:
        return ["ok", fields(fn(*args), all_fields)]
    except OSError as e:
        return ["error", errno.errorcode[e.errno]]


def raw_newfstatat(dirfd, path, flags, buf=None):
    """newfstatat(2) itself, for what os.stat() won't pass (flags, buffer)."""
    out = ctypes.create_string_buffer(256)
    result = libc.syscall(SYS_NEWFSTATAT, dirfd, path, out if buf is None else buf, flags)
    if result < 0:
        return ["error", errno.errorcode[ctypes.get_errno()]]
    return ["ok", out.raw[:144].hex()]


def statx(dirfd, path, flags, mask, all_fields=True):
    out = ctypes.create_string_buffer(256)
    if libc.statx(dirfd, path, flags, mask, out) < 0:
        return ["error", errno.errorcode[ctypes.get_errno()]]
    raw = (out.raw[:STATX_ATIME] + out.raw[STATX_ATIME + 16:STATX_CTIME]
           + out.raw[STATX_CTIME + 16:])
    if not all_fields:  # mask, blksize, attributes, nlink, uid, gid, mode
        raw = raw[:0x1E]
    return ["ok", raw.hex()]


def setup(d):
    os.mkdir(f"{d}/dir")
    with open(f"{d}/file", "w") as f:
        f.write("some text\n")
    os.symlink("file", f"{d}/link")
    os.symlink("missing", f"{d}/dangling")
    os.symlink("loop", f"{d}/loop")
    os.mkfifo(f"{d}/fifo")
    os.chdir(d)  # the socket's path must be short
    socket.socket(socket.AF_UNIX).bind("sock")
    # A hard link, which link2symlink fakes: two names, one file.
    with open(f"{d}/first", "w") as f:
        f.write("linked\n")
    os.link(f"{d}/first", f"{d}/second")
    os.symlink("second", f"{d}/to-second")
    os.mkdir(f"{d}/closed")
    open(f"{d}/closed/inside", "w").close()
    os.chmod(f"{d}/closed", 0)


def dump(d):
    os.chdir(d)  # not the cwd of proot, where it keeps its temporary files
    cases = {}
    names = ["", ".", "file", "dir", "dir/", "link", "dangling", "loop", "fifo",
             "sock", "first", "second", "to-second", "missing", "file/x",
             "missing/x", "closed", "closed/inside", "x" * 300]
    dir_fd = os.open(d, os.O_RDONLY | os.O_DIRECTORY)
    for name in names:
        path = f"{d}/{name}"
        cases[f"stat {name}"] = call(os.stat, path)
        cases[f"lstat {name}"] = call(os.lstat, path)
        cases[f"stat at {name}"] = call(lambda n: os.stat(n, dir_fd=dir_fd), name)
        cases[f"lstat at {name}"] = call(
            lambda n: os.stat(n, dir_fd=dir_fd, follow_symlinks=False), name)
        for mask in (STATX_BASIC_STATS, STATX_ALL, STATX_SIZE):
            for flags in (0, AT_SYMLINK_NOFOLLOW):
                cases[f"statx {name} {mask:x} {flags:x}"] = statx(
                    AT_FDCWD, path.encode(), flags, mask)
                cases[f"statx at {name} {mask:x} {flags:x}"] = statx(
                    dir_fd, name.encode(), flags, mask)

    # Descriptors.
    fds = {
        "file": os.open(f"{d}/file", os.O_RDONLY),
        "dir": dir_fd,
        "first": os.open(f"{d}/first", os.O_RDONLY),
        "second": os.open(f"{d}/second", os.O_RDONLY),
        "link O_PATH": os.open(f"{d}/link", os.O_PATH | os.O_NOFOLLOW),
        "/dev/null": os.open("/dev/null", os.O_RDONLY),
    }
    for name, fd in fds.items():
        cases[f"fstat {name}"] = call(os.fstat, fd)
        cases[f"statx empty {name}"] = statx(fd, b"", AT_EMPTY_PATH, STATX_BASIC_STATS)
        if name not in FAKE_LINKS:  # what fstat() is in glibc, see compare()
            cases[f"newfstatat empty {name}"] = raw_newfstatat(fd, b"", AT_EMPTY_PATH)

    # Files of this run only.
    r, w = os.pipe()
    s1, s2 = socket.socketpair()
    # Not in d, whose mtime would change.
    deleted = os.open("/dev/shm", os.O_RDWR | os.O_TMPFILE, 0o640)
    os.write(deleted, b"gone")
    for name, fd in {"pipe": r, "socket": s1.fileno(), "deleted": deleted}.items():
        cases[f"fstat {name}"] = call(os.fstat, fd, all_fields=False)
        cases[f"statx empty {name}"] = statx(fd, b"", AT_EMPTY_PATH,
                                             STATX_BASIC_STATS, all_fields=False)
    cases["stat /proc/self"] = call(os.stat, "/proc/self", all_fields=False)
    cases["stat /proc/self/fd/r"] = call(os.stat, f"/proc/self/fd/{r}", all_fields=False)
    cases["stat /dev/fd/r"] = call(os.stat, f"/dev/fd/{r}", all_fields=False)

    # Errors.
    cases["fstat bad fd"] = call(os.fstat, 999)
    cases["newfstatat empty bad fd"] = raw_newfstatat(999, b"", AT_EMPTY_PATH)
    cases["newfstatat empty negative fd"] = raw_newfstatat(-5, b"", AT_EMPTY_PATH)
    cases["newfstatat empty, no AT_EMPTY_PATH"] = raw_newfstatat(dir_fd, b"", 0)
    cases["newfstatat empty cwd"] = raw_newfstatat(AT_FDCWD, b"", AT_EMPTY_PATH)
    cases["newfstatat bad flags"] = raw_newfstatat(AT_FDCWD, f"{d}/file".encode(), 0x8000)
    cases["newfstatat bad buffer"] = raw_newfstatat(AT_FDCWD, f"{d}/file".encode(), 0,
                                                    ctypes.c_void_p(16))
    cases["newfstatat relative, bad fd"] = raw_newfstatat(999, b"file", 0)
    cases["statx bad flags"] = statx(AT_FDCWD, f"{d}/file".encode(), 0x8000, STATX_BASIC_STATS)
    cases["statx empty bad fd"] = statx(999, b"", AT_EMPTY_PATH, STATX_BASIC_STATS)

    # As a user: the owner, and what a user may not look at.
    ur, uw = os.pipe()
    pid = os.fork()
    if pid == 0:
        os.setgid(1000)
        os.setuid(1000)
        user = {}
        for name in ["file", "closed", "closed/inside", "second"]:
            user[f"user stat {name}"] = call(os.stat, f"{d}/{name}")
            user[f"user statx {name}"] = statx(AT_FDCWD, f"{d}/{name}".encode(), 0,
                                               STATX_BASIC_STATS)
        user["user fstat file"] = call(os.fstat, fds["file"])
        os.write(uw, json.dumps(user).encode())
        os._exit(0)
    os.close(uw)
    with os.fdopen(ur, "rb") as f:
        cases.update(json.loads(f.read()))
    os.waitpid(pid, 0)

    json.dump(cases, sys.stdout, indent=0, sort_keys=True)


# The names of the hard link that link2symlink fakes, and a link to one.
FAKE_LINKS = ("first", "second")
UID, GID, NLINK = 4, 5, 3  # in fields()


def compare(proot_dump, kernel_dump):
    with open(proot_dump) as f:
        ours = json.load(f)
    with open(kernel_dump) as f:
        kernel = json.load(f)
    differ = []
    for key in sorted(set(ours) | set(kernel)):
        a, b = ours.get(key), kernel.get(key)
        # fstat() of a faked hard link: with the kernel, glibc's
        # newfstatat(fd, "", AT_EMPTY_PATH) reported a single link, unlike
        # stat(), statx() and fstat(2) itself.
        if key in (f"fstat {n}" for n in FAKE_LINKS) and a and b and a[0] == "ok":
            if a[1][NLINK] == 2 and b[1][NLINK] == 1:
                b = [b[0], b[1][:NLINK] + [2] + b[1][NLINK + 1:]]
        # stat() of a faked hard link: with the kernel, the owner was the
        # host's user in every other process, as both extensions rewrote
        # the result in the order of their list, which fork() reverses.
        # It's the owner of any other file now.
        if (key.split()[-1] in FAKE_LINKS + ("to-second",) and "statx" not in key
                and a and b and a[0] == b[0] == "ok"):
            other = ours["user stat file" if key.startswith("user") else "stat file"]
            if a[1][UID:GID + 1] == other[1][UID:GID + 1]:
                b = [b[0], b[1][:UID] + a[1][UID:GID + 1] + b[1][GID + 1:]]
        if a != b:
            differ.append(key)
            print(f"{key}:\n  proot:  {a}\n  kernel: {b}")
    print(f"stat cases: {len(ours)}, {len(differ)} differ")
    sys.exit(1 if differ else 0)


def check(d):
    """What must hold when proot makes the calls."""
    first, second = os.stat(f"{d}/first"), os.stat(f"{d}/second")
    assert (first.st_ino, first.st_nlink) == (second.st_ino, 2), (first, second)
    assert os.lstat(f"{d}/second").st_nlink == 2
    assert stat.S_ISREG(os.lstat(f"{d}/second").st_mode)
    assert os.stat(f"{d}/file").st_uid == 0
    with open(f"{d}/second") as f:
        assert os.fstat(f.fileno()).st_nlink == 2
    print("stat checks: ok")


if __name__ == "__main__":
    {"setup": setup, "dump": dump, "check": check, "compare": compare}[sys.argv[1]](*sys.argv[2:])
