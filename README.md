# Virtola

A Linux desktop on an Android phone, without root. Virtola downloads Debian
(arm64), sets up a Cinnamon desktop with Linux Mint's own tools and themes
(from LMDE 7, which is built on Debian 13) and shows it in
the app, full screen or on an external display (Samsung DeX).

Machines run as containers with [proot](https://github.com/termux/proot)
directly on the phone's kernel: no virtual machine, no emulation, so programs
run at close to native speed.

> **Read [Security](#security) before you install software you do not trust.
> A Virtola machine is not a sandbox.**

## Features

- Templates to set machines up from: Linux Mint (Cinnamon) comes with the
  app; others, such as Debian minimal (Xfce), come from a signed template
  list or a template file (see [docs/templates.md](docs/templates.md))
- Several machines side by side, each with its own number of cores, and a
  memory and disk size Virtola warns about (see [Machine limits](#machine-limits))
- Desktop with touch, mouse and keyboard: zoom and move with two fingers or
  the floating tool button, the phone's keyboard with a row of extra keys
  (Esc, Tab, Ctrl, Alt, arrows, F1–F12)
- 3D graphics on the phone's GPU: Vulkan (Turnip) with OpenGL on it (Zink)
  on Adreno GPUs, checked before a machine boots (`virtola-gpu-probe`);
  elsewhere, or if Turnip does not work, OpenGL through virglrenderer
- Sound and microphone, the phone's cameras as `/dev/video0` and `/dev/video1`,
  USB devices and serial ports shared from Android
- Game controllers paired with the phone as Xbox 360 pads at
  `/dev/input/event100` and up (not yet tried with a real controller)
- The phone's shared storage in the machine at `/mnt/android` (can be turned off)
- Files and links shared from other apps arrive in the machine
- Lock a machine with fingerprint, face or the screen lock; encrypt its home
  folders with a password
- Export a machine to a single file and import it on another phone
- System information tools (Mint's System Information, `inxi`, `lspci`,
  `lsblk`) see the phone: maker and model, its bootloader as BIOS, the SoC,
  the Adreno GPU as a PCI display controller, and its storage as one disk.
  Android hides this from apps, so Virtola makes these files from what
  Android does tell (`/sys/class/dmi/id`, `/sys/bus/pci`, `/sys/block`,
  `/proc/cpuinfo`); no serial numbers or other IDs.

## Requirements

- An arm64 Android phone; developed and tested on a Samsung Galaxy S21 Ultra
  with Android 15
- About 4 GB free space for a desktop machine, plus what you install
- An internet connection during setup (the Debian image comes from
  [linuxcontainers.org](https://images.linuxcontainers.org/) and is checked
  against its SHA-256 sum; packages come from Debian's and Linux Mint's
  signed repositories)

## Known limitations

- No Flatpak: bubblewrap, which runs every Flatpak app, fails in a proot
  machine, so Flatpak is not installed and the Software Manager offers
  Debian's packages only.
- Mint's own apps built for a processor (Xed, Xreader, Xviewer, Pix,
  Warpinator, Hypnotix) are missing: Mint builds them for amd64 only.
  Debian's counterparts (gedit, Evince, Eye of GNOME, gThumb) work.
- Software Sources picks Mint's mirror only. Debian's sources stay in
  `/etc/apt/sources.list`, limited to arm64; its "Base" mirror has no
  effect.

## Building

```sh
native/build.sh          # libraries preloaded into machines (needs the Android NDK)
flutter build apk --debug   # or: flutter run
```

Release builds need a signing key in `android/key.properties` (`storeFile`,
`storePassword`, `keyAlias`, `keyPassword`; never committed) and stop
without one. A release build for your own phones only:
`flutter build apk -P virtola.debugSignedRelease=true` (also for
`flutter run --release`); it carries the debug key and must not be
published.

### Tests

`tests/run.sh` runs every test that needs no phone, as CI does on each push
(`.github/workflows/ci.yml`; needs `dbus-daemon`, `python3-gi` and a C
compiler besides Flutter):

| Part | Where | What |
|---|---|---|
| Flutter app | `test/` | Machine list, settings, start and stop (`flutter test`) |
| Android side | `android/app/src/test/` | Archive import checks, home encryption, core limits (`./gradlew :app:testDebugUnitTest`) |
| Guest scripts | `tests/guest/` | The notification server and the GeoClue stand-in, against a private D-Bus daemon and a fake app socket |
| Native helpers | `tests/native/` | The VA-API driver's Exp-Golomb and emulation prevention code, with sanitizers |

The GPU (Turnip, virgl), video decoding, camera, sound and USB need the
phone and are not covered by these tests.

[`docs/mesa.md`](docs/mesa.md) lists the Mesa builds (Turnip, Zink, the X
server's headers), their versions, the patches on them and what to test
when a version changes.

`third_party/proot/` describes the bundled proot binaries and their licenses.
`termux-setup/` is the earlier approach with Termux and Termux:X11, kept for
reference.

## Security

### proot is not a security boundary

proot fakes a Linux system for the programs in a machine: it intercepts their
system calls with `ptrace` and rewrites file paths so they see the machine's
files as `/`. Programs in a machine **run as the Virtola app itself**, as the
same Android user with the same rights. "root" in a machine is a fake: it can
change the machine's files, nothing more.

This keeps the rest of the phone safe — Android's app sandbox still applies.
It does **not** keep things apart *inside* Virtola. A malicious or
compromised program in a machine can:

- read and change **every machine's files**, including other machines' home
  folders while they run (decrypted)
- read and change Virtola's own data and settings
- get around proot (for example with statically linked programs or system
  calls proot does not handle) and run directly as the app
- use everything Virtola was allowed to use: the network, and — once you
  granted them — the microphone, the cameras, shared USB devices and, with
  "All files access", **all of the phone's shared storage** (photos,
  downloads, documents)

What it cannot do is reach other apps' private data or the Android system
beyond what Virtola itself may do.

**So:** treat all machines in Virtola as one trust zone. Install software in
a machine only if you would also trust it with the permissions you gave
Virtola. For untrusted code, use a real virtual machine (for example Android's
Virtualization Framework on phones that offer it) instead.

### Machine limits

Android gives apps no control groups, so of a machine's three limits only the
cores are enforced:

| Limit | Enforced? | How |
|---|---|---|
| Cores | Yes | The machine's processes run on that many of the phone's cores (the fastest), as their CPU affinity; programs in the machine see that many (`nproc`). Android moving Virtola between foreground and background makes the kernel drop the affinity; Virtola sets it again within about two seconds. Should Android put Virtola among background apps (its foreground service normally prevents that), it allows only the small cores, and the machine gets those. |
| Memory | No, watched | Virtola measures what the machine's processes use (PSS) and shows a notification when it goes over the limit. Nothing is stopped; Android itself ends the machine if the phone runs out of memory. Programs in the machine see the phone's whole memory (`/proc/meminfo`). |
| Disk | No, watched | Virtola measures the machine's folder and shows a notification when it grows past the limit. Nothing is refused. |

Virtola's own helpers (the X server, the GPU and device bridges) do not count
towards a machine's cores or memory. The machine's hardware report
(`/var/lib/virtola/hardware.json`, part `limits`) shows which cores it got and
whether a limit was crossed.

### What the protections do and do not cover

| Protection | Covers | Does not cover |
|---|---|---|
| Machine lock (fingerprint, face, screen lock) | Someone with your unlocked phone opening a machine's desktop in the app | Programs in other machines; anyone with app-data access (root, backups made with debugging tools) |
| Encrypted home folders (AES-256-GCM, password or biometric key) | `/home` and `/root` of a **stopped** machine on a lost or rooted phone, and in exports | A **running** machine: its files are decrypted on disk until it stops; the rest of the machine (`/usr`, `/etc`, `/opt`, …) is never encrypted |
| Shared storage switch | Keeps `/mnt/android` out of a machine | Programs reading shared storage through proot escapes while Virtola has "All files access"; revoke that permission in Android's settings to be sure |
| Import checks | Archives that write outside the machine (`..`, absolute paths, symlinks, hardlinks) or fill the disk | A machine whose *contents* are malicious: importing a machine means trusting whoever made it |

### Downloads

- The Debian image is verified against the `SHA256SUMS` of the build it comes
  from, over HTTPS.
- Debian packages are verified by `apt` with Debian's signing keys.
- Linux Mint's packages come from LMDE 7's repository and are verified by
  `apt` with Mint's signing key. That key comes from `linuxmint-keyring`,
  pinned by its SHA-256 in `templates/mint/provision.sh`. Mint
  has no arm64 packages: only its architecture independent ones are
  installed, and apt is pinned never to install an amd64 package.

- Templates from the template list are accepted only when the list's
  signature (ECDSA P-256, key built into the app) holds, and each script
  only with the checksum the list gives. Template files loaded by hand are
  not signed; the app warns before storing one.

### Reporting a problem

Please report security problems privately to the maintainer instead of in a
public issue.

## License

[MIT](LICENSE). proot and talloc, whose sources are in
[third_party](third_party), have their own licenses, listed in
[third_party/README.md](third_party/README.md).
