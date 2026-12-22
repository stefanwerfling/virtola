# zink: glReadPixels hangs forever in zink_batch_usage_unflushed_wait (Firefox WebGL)

## Summary

Firefox (WebGL, hardware WebRender) on Zink hangs after a few minutes of
running the WebGL Aquarium. The WebGL thread blocks in
`zink_batch_usage_unflushed_wait()`, in the multi-context branch, which waits
without a timeout until another context flushes its batch. The other GL
threads in the process sit idle in Firefox's event loop, so that batch is
never flushed and the WebGL thread never wakes up.

## Environment

- Mesa 26.1.6-1~bpo13+1 (Debian 13 trixie-backports), Zink via
  `MESA_LOADER_DRIVER_OVERRIDE=zink`, EGL (`libEGL_mesa`) and GLX
- Vulkan driver: Turnip (Mesa 25.2.8) on KGSL, Adreno 740 (Samsung S23 Ultra),
  built from source with a few local patches (KGSL display, WSI and memory
  patches; none in the GL path). The guest runs in a proot container on
  Android, so this is not a stock setup; the hang itself is CPU-side in Zink.
- X server: Xvfb 21.1 with DRI3 and Present
- Firefox ESR 153.9.0esr-1~deb13u1 with `MOZ_ACCELERATED=1 MOZ_WEBRENDER=1`
  (Firefox disables glthread itself)
- No DRM render node is available, so Firefox reads WebGL frames back with
  `glReadPixels` instead of sharing them as DMABufs.

## Steps

1. Open https://webglsamples.org/aquarium/aquarium.html with 500 fish
   (runs at ~55 fps).
2. Leave it running. After about 5 minutes the page stopped updating. Around
   that time the desktop showing the X screen was not visible for a moment;
   I cannot tell if that triggered it.

Firefox then uses no CPU; the rest of the desktop keeps working. I have seen
it once so far and have no reliable way to reproduce it.

## Thread states

All threads are in `futex` waits. The stacks below come from scanning the
thread stacks for return addresses (gdb could not attach: the process is
already traced by proot), so only the innermost frames are certain. Mesa and
glibc frames were symbolized with the debug info from debuginfod.debian.net;
Firefox's libxul has no debug info there.

WebGL thread (`CanvasRenderer`), blocked:

```
__futex_abstimed_wait_common
__pthread_cond_wait_common
cnd_wait
zink_batch_usage_unflushed_wait      <- multi-context branch
batch_usage_wait
zink_transfer_copy_bufimage
_tc_sync
_mesa_map_renderbuffer
readpixels_memcpy
st_ReadPixels
read_pixels
libxul.so
```

`Renderer` (WebRender) and `Compositor` have identical stacks: a condition
wait inside libxul's thread event loop, i.e. idle, not blocked in Mesa.

Zink's threads (`gdrv0` = threaded-context driver thread, `zfq0` = flush
queue) wait for work in `util_queue_thread_func`. The Vulkan WSI threads
wait for Present events, as expected when nothing is presented.

## Analysis

`zink_batch_usage_unflushed_wait()` (zink_batch.c) handles a resource whose
last use is in a batch that has not been flushed yet. If that batch belongs
to the calling context it flushes it; otherwise (multi-context) it waits on
`u->flush` until the owning context flushes:

```c
} else { //multi-context
   mtx_lock(&u->mtx);
   if (trywait) {
      ...
   } else {
      while (u->unflushed)
         u_cnd_monotonic_wait(&u->flush, &u->mtx);
   }
   mtx_unlock(&u->mtx);
}
```

`batch_usage_wait()` from the transfer path calls it with `trywait = false`,
so the wait has no timeout. Here the owning context belongs to an idle
thread that does no further GL work until the WebGL frame arrives, so it
never flushes. This looks like the pattern handled for buffer mapping in
!19141 ("zink: handle broken resource mapping deadlocks"), reached here
through `glReadPixels` → `_tc_sync` → transfer.

I could not determine which context owns the unflushed batch (WebRender's
context or another one Firefox created on the WebGL thread).

## Possible fix

Avoid waiting on another context's unflushed batch without a bound: for
example, let the waiting context ask the owner to flush (or flush it on
its behalf), or fall back to a bounded wait and then a stall/copy, as !19141
does for mapping.
