# kopper: texture_from_pixmap gives empty textures when the X server has no DRI3

## Summary

With Zink on X11 and an X server without DRI3 (e.g. Xvfb), GLX
texture_from_pixmap produces textures that are never filled. A compositor
such as Cinnamon (Muffin) then shows no window contents and no wallpaper,
only what it draws itself (the panel). The same session with llvmpipe in
the same X server shows everything.

## Cause

In `src/gallium/frontends/dri/kopper.c`, `kopper_allocate_textures()` first
tries to import the pixmap's buffer through DRI3
(`kopper_get_pixmap_buffer()` → `loader_dri3_get_pixmap_buffer()`). Without
DRI3 that returns NULL and an ordinary, empty resource is created instead.

The fallback that fills it with the pixmap's contents through X requests,
`kopper_update_tex_buffer()` → `drisw_update_tex_buffer()`, returns early
when `screen->has_dmabuf` is set:

```c
static void
kopper_update_tex_buffer(struct dri_drawable *drawable,
                         struct dri_context *ctx,
                         struct pipe_resource *res)
{
   struct dri_screen *screen = drawable->screen;
   if (!screen->loader.swrast || screen->has_dmabuf || drawable->is_window ||
       drawable->info.bos.sType != VK_STRUCTURE_TYPE_XCB_SURFACE_CREATE_INFO_KHR)
      return;
   drisw_update_tex_buffer(drawable, ctx, res);
}
```

(as in main; 26.1.6 has the same check without `loader.swrast`).

`has_dmabuf` is set in `dri_screen.c` from the driver's `caps.dmabuf`
alone. It says the driver could import a buffer, not that the X server
gave one. On any Vulkan driver with dma-buf import/export, the texture of
a pixmap on a DRI3-less server is never filled.

## Fix

Skip the fill only when the pixmap's buffer was actually imported, i.e.
`drawable->image` is set (`kopper_get_pixmap_buffer()` stores it there).
The fill needs the swrast loader, which the DRI3 and EGL kopper loaders
lack, so that check (on main already) has to stay; without it a failed
import there would now dereference NULL in `get_drawable_info()`
instead of leaving the texture empty. Against main (as of 2026-12-23):

```diff
--- a/src/gallium/frontends/dri/kopper.c
+++ b/src/gallium/frontends/dri/kopper.c
@@ -421,7 +421,7 @@
                          struct pipe_resource *res)
 {
    struct dri_screen *screen = drawable->screen;
-   if (!screen->loader.swrast || screen->has_dmabuf || drawable->is_window ||
+   if (!screen->loader.swrast || drawable->image || drawable->is_window ||
        drawable->info.bos.sType != VK_STRUCTURE_TYPE_XCB_SURFACE_CREATE_INFO_KHR)
       return;
    drisw_update_tex_buffer(drawable, ctx, res);
```

26.1.6 has no swrast check there; the same change for it is
`!screen->swrast_loader || drawable->image || ...` in place of
`screen->has_dmabuf || ...`.

Cost: where no buffer comes through DRI3, each bind now copies the
whole pixmap with GetImage (as llvmpipe does): on an X server without
DRI3 for every pixmap, and on one with DRI3 for a pixmap whose import
failed, since the fallback texture is kept and the import not retried.
Correct, but slow for large windows; before, such textures stayed empty.

Tested both ways: on Xvfb without DRI3 the desktop is complete; on an X
server with DRI3 nothing changes, since the import succeeds and
`drawable->image` is set.

## Environment

- Mesa 26.1.6-1~bpo13+1 (Debian 13 trixie-backports), and the same version
  built from source; Zink via `MESA_LOADER_DRIVER_OVERRIDE=zink`, GLX with
  `LIBGL_KOPPER_DRI2=1` (otherwise GLX refuses Zink without DRI3)
- Vulkan driver: Turnip on KGSL, Adreno 740 (Samsung S23 Ultra), with
  `MESA_VK_WSI_DEBUG=sw`. The guest runs in a proot container on Android,
  so this is not a stock setup, but the bug is in the frontend logic above
  and should show with any dma-buf capable Vulkan driver.
- X server: Debian's Xvfb 2:21.1.16-1.3+deb13u4 (no DRI3)
- Cinnamon 6.4.10-2+deb13u1 (full session, Muffin compositor)

## Steps

1. `Xvfb :1 -screen 0 1548x720x24 +extension RANDR &`
2. Start a Cinnamon session on `:1` with Zink:
   `MESA_LOADER_DRIVER_OVERRIDE=zink LIBGL_KOPPER_DRI2=1 cinnamon-session --session cinnamon`
3. Open a terminal.

Result: black desktop, invisible terminal (it is in the task bar), panel
drawn and updating. With `LIBGL_ALWAYS_SOFTWARE=1` (llvmpipe) instead of
Zink, wallpaper and windows are shown.

Notes for anyone reproducing:

- Xvfb's RandR mode has no timing, so Muffin warns
  `Invalid mode 1548x720 (nan)`. That is unrelated: with the mode's
  timing filled in (preloaded shim) the screen stays black.
- Some Mesa versions send `xcb_dri3_buffer_from_pixmap` even when the
  server lacks DRI3, and xcb then closes the connection. We intercept that
  call locally. If Cinnamon exits as soon as a window appears, that is a
  separate problem.
