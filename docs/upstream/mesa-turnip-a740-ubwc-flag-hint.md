# turnip: copies of UBWC images read zeros on an a740 whose Android driver sets TP_UBWC_FLAG_HINT

## Summary

On a Samsung Galaxy S23 (Adreno 740, KGSL), Turnip clears
`TPL1_DBG_ECO_CNTL1.TP_UBWC_FLAG_HINT`
(`enable_tp_ubwc_flag_hint = False` for `FD740`, d853443a). The register
is GPU-wide and not saved per context, and the phone's own Adreno driver
also runs on the GPU. When a client of that driver has run, it is set
again. Turnip copies a UBWC image read entirely 0,0,0,0 every so often
after that. Typical victims are `glReadPixels` through Zink and so WebGL
in Firefox. With the hint set, as on the other a7xx gen2 GPUs, the zeros
are gone.

The comment on d853443a says most a740 devices ship blob v6xx, which
does not set the hint. This phone ships blob **0676.79** (built 07/27/26),
a v6xx, and from the results below it does set it. Which value is right
seems to depend on the system's driver, not on the GPU.

## Environment

- Samsung Galaxy S23 (SM-S918B), Adreno 740 v2 (chip id 0x43050a01),
  Linux 5.15.197-android13, Android's Adreno driver 0676.79 (Vulkan and
  GLES, from logcat).
- Turnip 26.1.6 on KGSL, with Zink 26.1.6 on top for OpenGL, in a Debian
  arm64 userland (proot container in an Android app, so not a stock setup;
  GPU access is plain `/dev/kgsl-3d0`).
- Mesa main as of 2026-12-25 (31ffcd5c) has the same device entry.
  `fd_dev_info` for `FD740` is unchanged, and the missing `break` after the
  `TPL1_DBG_ECO_CNTL1` case that 26.1.6 still had is already fixed on main.

## Steps

Any program that clears or draws a UBWC color image and then copies it to
a buffer shows it. The smallest one we have: an EGL pbuffer context
(GLES 3), a 1024x1024 `GL_RGBA8` texture in an FBO, and in a loop
`glClear` followed by `glReadPixels(500, 500, 1, 1)`. A read of
0,0,0,0 instead of the clear color is a failure. The same happens with a
full-screen draw after the clear, and with a depth attachment.

With Turnip's default, about 1 read in 3,000 to 30,000 fails. Rather than
failing at random, the failures fall on a grid of about 30 s, from some
client of Android's driver that runs at that rate on the phone (we did
not identify it), and sometimes come in bursts of 20 to 40 in a row.

## Results

All on the same phone, `TU_UBWC_HINT` being a local test switch that
forced the hint on:

| Setting | Failed reads |
|---|---|
| default (hint cleared) | 45 / 142,625 and 4 / 139,863 (5 min each) |
| hint set | 0 / 142,247 and 0 / 139,518 (5 min each) |
| `TU_DEBUG=noubwc` | 0 / 110,686 (5 min) |
| default, Firefox WebGL at 60 fps | 13 / 53,826 (15 min) |
| hint set, Firefox WebGL at 60 fps | 0 / 53,625 and 0 / 53,597 (15 min each) |
| hint set (patched build), glread | 0 / 282,855 (10 min) |

Things that did **not** help with the hint cleared, which together point
at the register rather than at synchronization:

- `TU_DEBUG=flushall,syncdraw`: 13 + 7 failures vs 8 + 11 without it
  (10 min each).
- `TU_DEBUG=sysmem` and `TU_DEBUG=gmem`: failures with both.
- Copying with the 3D path (`r3d_ops`) instead of `r2d_ops` in
  `tu_copy_image_to_buffer()`.
- Idle pauses of 0.3 s every 500 frames, which let the GPU change power
  state: no more failures than without.

In Zink we checked that the copy's batch had completed, that the staging
buffer is coherent, and that the zeros were still there after 2 ms and
after cleaning the CPU cache. The GPU really wrote zeros, and a second
copy of the same image right afterwards was correct.

a6xx.xml already describes this: "if BLIT_OP_SCALE is done with this bit
set and if other blit is done without it - UBWC image may be copied
incorrectly."

## Fix

What we ship, against 26.1.6 (applies to main with an offset):

```diff
--- a/src/freedreno/common/freedreno_devices.py
+++ b/src/freedreno/common/freedreno_devices.py
@@ -1104,7 +1104,7 @@
         GPUId(chip_id=0xffff43050c01, name="Adreno X1-85"),
     ], A6xxGPUInfo(
         CHIP.A7XX,
-        [a7xx_base, a7xx_gen2],
+        [a7xx_base, a7xx_gen2, GPUProps(enable_tp_ubwc_flag_hint = True)],
         num_ccu = 6,
         tile_align_w = 96,
         tile_align_h = 32,
```

That only moves the problem to devices whose driver clears the hint, if
d853443a's observation still holds for some of them. Since the right
value is the one the system's driver uses, a few ideas, none tried:

- an override (environment or driconf) so that a distribution or app can
  match the system's driver. We now ship one, `TU_UBWC_FLAG_HINT=0|1`,
  and test which value works on the phone: a Vulkan program clears a
  1024x1024 RGBA8 image (render pass, so it is UBWC) and copies one pixel
  to a buffer, for 5 minutes, while the desktop runs. On the S23, hint
  set: 0 / 418,894 wrong reads; hint cleared: 12 / 361,116 and
  43 / 437,738, again on the 30 s grid; `TU_DEBUG=noubwc`: 0 / 367,241;
- finding out how the value interacts with KGSL's context switches. We
  have not checked when Turnip's init registers are written again
  relative to other contexts, nor whether the image is compressed with
  one setting and read with the other;
- checking which hint the blob versions newer than the one d853443a was
  based on use, and changing the default to match them.
