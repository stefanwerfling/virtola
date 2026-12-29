#!/usr/bin/env python3
"""Builds and signs Virtola's template catalog.

Every folder in templates/ (next to this repository's android/) is one
template: template.json (id, version, name, description, baseImage) and
provision.sh, run in the machine as root like the built-in Linux Mint
one. This writes, into OUT:

    catalog.json          the list (format 1), naming each file by URL,
                          SHA-256 and size
    catalog.json.sig      its signature: ECDSA P-256 over SHA-256, DER
    <id>-<version>.sh     each template's script
    <id>-<version>.virtola-template
                          the template as one file (a zip of template.json
                          and provision.sh), to load on a phone by hand
                          (Templates page, "Load from a file")

Upload all of OUT to where BASE_URL points; the app reads the catalog from
the GitHub release "templates" (TemplateCatalog.URL), so that is:

    tools/templates/make-catalog.py --out out \\
        --base-url https://github.com/stefanwerfling/virtola/releases/download/templates

The key is the private half of the one built into the app
(TemplateCatalog.PUBLIC_KEY); by default ~/.config/virtola/template-signing.pem.
Keep it off the repository. To try templates before publishing, serve OUT
to a debug build (see --help for --base-url, and docs/templates.md).
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
ID = re.compile(r"^[a-z0-9][a-z0-9-]{0,31}$")
VERSION = re.compile(r"^[0-9A-Za-z.+~-]{1,32}$")
BASE_IMAGE = re.compile(r"^[a-z0-9.-]+/[a-z0-9.-]+$")
BUILT_IN = {"mint"}
FORMAT = 1


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 16), b""):
            h.update(chunk)
    return h.hexdigest()


def load(folder):
    """A template folder's metadata, checked as strictly as the app does."""
    with open(os.path.join(folder, "template.json")) as f:
        t = json.load(f)
    for key in ("id", "version", "name", "baseImage"):
        if not isinstance(t.get(key), str) or not t[key]:
            raise SystemExit("%s: template.json needs %s" % (folder, key))
    if not ID.match(t["id"]) or t["id"] in BUILT_IN:
        raise SystemExit("%s: invalid or reserved id %r" % (folder, t["id"]))
    if t["id"] != os.path.basename(folder):
        raise SystemExit("%s: id %r is not the folder's name" % (folder, t["id"]))
    if not VERSION.match(t["version"]):
        raise SystemExit("%s: invalid version %r" % (folder, t["version"]))
    if not BASE_IMAGE.match(t["baseImage"]) or ".." in t["baseImage"]:
        raise SystemExit("%s: invalid baseImage %r" % (folder, t["baseImage"]))
    if not os.path.isfile(os.path.join(folder, "provision.sh")):
        raise SystemExit("%s: provision.sh is missing" % folder)
    return t


def build(templates_dir, out, base_url, key):
    os.makedirs(out, exist_ok=True)
    entries = []
    for name in sorted(os.listdir(templates_dir)):
        folder = os.path.join(templates_dir, name)
        if not os.path.isdir(folder):
            continue
        t = load(folder)
        script_name = "%s-%s.sh" % (t["id"], t["version"])
        script = os.path.join(out, script_name)
        shutil.copyfile(os.path.join(folder, "provision.sh"), script)
        size = os.path.getsize(script)
        if size > 1 << 20:
            raise SystemExit("%s: provision.sh is larger than 1 MB" % folder)
        with zipfile.ZipFile(os.path.join(out, "%s-%s.virtola-template" % (t["id"], t["version"])), "w",
                             zipfile.ZIP_DEFLATED) as z:
            z.write(os.path.join(folder, "template.json"), "template.json")
            z.write(os.path.join(folder, "provision.sh"), "provision.sh")
        entries.append({
            "id": t["id"],
            "version": t["version"],
            "name": t["name"],
            "description": t.get("description", ""),
            "baseImage": t["baseImage"],
            "script": {"url": base_url.rstrip("/") + "/" + script_name, "sha256": sha256(script), "size": size},
        })
    catalog = os.path.join(out, "catalog.json")
    with open(catalog, "w") as f:
        json.dump({"format": FORMAT, "templates": entries}, f, indent=2)
        f.write("\n")
    subprocess.run(["openssl", "dgst", "-sha256", "-sign", key, "-out", catalog + ".sig", catalog], check=True)
    return entries


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--templates", default=os.path.join(ROOT, "templates"), help="folder of template folders")
    p.add_argument("--out", required=True, help="where to write the catalog and scripts")
    p.add_argument("--base-url", required=True,
                   help="URL the files in OUT are served from (http://127.0.0.1:PORT for a debug build "
                        "with adb reverse)")
    p.add_argument("--key", default=os.path.expanduser("~/.config/virtola/template-signing.pem"),
                   help="private signing key (PEM)")
    args = p.parse_args()
    entries = build(args.templates, args.out, args.base_url, args.key)
    for e in entries:
        print("%s %s: %s" % (e["id"], e["version"], e["script"]["url"]))
    print("catalog with %d template(s) in %s" % (len(entries), args.out))


if __name__ == "__main__":
    sys.exit(main())
