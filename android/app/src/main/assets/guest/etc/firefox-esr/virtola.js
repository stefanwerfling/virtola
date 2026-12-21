// Virtola's defaults for Firefox (read with every file in /etc/firefox-esr).
// Every file access and connection of a program in a machine goes through
// proot, which stops the program for it, and video is decoded on the CPU.
// These defaults cut what Firefox does in the background and pick the video
// format that is cheapest to decode. They are defaults: about:config still
// changes them.

// Telemetry is never sent (Debian already turns off its upload), yet
// Firefox still records it, archives pings and rewrites Glean's database
// several times a minute, while a video plays too.
pref("datareporting.policy.dataSubmissionEnabled", false);
pref("datareporting.healthreport.uploadEnabled", false);
pref("datareporting.usage.uploadEnabled", false);
pref("toolkit.telemetry.enabled", false);
pref("toolkit.telemetry.unified", false);
pref("toolkit.telemetry.archive.enabled", false);
pref("toolkit.telemetry.updatePing.enabled", false);
pref("toolkit.telemetry.newProfilePing.enabled", false);
pref("toolkit.telemetry.firstShutdownPing.enabled", false);
pref("toolkit.telemetry.shutdownPingSender.enabled", false);
pref("toolkit.telemetry.bhrPing.enabled", false);
pref("browser.newtabpage.activity-stream.feeds.telemetry", false);
pref("browser.newtabpage.activity-stream.telemetry", false);
pref("app.normandy.enabled", false);
pref("app.shield.optoutstudies.enabled", false);

// The session is saved every 15 seconds by default, a full rewrite of the
// tabs' state; once a minute loses little after a crash.
pref("browser.sessionstore.interval", 60000);

// YouTube prefers AV1 when Firefox can play it; decoded on the CPU it costs
// about twice as much as VP9 (720p at 30 frames per second on an S23: dav1d
// 450 ms of CPU per second, VP9 240 ms).
pref("media.av1.enabled", false);

// Requests to Mozilla's servers to detect captive portals and connectivity
// every time the network changes; Android already does this.
pref("network.captive-portal-service.enabled", false);
pref("network.connectivity-service.enabled", false);
