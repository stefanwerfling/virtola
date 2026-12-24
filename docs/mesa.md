# Mesa in Virtola

Virtola builds Mesa three times, from two releases. This page says which
build uses which release and why, what each patch fixes, and what to test
when a version changes.

## Builds

| Build | Mesa | Runs | Produces | Why this release |
|---|---|---|---|---|
| `native/turnip` (machine) | 25.2.8 | in the machine | `libvulkan_virtola_turnip.so`, Vulkan for Adreno over KGSL | The release the patches were written and tested against; see [Moving Turnip to 26.1](#moving-turnip-to-261) |
| `native/turnip` (Android) | 25.2.8 | in the app's X server | `libvirtola-turnip.so`, which the X server copies frames with (`hw/vfb/vfbgpu.c`) | Same source as the machine's build, built a second time for Android |
| `native/mesa` | 26.1.6 | in the machine, on Turnip only | Zink with GLX, EGL and GBM (`usr/local/lib/virtola/mesa/`) | Debian's version (trixie-backports 26.1.6-1~bpo13+1): the rest of Debian's Mesa stays installed and is used without Turnip (virgl, software rendering) |
| `native/xserver` | 25.2.8 (headers only) | — | Xvfb for Android (`libxvfb.so`) | Takes only GL and Vulkan headers from Mesa; the same release as Turnip, whose Android build it loads |

Debian's own `mesa-vulkan-drivers` (26.1.6) also contains a Turnip, but
only for the Linux kernel's msm driver, which phones do not have; machines
on Turnip use Virtola's through `VK_ICD_FILENAMES` (`GpuBridge.kt`).

All versions are pinned in the build scripts (`MESA=`), with the sources'
SHA-256 sums.

## How the parts meet

```
program ── OpenGL ──> Zink 26.1.6 ── Vulkan API ──> Turnip 25.2.8 ── KGSL ──> GPU
                          │
                          └── X11 / DRI3 / Present ──> Xvfb (app) ── Vulkan API ──> Turnip 25.2.8 (Android)
```

Zink and Turnip meet only through the Vulkan API, which is stable across
releases: Zink asks for extensions and features and uses what Turnip
offers. That makes the mix work, but Mesa's own CI tests Zink only with a
Turnip of the same release. Zink also has driver-specific paths keyed on
the driver ID, written for the Turnip of its own release.

## Patches

### Turnip (`native/turnip`, on 25.2.8)

| Patch | Lines | Fixes | On 26.1.6 | Upstream |
|---|---|---|---|---|
| `wsi-sw-damage.patch` | +166 | Without MIT-SHM (machines have no SysV shared memory), Vulkan's X11 path sent whole windows; now only the damaged part | applies | not reported |
| `bo-reuse.patch` | +135 | Debian's Zink allocates and frees two 4 MiB buffers per WebGL frame, past its own cache; each new buffer costs the kernel zeroing and mapping it (about 2 ms for 4 MiB), so freed memory is kept briefly and handed out again | 2 of 6 hunks fail: allocation moved into a helper (with sparse memory) | not reported |
| `kgsl-display.patch` | +4 | With libdrm, Turnip offers `VK_KHR_display`, which its KGSL backend refused outright; now it finds no displays | applies | not reported |
| `wsi-wait-gpu.patch` | +29 | Kernels before 6.0 cannot attach a render fence to a dma-buf, and Turnip on KGSL has no other implicit sync: the X server could read a frame the GPU was still drawing. WSI now waits for the GPU (in the present thread) | 1 of 3 hunks fails: the code was restructured (`dma_buf_semaphore`), the problem is not fixed upstream (only the software path waits) | not reported |
| `gmem-store.patch` | +17 | Debian's Zink drops depth between the parts of a split render pass, which left stale tiles in Firefox; what a render pass drew in GMEM is now stored | applies | not reported |

### Zink and Kopper (`native/mesa`, on 26.1.6)

| Patch | Lines | Fixes | Upstream |
|---|---|---|---|
| `zink-readback-deadlock.patch` | +30 | Reading an image another context wrote but did not flush waited without limit; Firefox's WebGL readback hung | report drafted: `docs/upstream/mesa-zink-readpixels-deadlock.md` |
| `kopper-pixmap-without-dri3.patch` | +11 | Without DRI3 in the X server, a compositor's window textures stayed empty | report drafted: `docs/upstream/mesa-kopper-pixmap-without-dri3.md` |
| `kopper-notify-msc-serial.patch` | +18 | `glXWaitForMscOML` missed its event when another thread used the X connection, and waited for good | report drafted: `docs/upstream/mesa-kopper-notify-msc-sequence.md` |

The patches have no headers of their own: the build scripts say in a
comment before each `patch` line why it is there, and the code each one
adds is commented with `Virtola:`.

## Moving Turnip to 26.1

Checked against a clean Mesa 26.1.6 tree (`patch --dry-run`): three of
the five Turnip patches apply as they are; `bo-reuse.patch` and
`wsi-wait-gpu.patch` need porting to restructured code, but neither
problem is fixed upstream, so both are still needed.

What moving would bring: one Mesa release instead of two, Zink and
Turnip from the same release (as Mesa's CI tests them), and Turnip's
fixes since 25.2. What it costs: porting the two patches, rebuilding
Turnip twice (machine and Android) and the X server against the new
headers, and the tests below.

## When a version changes

1. Rebuild: `native/turnip/build.sh`, `native/xserver/build.sh` (Turnip
   changed), `native/mesa/build.sh` (Zink changed; it must match
   Debian's version, see its build script).
2. Start a machine and read its hardware report
   (`/var/lib/virtola/hardware.json`, part `gpu`): `backend` must be
   `turnip`, and `measured.probe` (`virtola-gpu-probe`) must say `ok`
   with the new driver version.
3. On the phone, with the desktop shown:
   - Cinnamon's effects (window opening, the overview) run smoothly
     (Zink, Kopper, the X server's GPU copy);
   - a WebGL page in Firefox (`bo-reuse`, `zink-readback-deadlock`,
     `gmem-store`), no stale tiles while scrolling;
   - a video in Firefox with VA-API (DRI3 buffers from the decoder);
   - a window moved quickly over others (`wsi-sw-damage`,
     `wsi-wait-gpu`: no torn or half-drawn frames);
   - `glxgears -info` and `vkcube` if installed.
4. With the GPU turned off for the machine: the desktop still comes up
   (Debian's Mesa, software rendering).
