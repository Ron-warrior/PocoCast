# Contributing

Issues and pull requests are welcome.

## Before you start

- Read the README's **Status** and **Limitations** sections. Real-device reports
  are the most useful contribution: include the phone model, Android version,
  Apple TV model and tvOS version, the status line, and whether the TV started
  playing. Export diagnostics from the app if a cast fails.
- Open an issue first for anything larger than a bug fix.

## Building

```bash
bash scripts/bootstrap.sh
./gradlew :app:assembleDebug
```

Requirements: JDK 17, Android SDK platform 34 (compileSdk 34, targetSdk 33,
minSdk 29). `scripts/bootstrap.sh` fetches the AirSonic sender library and the
Gradle 7.6 wrapper first. CI builds the release APK on every push to `main`
with `.github/workflows/build.yml` and publishes it to a new GitHub release:
the shared workflow stamps `<versionName>.<run number>` (for example
`0.5.5.40`) and a new versionCode, then a separate publish job attaches
`PocoCast-<version>.apk` to a release tag targeting the exact built commit.
That workflow calls the shared `Ron-warrior/android-kit` reusable workflow
pinned at `48a7ac966530d637fc9a499d340652f1859ab2d2`; PocoCast supplies only a
`pre-build` hook (bootstrap, committed debug keystore, AirPlay tests) and its
build settings.

The in-repo `airplay/` module is PocoCast's own GPL-3.0 AirPlay sender (the
legacy AirSonic path is still the default until that module is validated on a
real Apple TV). Its JVM tests run without a phone or TV:

```bash
./gradlew :airplay:testDebugUnitTest
```

See [airplay/PROTOCOL.md](airplay/PROTOCOL.md) for the protocol steps, file map
and current validation status.

## Ground rules

- Keep changes small and focused; one fix per pull request.
- Do not commit downloaded media, APKs, `sender/` sources or new keystores.
  `signing/debug.keystore` is the fixed release signing key; do not replace it.
- Match the existing Kotlin style (explicit names, short comments that explain
  why, no new dependencies without a reason in the description).
- Say what you ran. If a change has not been tried on a device, state that in
  the pull request.
