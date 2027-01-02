# PocoCast

[![Build APK](https://github.com/Ron-warrior/PocoCast/actions/workflows/build.yml/badge.svg)](https://github.com/Ron-warrior/PocoCast/actions/workflows/build.yml)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-blue)](LICENSE)
[![Release](https://img.shields.io/github/v/release/Ron-warrior/PocoCast?label=release)](https://github.com/Ron-warrior/PocoCast/releases)

Cast a link, or a YouTube video, from an Android phone to an Apple TV 4K over AirPlay.

The Apple TV has no Google Cast and Android has no AirPlay, so the phone has to
speak Apple's protocol itself. PocoCast does that: it resolves a link to a
playable stream, serves it over the LAN when the TV cannot fetch it directly,
and drives an AirPlay session with the TV.

## Kits

This app adopts the shared [android-kit](https://github.com/Ron-warrior/android-kit).
Its one-line `Kit check` CI workflow pins android-kit
`48a7ac966530d637fc9a499d340652f1859ab2d2`; see
[docs/ADOPT.md](https://github.com/Ron-warrior/android-kit/blob/main/docs/ADOPT.md).

## Status

The release APK builds in CI; new versions are published on the
[Releases page](https://github.com/Ron-warrior/PocoCast/releases/latest). The
pairing and play-queue paths in the current default (AirSonic-based) path were
worked out against an Apple TV 4K on tvOS 26 and 27; older tvOS versions and
other AirPlay receivers are untested. The new in-repo `airplay/` sender is
experimental and has not been tested on a real Apple TV yet. Treat the first
cast as a test: report what the status line says and whether the TV starts
playing.

The newest APK is on the [GitHub release](https://github.com/Ron-warrior/PocoCast/releases/latest) of the newest `main` commit, and the version goes up on every push.

## What you can cast

- **YouTube links** (`youtube.com/watch?v=…`, `youtu.be/…`, Shorts, live,
  embed): resolved with NewPipeExtractor. The TV plays the HLS manifest directly
  when YouTube offers one; otherwise the best H.264 video track and the best
  AAC audio track are downloaded to the phone and joined into an MP4.
- **Direct MP4 or HLS links** that the TV can reach on its own: the URL is
  handed to the TV as it stands.
- **Links the TV cannot fetch as it stands** (Matroska, MPEG-TS, AVI, DASH,
  unknown containers, or `127.0.0.1` URLs served by an app on the phone):
  PocoCast downloads the stream, repackages it as MP4 on the phone, and serves
  it over a Range-capable HTTP server on the LAN.
- **P2P streams, through the player that serves them**: when an app such as
  Nuvio exposes its stream as an HTTP(S) URL, that URL casts like any other
  link. PocoCast does not open torrents itself.

Local files are not supported: PocoCast takes a link, and there is no file
picker.

## Install

1. Open the [latest release](https://github.com/Ron-warrior/PocoCast/releases/latest)
   and download `PocoCast-<version>.apk`.
2. Allow installs from unknown sources when Android asks.
3. On the Apple TV, open Settings → AirPlay and HomeKit, switch AirPlay on, and
   allow access from devices on the same network.

Requirements: Android 10 (API 29) or newer, and an Apple TV on the same Wi-Fi
network. Guest networks that isolate clients from each other will block
discovery and streaming.

PocoCast checks GitHub for a newer release when it opens and shows an update
card in the app. Installing the update uses the system installer, unless the
phone has paired Wireless debugging, Shizuku or root; then it installs itself.
Notifications about new releases are optional and need the notification
permission, which PocoCast asks for only when you turn them on in Extras.

## How it works

1. **Discovery** — `NsdManager` finds `_airplay._tcp` devices on the same Wi-Fi.
2. **Pairing** — PocoCast calls `/pair-pin-start` so the TV shows a 4-digit PIN.
   For an Apple TV it goes straight to a PIN pair-setup (M1–M6) and stores the
   Ed25519 identity seed and the TV's public key, so later casts reconnect with
   `pair-verify` and no PIN. Other `_airplay._tcp` devices are first tried with
   transient pairing. On tvOS 27, where the identity exchange (M5) is refused
   even with the right PIN, PocoCast falls back to one-time pairing and the TV
   shows a code on each cast.
3. **Session** — SETUP (with a timing server) → event channel → RECORD → a
   second SETUP for the remote-control stream, then the tvOS 26+ play-queue
   commands (`insertPlayQueueItem`, two `setProperty`, `setRate`). If that path
   fails, the legacy `/play` + `/rate` path is used instead.
4. **Media** — YouTube links go through NewPipeExtractor as described above. Any
   other link is probed with a one-byte Range request. MP4 or HLS links that are
   not loopback are handed to the TV as they stand. Everything else is
   downloaded: an MP4 is served directly, and other containers are remuxed to
   MP4 with `MediaMuxer`. Video and audio are copied, not re-encoded; audio the
   MP4 muxer cannot hold (DTS, TrueHD, FLAC, Opus) is re-encoded to AAC when the
   phone can decode it. The result is served by a small HTTP server that accepts
   only LAN clients on one random path.

## Build

The AirSonic sender library is not committed (it is noncommercially licensed),
so fetch it first. The in-repo `airplay/` module (GPL-3.0) is part of the
checkout and needs no fetch:

```bash
bash scripts/bootstrap.sh
./gradlew :app:assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/`.

Requirements: JDK 17, Android SDK platform 34 (compileSdk 34, targetSdk 33,
minSdk 29). `scripts/bootstrap.sh` copies in the Gradle 7.6 wrapper and the
`sender/` module from the pinned AirSonic commit, and patches the fetched sender
to send `X-Apple-Client-Name: PocoCast`, which tvOS 27 needs for pairing.

Run the built-in sender's JVM tests (no phone or TV needed):

```bash
./gradlew :airplay:testDebugUnitTest
```

The built-in sender is behind the experimental **Use the built-in AirPlay
sender** switch in Extras. It is off by default: the default cast path still
uses the AirSonic sender until the built-in one has been validated on a real
Apple TV. See [airplay/PROTOCOL.md](airplay/PROTOCOL.md) for the protocol steps
and test coverage.

Release builds are signed with the fixed key in `signing/debug.keystore` so
updates install over earlier versions. Copy it to `~/.android/debug.keystore`,
as CI does, then run `./gradlew :app:assembleRelease`.

The APK build, version lookup and GitHub release upload use the shared
[android-kit](https://github.com/Ron-warrior/android-kit) pinned at
`48a7ac966530d637fc9a499d340652f1859ab2d2`. CI runs on every push to `main`
and calls the kit's reusable `android-release.yml` workflow, which stamps a
per-run `<versionName>.<run number>` and versionCode, runs the kit's
`apk-build.sh`, `version.sh` and `release-readiness.sh` scripts, and then a
separate publish job with `contents: write` attaches `PocoCast-<version>.apk`
to a release tag targeting the exact built commit and adds its commit, size
and SHA-256 provenance. Gradle dependencies are cached between runs. The steps
around the kit stay in this repo
because they are PocoCast-specific: the `pre-build` hook fetches the AirSonic
sender with `scripts/bootstrap.sh`, copies the committed
`signing/debug.keystore` into place for release signing, and runs the
`:airplay:testDebugUnitTest` suite before the APK is built.
`scripts/android-kit.sh` fetches the kit at the pin recorded in that script
into a cache for local builds. To build a release locally:

```bash
bash scripts/bootstrap.sh
mkdir -p ~/.android && cp signing/debug.keystore ~/.android/debug.keystore
bash scripts/android-kit.sh build --app PocoCast --gradle-dir . --mode release
```

The signed APK and its checksum land in `dist/`.

## Permissions and privacy

- `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`,
  `CHANGE_WIFI_MULTICAST_STATE`: resolve links, find AirPlay receivers over
  mDNS, and stream over the LAN.
- `WAKE_LOCK`: holds a wake lock while casting when the keep-awake switch is on.
- `REQUEST_INSTALL_PACKAGES`: installs PocoCast updates.
- `POST_NOTIFICATIONS`: optional new-release notifications.

PocoCast has no accounts, ads, analytics or tracking. It contacts
`api.github.com` for update checks, YouTube for YouTube links, and the source
of the media URL you give it. Pairing keys, settings and recent links stay on
the phone. Diagnostics are written only when you export them, or on a crash if
that switch is on; they go to `Download/pococast-diag.txt` or
`Download/pococast-crash.txt`, and query strings are stripped from URLs by
default.

## Limitations

- No local files: casting takes a link; there is no file picker.
- No screen mirroring: video casting only.
- No DRM: FairPlay-protected content is out of scope.
- Video is copied, not re-encoded: H.264 and HEVC work, VP9 and AV1 are refused.
- Subtitles are not carried into the joined or remuxed MP4.
- YouTube resolution depends on NewPipeExtractor staying current with YouTube.
- P2P streams work only when the player exposes an HTTP(S) URL; a torrent
  handle that only exists inside Nuvio cannot be intercepted. A link served on
  `127.0.0.1` is downloaded in full and then served from the phone.
- Casting targets Apple TV 4K on tvOS 26 and 27; other models and older tvOS
  versions are untested.

## Licences

- **PocoCast** is licensed under GPL-3.0. This includes the in-repo `airplay/`
  module, PocoCast's own AirPlay sender written to replace the noncommercial
  AirSonic library. See [airplay/PROTOCOL.md](airplay/PROTOCOL.md) for protocol
  references (pyatv under MIT, Kite under LGPL-3.0; no Kite code is copied).
- **AirSonic sender** (`sender/`, fetched by the bootstrap script): PolyForm
  Noncommercial License 1.0.0. Personal and other noncommercial use is free;
  commercial use requires the author's written consent. Those terms do not
  combine with GPL-3.0 redistribution, so the AirSonic path is being retired:
  the built-in `airplay/` module is the replacement, but until it is validated
  on a TV and made the default, the bootstrap script still fetches AirSonic and
  the default cast path still uses it.
- **NewPipeExtractor**: GPL-3.0. It is used unmodified as a dependency.
- Other dependencies (AndroidX, Shizuku, libadb-android, Bouncy Castle,
  Conscrypt, Rhino, Kotlin coroutines) are used unmodified under their own
  licences.
- The rest of this repository is the project's own code, licensed under GPL-3.0.
