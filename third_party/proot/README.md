# Bundled proot binaries

`android/app/src/main/jniLibs/arm64-v8a/` contains aarch64 binaries of proot
and its libraries. proot and its loader are built by `native/proot/build.sh`
from Termux's sources; the libraries are prebuilt binaries from the
[Termux package repository](https://packages.termux.dev/apt/termux-main/).
They are shipped as `lib*.so` so Android extracts them to `nativeLibraryDir`,
the only app location it allows executing from.

| File in APK | Termux package | Original path | License |
|---|---|---|---|
| `libproot.so` | proot 5.1.107.105, built from source | `bin/proot` | GPL-2.0 |
| `libproot-loader.so` | proot 5.1.107.105, built from source | `libexec/proot/loader` | GPL-2.0 |
| `libtalloc.so` | libtalloc 2.5.0 | `lib/libtalloc.so.2.5.0` | LGPL-3.0 |
| `libandroid-shmem.so` | libandroid-shmem 0.7 | `lib/libandroid-shmem.so` | BSD-3-Clause |

Sources: https://github.com/termux/proot, https://github.com/termux/termux-packages

## Modification

proot (source: https://github.com/termux/proot/archive/v5.1.107.105.zip, the
same archive Termux packages) carries nine changes, the patches in
`native/proot/` (`build.sh` describes each):

- `seccomp-ioctl.patch`, `socket-fd-range.patch`, `seccomp-prctl.patch`:
  its seccomp filter stops a machine's process only for the ioctl(2)
  requests, socket messages and prctl(2) options proot handles, instead of
  for all of them. GPU drivers issue thousands of ioctls per second.
- `stat-owner-fsuid.patch`, `proc-status.patch`, `groups.patch`: file
  owners follow the uid a process accesses files as, /proc/PID/status shows
  the ids a process pretends to have, and supplementary groups are
  emulated, so that root daemons (polkit, aptkit) see who calls them.
- `stat-at-enter.patch`: proot makes newfstatat(2), fstat(2) and statx(2)
  itself when the call enters and skips it, instead of stopping the process
  a second time when it returns to adjust the owner and the number of links.
- `spin-wait.patch`: while a machine's processes stop in quick succession,
  proot polls for the next stop for up to 200 us instead of sleeping in
  waitpid(2), which saves a wake-up across CPUs per stop.
- `keep-caps.patch`: under fake root proot emulates prctl(PR_SET_KEEPCAPS),
  which Android refuses to apps; setpriv(1) needs it.

`libproot.so`: the `DT_NEEDED` entry `libtalloc.so.2` is byte-patched to
`libtalloc.so` (null padded), because the APK only packages files named
`lib*.so`. The other libraries are unchanged.

## Runtime

`ContainerRuntime.kt` sets `PROOT_LOADER`, `PROOT_TMP_DIR` and
`LD_LIBRARY_PATH` before running proot.
