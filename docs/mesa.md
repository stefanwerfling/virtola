# Mesa in Virtola

Virtola builds Mesa three times, all from one release (26.1.6). This page says which
build uses which release and why, what each patch fixes, and what to test
when a version changes.

## Builds

| Build | Mesa | Runs | Produces | Why this release |
|---|---|---|---|---|
| `native/turnip` (machine) | 26.1.6 | in the machine | `libvulkan_virtola_turnip.so`, Vulkan for Adreno over KGSL | The release of Zink, so both come from one Mesa, as Mesa's CI tests them |
| `native/turnip` (Android) | 26.1.6 | in the app's X server | `libvirtola-turnip.so`, which the X server copies frames with (`hw/vfb/vfbgpu.c`) | Same source as the machine's build, built a second time for Android |
| `native/mesa` | 26.1.6 | in the machine, on Turnip only | Zink with GLX, EGL and GBM (`usr/local/lib/virtola/mesa/`) | Debian's version (trixie-backports 26.1.6-1~bpo13+1): the rest of Debian's Mesa stays installed and is used without Turnip (virgl, software rendering) |
| `native/xserver` | 26.1.6 (headers only) | — | Xvfb for Android (`libxvfb.so`) | Takes only GL and Vulkan headers from Mesa; the same release as Turnip, whose Android build it loads |

Debian's own `mesa-vulkan-drivers` (26.1.6) also contains a Turnip, but
only for the Linux kernel's msm driver, which phones do not have; machines
on Turnip use Virtola's through `VK_ICD_FILENAMES` (`GpuBridge.kt`).

All versions are pinned in the build scripts (`MESA=`), with the sources'
SHA-256 sums. Turnip's build needs glslang 12.2 or newer and Meson 1.7
or newer; it builds them itself when the host's are older.

## How the parts meet

```
program ── OpenGL ──> Zink 26.1.6 ── Vulkan API ──> Turnip 26.1.6 ── KGSL ──> GPU
                          │
                          └── X11 / DRI3 / Present ──> Xvfb (app) ── Vulkan API ──> Turnip 26.1.6 (Android)
```

Zink and Turnip meet only through the Vulkan API, but Zink also has
driver-specific paths keyed on the driver ID, written for the Turnip of
its own release; keep both at the same release (`MESA=` in
`native/turnip/build.sh` and `native/mesa/build.sh`).

## Patches

### Turnip (`native/turnip`)

| Patch | Lines | Fixes | Upstream |
|---|---|---|---|
| `wsi-sw-damage.patch` | +166 | Without MIT-SHM (machines have no SysV shared memory), Vulkan's X11 path sent whole windows; now only the damaged part | not reported |
| `bo-reuse.patch` | +135 | Debian's Zink allocates and frees two 4 MiB buffers per WebGL frame, past its own cache; each new buffer costs the kernel zeroing and mapping it (about 2 ms for 4 MiB), so freed memory is kept briefly and handed out again | not reported |
| `kgsl-display.patch` | +4 | With libdrm, Turnip offers `VK_KHR_display`, which its KGSL backend refused outright; now it finds no displays | not reported |
| `wsi-wait-gpu.patch` | +29 | Kernels before 6.0 cannot attach a render fence to a dma-buf, and Turnip on KGSL has no other implicit sync: the X server could read a frame the GPU was still drawing. WSI now waits for the GPU (in the present thread) | not reported; 26.1 still waits only on the software path |
| `gmem-store.patch` | +17 | Debian's Zink drops depth between the parts of a split render pass, which left stale tiles in Firefox; what a render pass drew in GMEM is now stored | not reported |
| `ubwc-flag-hint.patch` | +6 | `TP_UBWC_FLAG_HINT` is a GPU-wide register that Android's own driver also writes; Turnip cleared it on the a740, so after another GPU client ran, copies of UBWC images read zeros (WebGL `readPixels`, about every 30 s). It is now set as Android's driver 0676.79 on the S23 does; also adds the `break` after it that main already has | report drafted: `docs/upstream/mesa-turnip-a740-ubwc-flag-hint.md` |
| `ir3-shared-limit.patch` | +25 | A compute shader declaring more shared memory than the GPU has (48 KiB on the a740's 32 KiB; apps past `maxComputeSharedMemorySize`, e.g. emulators translating another GPU's shaders) made ir3 call `exit(1)` from `ir3_get_reg_independent_max_waves()`, ending the whole app. The compile now fails and `vkCreateComputePipelines` returns `VK_ERROR_UNKNOWN` | report drafted: `docs/upstream/mesa-ir3-shared-memory-exit.md` |
| `sparse-image2d.patch` | +7 | `sparseResidencyImage2D` needs A750's `ubwc_all_formats_compatible`, though a sparse resident image never has UBWC (`ubwc_possible()`); `VIRTOLA_TU_SPARSE_IMAGE2D=1` offers it on the a740 too, whose kgsl has virtual BOs. Opt-in until verified more widely: a Switch emulator (Lichii) binds only the used layers of 8192x8192x68 texture arrays with it, verified on the S23 (feature on, layers bound) | local, opt-in |

### Zink and Kopper (`native/mesa`, on 26.1.6)

| Patch | Lines | Fixes | Upstream |
|---|---|---|---|
| `zink-readback-deadlock.patch` | +30 | Reading an image another context wrote but did not flush waited without limit; Firefox's WebGL readback hung | report drafted: `docs/upstream/mesa-zink-readpixels-deadlock.md` |
| `kopper-pixmap-without-dri3.patch` | +11 | Without DRI3 in the X server, a compositor's window textures stayed empty | report drafted: `docs/upstream/mesa-kopper-pixmap-without-dri3.md` |
| `kopper-notify-msc-serial.patch` | +18 | `glXWaitForMscOML` missed its event when another thread used the X connection, and waited for good | report drafted: `docs/upstream/mesa-kopper-notify-msc-sequence.md` |

The patches have no headers of their own: the build scripts say in a
comment before each `patch` line why it is there, and the code each one
adds is commented with `Virtola:`.

## Turnip on 26.1

Turnip moved from 25.2.8 to 26.1.6 at the end of 2026. Three patches
applied as they were; two were ported:

- `bo-reuse.patch`: 26.1 moved allocation into `_tu_init_memory()`, which
  also handles lazily allocated memory. A BO is now taken from the cache
  before that helper, and only for plain memory (not lazy, exported,
  imported or for WSI); `tu_FreeMemory()` puts it back before
  `_tu_destroy_memory()`, which then skips it. Turnip's own reference
  counted memory (`tu_create_memory()`) never uses the cache.
- `wsi-wait-gpu.patch`: 26.1 signals `dma_buf_semaphore` in the submit and
  attaches it at present. Without explicit sync and without that semaphore
  (Linux < 6.0), WSI now waits as before.

Checked on the S23 (Adreno 740, Linux 5.15): the GPU probe, `glxgears`
(60 FPS with vsync, about 590 without), Cinnamon, VP9 in Firefox through
VA-API, and a WebGL page that allocates and frees 4 MiB per frame and
reads back a pixel (60 FPS).

That page read back zeros in about one of a few thousand frames, in
bursts, with 25.2.8 as well. The cause was Turnip clearing
`TP_UBWC_FLAG_HINT` while Android's driver sets it
(`ubwc-flag-hint.patch`). The right value depends on the phone's own
Adreno driver: it is known only for the S23 with driver 0676.79. So the
patch also lets `TU_UBWC_FLAG_HINT=0|1` override it, and the app finds
the value by trying (`UbwcHint.kt`): a machine runs
`virtola-gpu-probe --ubwc 300` in the background a minute after it
starts, which clears and reads back a pixel of a UBWC image as fast as
it can. With a wrong read the next start tries the next setting (Turnip's
default, hint on, hint off, `TU_DEBUG=noubwc`); once one passes it stays
until the GPU, kernel or Turnip changes. The hardware report shows it
(`gpu.measured.ubwc`).

## When a version changes

1. Rebuild: `native/turnip/build.sh`, `native/xserver/build.sh` and
   `native/mesa/build.sh`, all at the same release; Zink's must match
   Debian's version (see its build script).
2. Start a machine and read its hardware report
   (`/var/lib/virtola/hardware.json`, part `gpu`): `backend` must be
   `turnip`, and `measured.probe` (`virtola-gpu-probe`) must say `ok`
   with the new driver version.
3. On the phone, with the desktop shown:
   - Cinnamon's effects (window opening, the overview) run smoothly
     (Zink, Kopper, the X server's GPU copy);
   - a WebGL page in Firefox (`bo-reuse`, `zink-readback-deadlock`,
     `gmem-store`), no stale tiles while scrolling;
   - a page that clears and reads back a pixel every frame for some
     minutes (`ubwc-flag-hint`): no read of 0,0,0,0;
   - a video in Firefox with VA-API (DRI3 buffers from the decoder);
   - a window moved quickly over others (`wsi-sw-damage`,
     `wsi-wait-gpu`: no torn or half-drawn frames);
   - `glxgears -info` (its window must show on the phone, not only in
     Cinnamon's own screenshot) and `vkcube` if installed.
4. With the GPU turned off for the machine: the desktop still comes up
   (Debian's Mesa, software rendering).
