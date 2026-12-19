// Works around a Muffin bug that redraws some windows five times a second
// while nothing changes (Muffin 6.4, src/compositor/meta-shaped-texture.c).
//
// Muffin keeps scaled-down copies (mipmaps) of each window, rebuilt once the
// window has not changed for 200 ms. A window that changed only before
// Muffin started showing it, as the desktop's icons do, counts as never
// changed: Muffin then waits 200 ms, redraws it, and waits again, forever.
// Each redraw costs a full copy of the window on the way to the phone.
//
// Mipmaps stay off for a window until its first change that Muffin sees,
// after which Muffin's own timing works.
const GObject = imports.gi.GObject;

let windowCreated = 0;

// The window's MetaSurfaceActor; its type is not in Muffin's typelib.
function surfaceOf(actor) {
    return actor.get_children().find(
        child => GObject.signal_lookup("repaint-scheduled", child.constructor.$gtype)) || null;
}

function watch(actor) {
    if (!actor || actor._virtolaWatched) return;
    let texture = actor.get_texture();
    let surface = surfaceOf(actor);
    if (!texture || !surface) return;
    actor._virtolaWatched = true;
    texture.set_create_mipmaps(false);
    let id = surface.connect("repaint-scheduled", () => {
        surface.disconnect(id);
        texture.set_create_mipmaps(true);
    });
}

function init(metadata) {}

function enable() {
    global.get_window_actors().forEach(watch);
    windowCreated = global.display.connect("window-created",
        (display, window) => watch(window.get_compositor_private()));
}

function disable() {
    if (windowCreated) global.display.disconnect(windowCreated);
    windowCreated = 0;
}
