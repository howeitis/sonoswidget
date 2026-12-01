# Sonos Widget

[![Android Build](https://github.com/howeitis/sonoswidget/actions/workflows/android-build.yml/badge.svg)](https://github.com/howeitis/sonoswidget/actions/workflows/android-build.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

A fast, resizable Android home screen widget for Sonos. It talks to your speakers
directly over the local network, so a tap on play reaches the speaker without
going through the cloud or opening the Sonos app.

## Features

- **Now playing on blurred album art.** Track, artist and album on a "glass on
  art" background, with an accent color taken from the cover.
- **Full transport.** Play/pause, next, previous, seek forward and back,
  shuffle, repeat, volume up/down and mute.
- **Rooms and groups.** Switch rooms, and group or ungroup speakers from the
  widget.
- **Queue.** See what's up next and tap any item to jump to it.
- **Quick play.** Pin two Sonos Favorites and start them from an idle widget.
- **Finds the music.** On launch it connects to whichever room is playing. If
  your room goes quiet, *Find playing* switches to one that isn't.
- **Three layouts.** Mini (lock screen), Compact (4×2) and Expanded (6×5). The
  widget picks one as you resize it.
- **Light on battery.** UPnP event subscriptions push changes as they happen.
  Polling backs off when playback stops or the screen turns off, and stops after
  five idle minutes.
- **Optional cloud fallback.** Sign in with your Sonos account to keep control
  when local discovery fails.

## How it works

The widget sends UPnP/SOAP commands to the speakers over HTTP on port 1400, the
same local protocol the Sonos apps use. No account is needed on your home network.

To reach a speaker, it tries these in order:

1. **Saved speaker.** Probes the last known IP directly, so reconnecting doesn't
   wait on discovery.
2. **Local discovery.** SSDP and mDNS, preferring the group coordinator that is
   playing.
3. **Manual IPs.** Addresses you enter in the companion app, for networks that
   block multicast.
4. **Sonos Cloud API.** OAuth sign-in, used only when the first three fail.

While the screen is on, GENA event subscriptions wake the widget on any change
to playback, volume or grouping. If the network blocks those inbound events, the
widget falls back to adaptive polling. When Wi-Fi drops, the widget keeps
showing the last track and reconnects as soon as Wi-Fi comes back.

## Requirements

- Android 15 (API 35) or later
- Sonos speakers on the same Wi-Fi network as the phone
- **Nearby Wi-Fi devices** permission for local discovery. It is declared
  `neverForLocation`, so the app never asks for location.
- **Notifications** permission for the playback service's foreground
  notification

## Install

Build the debug APK (see below) and install it:

```bash
adb install app/build/outputs/apk/debug/app-debug.apk
```

Then long-press your home screen, choose **Widgets**, and add **Sonos Widget**.
The companion app (launcher icon) handles permissions, manual IPs, quick-play
favorites and the optional Sonos sign-in.

## Building

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

This is the same command CI runs. A debug build needs no credentials.

You don't need to set up a JDK. The Gradle daemon is pinned to Eclipse Temurin
21 through checked-in toolchain criteria and is downloaded automatically. Any
Java the wrapper supports can start the build, and the app's bytecode targets
Java 17.

### Enabling cloud fallback (optional)

Add the public Sonos client id to `local.properties`:

```properties
SONOS_CLIENT_ID=your_client_id
```

The client secret is never shipped in the APK. Token exchange and refresh go
through a small server-side proxy that adds the secret.

## Tech stack

| Area | Choice |
|------|--------|
| Language / build | Kotlin (built into AGP 9.4), Gradle 9.6 |
| Widget UI | Jetpack Glance 1.2 |
| Companion app | Jetpack Compose, Material 3 |
| Networking | OkHttp 4.12 + `org.json`, plus a streaming SAX parser for SOAP and DIDL-Lite |
| Images | Coil 2.7, AndroidX Palette |
| Background work | Foreground service, WorkManager, DataStore |
| Token storage | Android Keystore, AES-256-GCM |
| Dependency injection | A hand-written `AppContainer` (no framework) |

## Project structure

```
com.sycamorecreek.sonoswidget/
├── app/            Application, manual DI container, Compose companion app
├── data/           Repository, discovery, polling, grouping, state publication
├── service/        Playback service, state mapping, album art, background workers
├── sonos/local/    UPnP/SOAP: SSDP, mDNS, SOAP client, GENA events, XML parsing
├── sonos/cloud/    Sonos Cloud REST API, OAuth, encrypted token store
└── widget/         Glance layouts, theme, state model, action callbacks
```

The repository and its coordinators run in plain JVM unit tests through narrow
transport seams, so the test suite needs no device, emulator or Robolectric.

For the architecture, the state-publication rules and the Sonos protocol quirks
the code handles, see [CLAUDE.md](CLAUDE.md).

## License

[MIT](LICENSE)

## Disclaimer

This is an independent project. It is not affiliated with, endorsed by, or
supported by Sonos, Inc. "Sonos" is a trademark of Sonos, Inc.
