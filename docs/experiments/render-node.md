# Experiment: a DRM render node for machines (not adopted)

`render-node.patch` (against 5ae65ee) gives machines on Turnip a render node,
so that Mesa reports a hardware EGL device and Firefox shares WebGL and
video frames as dma-bufs instead of reading them back.

## How it works

- Android does not let apps open the phone's own `/dev/dri` nodes (SELinux,
  `graphics_device`), so the machine gets its own node:
  `/dev/dri/renderD<minor>` is a symlink to `/dev/kgsl-3d0`, and
  `/sys/dev/char/<major>:<minor>/device/` holds what libdrm reads: a `drm`
  folder, a `subsystem` link ending in `platform`, and a `uevent` with device
  tree names. proot binds both (GpuBridge.renderNode()).
- XServer in the app answers DRI3Open with that device (`VFB_DRI3_DEVICE`),
  so Mesa gets a device fd.
- `LIBGL_KOPPER_DRI2=1` only applies without DRI3: with it, EGL reports a
  software device.
- Zink needs no Turnip change: it only matches devices by number when the
  major is below 255 (kgsl is 482), and otherwise takes the only Vulkan
  device. Turnip's WSI finds the X server on the same device.
- Zink logs `failed drmPrimeFDToHandle` for every GBM buffer (KGSL knows no
  DRM ioctls); harmless, but would need silencing.

Result on the S23: Firefox's glxtest reports `DRM_RENDERDEVICE
/dev/dri/renderD0`, about:support shows `DMABUF_WEBGL` available, GBM
allocates and exports dma-bufs through Zink, and the desktop works.

## Measurements (S23, 2026-12-22)

CPU ms per second, same machine and procedure for both, old = without the
render node.

WebGL Aquarium, 500 fish (Firefox main and first child process only):

| | Firefox | Cinnamon | fps |
|---|---|---|---|
| old | ~740 | ~175 | ~50 |
| new | ~790 | ~200 | ~52 |

The readback disappears (libc's share of Firefox's cycles 16.6 % → 10.8 %),
but Mesa does more work and Cinnamon more as well.

Big Buck Bunny 720p VP9 (fresh start, 30 s in, 6 × 10 s, all processes):

| | Firefox main | decoder | other | Cinnamon | X server |
|---|---|---|---|---|---|
| old | 426 | 429 | 40 | 206 | 72 |
| new | 417 | 418 | 45 | 225 | 79 |

No hardware video decoding exists, so decoded frames are uploaded either
way.

Firefox's window edge bug (part of the window left unpainted after start,
by as much as the window's position) is the same on both paths.

## Why it was not adopted

No net gain in either case, slightly more CPU in total. Worth another look
if hardware video decoding (VA-API on top of Turnip) or a zero-copy path for
the compositor ever exists; then the dma-buf path would avoid real copies.
