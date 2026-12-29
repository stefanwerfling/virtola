# Templates

A template is what a machine is set up from: an image from
linuxcontainers.org (`baseImage`, e.g. `debian/trixie`) and a provisioning
script run in it as root. Linux Mint comes with the app
(`android/app/src/main/assets/provision.sh`); others are downloaded from the
template catalog first, on the app's Templates page, or loaded from a
template file. A new machine is set up from the template chosen when it is
created; that cannot be changed afterwards.

## On the phone

- `files/templates/<id>/` holds a downloaded template: `template.json` (its
  catalog entry) and `provision.sh`. A newer version replaces it as a whole.
- `files/templates/catalog.json` and `.sig` are the last catalog whose
  signature held, shown when the phone is offline.
- Each machine records its template in `files/machines/<id>/template`
  (missing: Linux Mint). A machine whose template has a newer version is
  outdated; setting it up again runs the new script. A machine whose template
  was removed keeps running but cannot be set up again.

## The catalog

`catalog.json` (format 1) lists the templates; each file it names is pinned
by URL, SHA-256 and size. `catalog.json.sig` signs it: ECDSA P-256 over
SHA-256, DER, as `openssl dgst -sha256 -sign` writes it. The app has the
public key built in (`TemplateCatalog.PUBLIC_KEY`) and takes nothing it
cannot verify: no other key, no plain HTTP, no ids of built-in templates,
no file whose checksum differs.

The app reads the catalog from the GitHub release `templates`:
`https://github.com/stefanwerfling/virtola/releases/download/templates/catalog.json`.

## Writing templates

Templates live in `templates/<id>/` in this repository: `template.json`
(`id`, `version`, `name`, `description`, `baseImage`) and `provision.sh`.
Raise `version` with every change of the script (or of what it includes).

A line `#virtola-include common/base.sh` in `provision.sh` is replaced by
that file when the template is built. `templates/common/base.sh` holds
what every machine needs, as functions the template calls:

- `virtola_base_system`: packages, language and time zone, the desktop
  user with sudo;
- `virtola_newer_mesa`: Mesa from Debian's backports, for every Mesa
  package installed by then (call it after the desktop);
- `virtola_boot_script`: writes `/usr/local/lib/virtola/boot.sh`, which
  Virtola runs to start the desktop; the template passes its session part
  on stdin (it sees `D`, `U` and `HOME_DIR`, prints `VIRTOLA_READY` and ends
  in an `exec` that lasts as long as the session).

Linux Mint, the built-in template, is `templates/mint/provision.sh` (no
`template.json`: it is not in the catalog). The app ships it built:

    tools/templates/make-catalog.py --builtin

writes `android/app/src/main/assets/provision.sh`; the tests fail when
that is not up to date. Changing what Mint machines get also needs
`MachineInstaller.SETUP_VERSION` raised.

Templates of other desktops than Cinnamon start Virtola's notification
server themselves (`virtola-notify.desktop` is for Cinnamon, which starts
it first, in its own phase): see `templates/debian-minimal/`.

## Publishing

    tools/templates/make-catalog.py --out out \
        --base-url https://github.com/stefanwerfling/virtola/releases/download/templates

then upload everything in `out/` to the release `templates`, replacing the
files there, e.g. with the GitHub CLI:

    gh release create templates --title Templates --latest=false \
        --notes "Machine templates for Virtola (read by the app)." out/*
    gh release upload templates --clobber out/*     # later updates

The signing key is `~/.config/virtola/template-signing.pem` (override with
`--key`). It is not in the repository; keep a copy somewhere safe. Losing it
means a new key built into a new app version, and older apps can no longer
read new catalogs.

## Template files

`make-catalog.py` also writes `<id>-<version>.virtola-template` per template:
a zip holding exactly `template.json` and `provision.sh`. On the Templates
page, "Load from a file" reads one from the phone (any place the Android file
picker reaches). The app checks it like a catalog entry (id, version,
baseImage; script at most 1 MB), but it is not signed: the user is warned
that nothing vouches for it before it is stored. It is stored like a
downloaded template, marked `"source": "file"`, and replaces one with the same
id.

## Trying templates before publishing

Debug builds read the catalog from the URL in `files/templates/catalog-url`
if it exists, and accept plain HTTP from the phone itself:

    tools/templates/make-catalog.py --out /tmp/tpl --base-url http://127.0.0.1:8765
    (cd /tmp/tpl && python3 -m http.server 8765 --bind 127.0.0.1) &
    adb reverse tcp:8765 tcp:8765
    adb shell "run-as app.virtola sh -c 'mkdir -p files/templates && \
        echo http://127.0.0.1:8765/catalog.json > files/templates/catalog-url'"

Remove `catalog-url` (and the cached `catalog.json*`) afterwards.
