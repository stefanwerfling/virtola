# kopper: glXWaitForMscOML can wait forever, because the CompleteNotify is matched by sequence number

## Summary

With Zink on X11 (kopper), `kopperGetSyncValues()` sometimes never
returns. It sends `PresentNotifyMSC` and then waits for a
`PresentCompleteNotify` event whose `full_sequence` equals the
request's sequence number. But the event's sequence number is not the
request's. The X server stamps it with the last request it read from the
client's connection *when the event is sent*. If any other request goes out
on that connection between the `NotifyMSC` and its completion, the event is
skipped as "not ours". No further event comes, so the thread blocks in
`xcb_wait_for_special_event()` for good.

The Vulkan WSI shares the GL client's connection (kopper hands
`XGetXCBConnection(dpy)` to `vkCreateXcbSurfaceKHR`), and its present thread
sends `PresentPixmap` requests asynchronously, so this happens in practice.

Seen as: Cinnamon (Muffin) starting on a black screen and never drawing,
in about every second start. The main thread is blocked in
`glXWaitForMscOML` → `kopperGetSyncValues` → `xcb_wait_for_special_event`.

## Environment

- Mesa 26.1.6 (Debian trixie-backports version), built from source with
  two unrelated local patches; Zink + GLX through kopper on Turnip (Adreno
  740, Samsung S23 Ultra). The guest runs in a proot container on Android,
  so this is not a stock setup, but the bug is in kopper's X11 code and does
  not depend on the Vulkan driver.
- X server: Debian's Xvfb 2:21.1.16-1.3+deb13u4 (no DRI3; Present with its
  simulated vblank)
- Cinnamon 6.4.10, Muffin (libmuffin0t64) 6.4.1, libxcb 1.17.0
- Mesa main as of 2026-12-25 (31ffcd5c) has the same code; the patch below
  applies to it as is.

## Steps

1. Start a Cinnamon session (`cinnamon-session --session cinnamon`) on Xvfb
   with Zink as the GL driver.
2. Repeat. In our runs, 3 of 5 starts stayed black (only the cursor), and
   Cinnamon then took no CPU and did not answer `org.Cinnamon.Eval` on D-Bus.

## Analysis

Cinnamon's main thread, from `/proc/<pid>/syscall` and a scan of its stack:

```
ppoll(fds={fd=<X connection>, POLLIN}, nfds=1, timeout=NULL)
libxcb.so.1                     (xcb_wait_for_special_event)
libgallium-26.1.6.so            kopperGetSyncValues
libGLX_mesa.so.0                glXWaitForMscOML (-> kopperWaitForMSC)
libmuffin-cogl-0.so.0           (onscreen swap)
libmuffin-clutter-0.so.0        (frame clock dispatch)
libglib-2.0.so.0                (main loop)
```

The code (main, `src/gallium/frontends/dri/kopper.c`):

```c
   xcb_void_cookie_t cookie =
      xcb_present_notify_msc(conn, xcb->window, 0, target_msc, divisor, remainder);
   ...
   while ((event = xcb_wait_for_special_event(conn, drawable->special_event)) != NULL) {
      ...
         if (ce->kind == XCB_PRESENT_COMPLETE_KIND_NOTIFY_MSC) {
            ...
            if (event->full_sequence != cookie.sequence) {
               free(event);
               continue;
            }
```

In the X server, Present's events are written with
`WriteEventsToClient()`, which sets `sequenceNumber = pClient->sequence`
(dix/events.c). That is the sequence of the request the server read last,
not the request that caused the event. `NotifyMSC` with a divisor (Muffin
uses one) completes at a later vblank (present.c, `present_get_target_msc`:
`target_msc += divisor` if it is not in the future). If the WSI present
thread sends a `PresentPixmap` of the previous frame in the meantime, the
`CompleteNotify` carries that request's sequence number.

We confirmed this from the server side as well. Our own X server (a
patched Xvfb) completes `NotifyMSC` immediately, at the request itself, so
the sequence numbers always match, and with it we never saw the hang.
Only Debian's unmodified Xvfb hung.

## Fix

Give the request a serial of its own and match on that, as
`loader_dri3_wait_for_msc()` does with `send_msc_serial`. Against main:

```diff
--- a/src/gallium/frontends/dri/kopper.c
+++ b/src/gallium/frontends/dri/kopper.c
@@ -583,8 +583,9 @@
 
    xcb_present_select_input(conn, drawable->present_eid, xcb->window,
                             XCB_PRESENT_EVENT_MASK_COMPLETE_NOTIFY);
-   xcb_void_cookie_t cookie =
-      xcb_present_notify_msc(conn, xcb->window, 0, target_msc, divisor, remainder);
+   static uint32_t last_serial;
+   uint32_t serial = p_atomic_inc_return(&last_serial);
+   xcb_present_notify_msc(conn, xcb->window, serial, target_msc, divisor, remainder);
 
    xcb_generic_event_t *event;
    int ret = 0;
@@ -598,15 +599,15 @@
             (xcb_present_complete_notify_event_t *) event;
 
          if (ce->kind == XCB_PRESENT_COMPLETE_KIND_NOTIFY_MSC) {
-            *ust = ce->ust;
-            *msc = ce->msc;
-            *sbc = ce->serial;
-
-            if (event->full_sequence != cookie.sequence) {
+            if (ce->serial != serial) {
                free(event);
                continue;
             }
 
+            *ust = ce->ust;
+            *msc = ce->msc;
+            *sbc = 0;
+
             ret = 1;
             free(event);
             break;
```

Notes:

- `*sbc` was `ce->serial`, i.e. always the 0 that was sent; the patch keeps
  reporting 0. Kopper does not count swaps here. Returning a real swap
  count would be a separate change.
- A process-wide counter is enough. The serial only has to be unique
  among the requests whose events reach this drawable's event queue, and
  it never repeats in practice (32 bits).
- The other `CompleteNotify` events in the queue (kind `PIXMAP`, from WSI
  presents of the same window) were already skipped by the `kind` check.

With this patch on 26.1.6 (same hunk), 14 of 14 Cinnamon starts on Debian's
Xvfb were drawn, against 2 of 5 without it. Sessions on our X server
behave as before.
