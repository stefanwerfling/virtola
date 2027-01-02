# Third-party sources

The app runs every machine in proot. Its source is here, as our own fork, so
that building it needs nothing from outside: `native/proot/build.sh` builds
it with the Android NDK into `android/app/src/main/jniLibs/arm64-v8a/`, and
`tests/proot/run.sh` builds it for the host to test it (CI does too).

| Folder | What | Version, origin | License |
|---|---|---|---|
| `proot/` | proot, our fork | Termux's proot 5.1.107.105, [github.com/termux/proot](https://github.com/termux/proot) (archive `v5.1.107.105.zip`, sha256 `d41ccba7…90971`) | GPL-2.0-or-later (`proot/COPYING`) |
| `talloc/` | talloc, proot's one library, linked in statically | talloc 2.5.0, [samba.org/ftp/talloc](https://www.samba.org/ftp/talloc/) (`talloc-2.5.0.tar.gz`, sha256 `912afa23…ebab007`): `talloc.c`, `talloc.h` | LGPL-3.0-or-later (`talloc/LICENSE`) |

The APK ships these files, built from them:

| File in APK | Built from |
|---|---|
| `libproot.so` | `proot/src` (`proot`), with `talloc/` |
| `libproot-loader.so` | `proot/src/loader` (`loader`) |

They are named `lib*.so` so Android extracts them to `nativeLibraryDir`, the
only app location it allows executing from. `ContainerRuntime.kt` sets
`PROOT_LOADER` and `PROOT_TMP_DIR` before running proot.

## Our changes

The first commit on `proot/` imports Termux's archive unchanged, except that
`AGENTS.md`, `CLAUDE.md` (Termux's rules for contributions to their
repository) and its CI files are left out. Every change after it is a commit
of ours that says why it was made; `git log third_party/proot` lists them:

- seccomp: ioctl(2) requests, socket messages and prctl(2) options that
  proot doesn't handle run without stopping the process (GPU drivers issue
  thousands of ioctls per second, Firefox thousands of socket messages).
- fake_id0: file owners follow the fsuid, `/proc/PID/status` shows the faked
  ids, supplementary groups are emulated, and so is `prctl(PR_SET_KEEPCAPS)`:
  root daemons (polkit, aptkit) see who calls them, setpriv(1) works.
- fake_id0: stat(2) and the like are made when the syscall enters, one stop
  instead of two.
- tracee: a short poll for the next stop instead of sleeping in waitpid(2).
- syscall: clone3(2) is refused with ENOSYS, so the C library uses clone(2);
  some vendor kernels' clone3 ignores its arguments. Taken from
  [DroidNative's fork](https://github.com/DroidNative/proot) (c9c696310c37).

`talloc/` is unchanged; `talloc/replace.h` is ours. It stands in for Samba's
`lib/replace` and the `config.h` its build writes, so that `talloc.c` builds
on its own.

Termux builds proot with libandroid-shmem as well; that only serves
`--sysvipc`, which the app doesn't use, so it is left out.
