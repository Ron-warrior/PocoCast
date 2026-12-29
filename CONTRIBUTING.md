# Contributing

Issues and pull requests are welcome.

## Before you start

- Read the README's **Status** and **Limitations** sections. The app has not yet
  been verified against a physical Apple TV, so a clear report from a real run
  (status line plus whether the TV started playing) is the most useful
  contribution there is.
- Open an issue first for anything larger than a bug fix.

## Building

```bash
bash scripts/bootstrap.sh
./gradlew :app:assembleDebug
```

Requirements: JDK 17, Android SDK platform 33 and build-tools 33.0.2. CI builds
release APKs on every push to `main` with `.github/workflows/build.yml`.

## Ground rules

- Keep changes small and focused; one fix per pull request.
- Do not commit downloaded media, APKs, `sender/` sources or new keystores.
- Match the existing Kotlin style (explicit names, short comments that explain
  why, no new dependencies without a reason in the description).
- Say what you ran. If a change has not been tried on a device, state that in
  the pull request.
