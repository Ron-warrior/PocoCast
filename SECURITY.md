# Security policy

## Reporting a vulnerability

Please report security issues privately through GitHub's
[private vulnerability reporting](https://github.com/Ron-warrior/PocoCast/security/advisories/new)
rather than in a public issue. Include the app version, what an attacker gains
and how to reproduce it.

## Supported versions

Only the latest release receives fixes.

## Notes on the design

- PocoCast talks to AirPlay receivers on the local network and runs a small
  Range-capable HTTP server on the phone for media the TV cannot fetch itself.
  The server accepts only LAN and loopback clients and serves one random path;
  reports about that server, path traversal, or pairing-key handling are in
  scope.
- `signing/debug.keystore` is the app's fixed signing key, committed on purpose
  so that every CI build signs with the same certificate and updates install
  over previous versions. Its presence alone is not a vulnerability; report it
  if you can show an attack path through the official release channel.
- The AirSonic sender library fetched by `scripts/bootstrap.sh` is third-party
  code under PolyForm Noncommercial 1.0.0; concerns in it belong upstream.
