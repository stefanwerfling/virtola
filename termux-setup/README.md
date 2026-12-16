# Linux-Desktop auf Android (Termux + Debian arm64)

Liefert ein sauberes Linux im Mint-Look für Samsung Galaxy (S21/S23 Ultra) im DeX-Modus.
Anwendungen (IDEs, Node, PHP, …) installierst du anschließend selbst per `apt` usw.

**Ohne Root, ohne KVM.** Debian arm64 läuft per `proot` direkt auf dem Android-Kernel
(keine VM, keine Emulation), der Desktop wird über **Termux:X11** angezeigt.

| Komponente | Inhalt |
|---|---|
| Gastsystem | Debian stable arm64 (via `proot-distro`) |
| Desktop | Cinnamon (Standard) oder XFCE, mit Mint-Y Theme/Icons |
| Grundausstattung | Terminal, Dateimanager (Nemo), Firefox ESR, nano, deutsche Locale/Tastatur |

## Dateien

| Datei | Läuft in | Zweck |
|---|---|---|
| `config.env` | – | Einstellungen (Desktop, Benutzer, Sprache, …) |
| `install.sh` | Termux | Installiert alles (einmalig) |
| `debian-setup.sh` | Debian | Wird von `install.sh` aufgerufen |
| `start-desktop.sh` | Termux | Startet X11, Audio und Desktop |
| `stop-desktop.sh` | Termux | Beendet alles |

## 1. Vorbereitung auf dem Handy

1. **Termux** von [F-Droid](https://f-droid.org/packages/com.termux/) oder
   [GitHub](https://github.com/termux/termux-app/releases) installieren,
   **nicht aus dem Play Store** (veraltet, inkompatibel mit Termux:X11).
2. **Termux:X11** von [GitHub (nightly)](https://github.com/termux/termux-x11/releases/tag/nightly)
   installieren (`app-arm64-v8a-debug.apk`).
3. **Child-Process-Limit abschalten**, sonst beendet Android Desktop/IDE zufällig
   („Process completed (signal 9)“):
   - Android 14+: *Entwickleroptionen → „Einschränkungen für untergeordnete Prozesse deaktivieren“*
   - Android 12/13 (per adb vom PC):
     ```sh
     adb shell "/system/bin/device_config set_sync_disabled_for_tests persistent"
     adb shell "/system/bin/device_config put activity_manager max_phantom_processes 2147483647"
     ```
4. **Akku-Optimierung** für Termux und Termux:X11 auf „Nicht eingeschränkt“ stellen.

## 2. Installation

Ordner aufs Handy kopieren (z. B. nach `Download/termux-setup`), dann in Termux:

```sh
termux-setup-storage                     # Zugriff auf /sdcard erlauben
cp -r ~/storage/downloads/termux-setup ~/
cd ~/termux-setup
bash install.sh
```

Optional vorher `config.env` anpassen (z. B. `DESKTOP=xfce`).
Dauer: ca. 10–30 Minuten, Speicherbedarf ca. 3–4 GB.

## 3. Benutzen

```sh
~/start-desktop      # Desktop starten (wechselt automatisch zu Termux:X11)
~/stop-desktop       # alles beenden
proot-distro login debian --user dev     # nur Shell, ohne Desktop
```

### Empfohlene Termux:X11-Einstellungen (für DeX + Tastatur)

- *Output → Display resolution mode*: `native`
- *Output → Fullscreen*: an
- *Keyboard → Prefer scancodes when possible*: an
- *Keyboard → Intercept system shortcuts*: an (damit Alt+Tab, Strg+Esc usw. im Linux landen)

## Hinweise und bekannte Grenzen

- **Projekte im Linux-Home ablegen** (`/home/dev`), nicht auf `/sdcard`, denn Dateizugriffe
  über den Android-Speicher sind deutlich langsamer.
- **Software für ARM64 wählen** (`aarch64`/`arm64`). Bei JetBrains z. B. „Linux (aarch64)“ herunterladen.
- **Kein Docker** (ohne Root kein Kernel-Zugriff). Dienste wie MariaDB/nginx direkt
  installieren und starten, z. B. `sudo service mariadb start`.
- **Kein systemd**: Dienste mit `service …` statt `systemctl` starten.
- **Grafik ist Software-gerendert.** Läuft Cinnamon zu träge, `DESKTOP=xfce` setzen
  und `debian-setup.sh` erneut ausführen:
  `proot-distro login debian -- bash /root/kvm-setup/debian-setup.sh`
  (vorher die geänderte `config.env` nach `…/installed-rootfs/debian/root/kvm-setup/` kopieren).
- **RAM**: Große Anwendungen wie JetBrains-IDEs brauchen 2–4 GB; bei Abstürzen den Heap begrenzen.
- Einzelne x86-only-Programme lassen sich später ggf. über **Box64** nachrüsten.

## Was getestet werden sollte

- [ ] Desktop startet im DeX-Modus auf dem externen Monitor
- [ ] Tastatur (deutsches Layout, Sondertasten, Shortcuts) funktioniert
- [ ] Deine Anwendungen installieren und an einem echten Projekt testen
- [ ] Desktop bleibt stabil, wenn man kurz zu einer Android-App wechselt
