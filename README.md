# LogPortal

A native Android app that captures **logcat 24/7 to an on-device SQLite database**,
so you can read your phone's logs long after they'd have scrolled out of the
circular buffer — and read them remotely.

Built as the logging companion for [Forgecast](https://forgecast.dev), but useful
on its own to any Android developer who's tired of losing logs.

## What it does

- **Always-on capture.** A foreground service (`START_STICKY`) tails `logcat` and
  writes matching lines into SQLite. A `BootReceiver` restarts it on reboot, and
  it requests a battery-optimization whitelist so Android doesn't silently kill it.
  A heartbeat is written every 5 minutes so a silent kill is detectable.
- **Per-app capture configs.** Each config is `{ name, enabled, tags[], max_count,
  max_days }`. Capture is the union of tags across all enabled configs; retention
  is enforced per-config.
- **Flags.** Bookmark a moment in time (scoped to a config) so you can find "right
  when the bug happened" later.
- **Local HTTP API** on `http://localhost:9191` — query the timeline (logs + flags
  interleaved), manage configs, get stats. This is what Forgecast reads over its
  relay to pull your phone's logs onto the desktop.

## Install

LogPortal is distributed as a **sideloaded debug APK** (it's not on the Play Store).

1. Download the latest `LogPortal-<version>.apk` from the
   [Releases](../../releases/latest) page onto your Android phone, then open it.
   You'll need to allow "install from unknown sources" for your browser or file manager.
2. Plug the phone into the Forgecast computer by USB and unlock it. Open Forgecast
   Settings and press **Grant log access**.
3. On first launch, grant the battery-optimization exemption when prompted — this
   is what keeps capture alive 24/7.

Requires **Android 8.0 (API 26)** or newer.

> Reading logcat requires the `READ_LOGS` permission, which a normal sideloaded
> app can only get for its own process unless granted via ADB. The **Grant log
> access** button performs that one-time grant.
>
> **If the button fails**, run this fallback from a computer with ADB installed
> while the phone is connected and unlocked:
>
> ```text
> adb shell pm grant com.forgecast.logportal android.permission.READ_LOGS
> ```
>
> On Android 13+ the grant is not enough on its own: Android also asks "Allow LogPortal to
> access all device logs?" and only while LogPortal is on screen. After a reboot the capture
> service starts in the background, so it comes up **blind** (it only sees its own lines).
> The app screen, the ongoing notification and `/status` say so; open LogPortal and tap
> "Allow" to resume. `/status` reports each config as `capturing`, `quiet`, `stopped`,
> `dormant` or `blind`.

## Using it with Forgecast

Forgecast reads LogPortal remotely — desktop → Forgecast Mobile (over the relay)
→ LogPortal on `localhost:9191`. Once LogPortal is running on your paired phone,
Forgecast's `GET /api/logcat/timeline?config=<name>` and the config endpoints just
work. No setup beyond installing this app and creating a capture config.

## Build from source

```bash
./gradlew assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

Java, native Android (no Capacitor). `compileSdk 34`, `minSdk 26`.

## Releases

Tag-driven via GitHub Actions (`.github/workflows/release.yml`): trigger the
**Build & Release APK** workflow with a version (e.g. `v1.0.0`) and it builds the
debug APK and publishes it to this repo's Releases. Uses the built-in
`GITHUB_TOKEN` — no secrets to configure.
