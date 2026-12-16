# Bundled proot binaries

`android/app/src/main/jniLibs/arm64-v8a/` contains prebuilt aarch64 binaries
from the [Termux package repository](https://packages.termux.dev/apt/termux-main/).
They are shipped as `lib*.so` so Android extracts them to `nativeLibraryDir`,
the only app location it allows executing from.

| File in APK | Termux package | Original path | License |
|---|---|---|---|
| `libproot.so` | proot 5.1.107.105 | `bin/proot` | GPL-2.0 |
| `libproot-loader.so` | proot 5.1.107.105 | `libexec/proot/loader` | GPL-2.0 |
| `libtalloc.so` | libtalloc 2.5.0 | `lib/libtalloc.so.2.5.0` | LGPL-3.0 |
| `libandroid-shmem.so` | libandroid-shmem 0.7 | `lib/libandroid-shmem.so` | BSD-3-Clause |

Sources: https://github.com/termux/proot, https://github.com/termux/termux-packages

## Modification

`libproot.so`: the `DT_NEEDED` entry `libtalloc.so.2` was byte-patched to
`libtalloc.so` (null padded), because the APK only packages files named
`lib*.so`. No other changes.

```python
d = open('proot', 'rb').read()
open('libproot.so', 'wb').write(d.replace(b'libtalloc.so.2\x00', b'libtalloc.so\x00\x00\x00'))
```

## Runtime

`ContainerRuntime.kt` sets `PROOT_LOADER`, `PROOT_TMP_DIR` and
`LD_LIBRARY_PATH` before running proot.
