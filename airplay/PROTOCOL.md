# PocoCast's built-in AirPlay sender

This module (`airplay/`, namespace `com.pococast.airplay`) is PocoCast's own
AirPlay 2 sender for URL video playback on an Apple TV. It is licensed
GPL-3.0-only, like the rest of PocoCast. It replaces, step by step, the
third-party AirSonic sender library that `scripts/bootstrap.sh` still fetches
for the legacy path.

The protocol description below is the design this module implements. It was
written from the protocol behaviour documented and tested by
[pyatv](https://github.com/postlund/pyatv) (MIT) and, as a second reference,
[Kite](https://github.com/itsHenry35/Kite) (LGPL-3.0). See `NOTICE` for the
licence details. No code from AirSonic's sender is used in this module.

## 1. Discovery: mDNS `_airplay._tcp`

`AirplayDiscovery` registers an Android `NsdManager` discovery for
`_airplay._tcp.` (DNS-SD), holding a `WifiManager.MulticastLock` so phones that
filter multicast still see the receiver. Resolves run one at a time through a
small queue because `NsdManager` rejects concurrent resolves
(`FAILURE_ALREADY_ACTIVE`). An IPv4 address is preferred; a link-local IPv6
address gets an interface scope attached before it is used.

Each resolved service becomes an `AirplayDevice`:

| Field | Source |
| --- | --- |
| `name` | DNS-SD service name |
| `host`, `port` | resolved address and port (the AirPlay control port) |
| `model` | TXT `model` (e.g. `AppleTV14,1`) |
| `osVersion` | TXT `osvers` |
| `deviceId` | TXT `deviceid` (receiver MAC-like identifier) |
| `featuresRaw` | TXT `features` or `ft` |
| `txtRecords` | all raw TXT entries |

`AirplayTxt` does the pure TXT parsing; `AirplayDevice.isAppleTv` is true when
`model` starts with `AppleTV`. `LanAddress.pickLanIpForTarget` picks the phone
address used later for media URLs and the RTSP request URI.

## 2. HAP pairing and session setup

HAP is Apple's HomeKit Accessory Protocol pairing ceremony carried over HTTP
requests to the receiver's AirPlay port. Every pairing request in this module
carries `User-Agent: AirPlay/950.7.1` and `X-Apple-Client-Name: PocoCast`
(tvOS 27 only runs the ceremony for a client that names itself; without the
header the accessory rejects the identity exchange at M5 with
`kTLVError_Unknown`). All requests of one ceremony reuse the same TCP
connection, because the receiver binds pairing state to that socket.

### TLV8 encoding

Pairing payloads are TLV8: one byte type, one byte length, then the value.
Values longer than 255 bytes are split into several entries with the same type;
the decoder joins them again in order. Types used here:

| Tag | Name |
| --- | --- |
| `0x00` | Method |
| `0x01` | Identifier |
| `0x02` | Salt |
| `0x03` | Public key |
| `0x04` | Proof |
| `0x05` | Encrypted data |
| `0x06` | State / sequence number (M1…M6) |
| `0x07` | Error |
| `0x0A` | Signature |
| `0x13` | Flags |

### `/pair-pin-start`

`POST /pair-pin-start` with an empty body asks the receiver to show its 4-digit
PIN. It is sent with no `Content-Type` and no `X-Apple-HKP`; an Apple TV
answers 501 if either is present.

### Pair-setup (M1–M6)

Used for the first pairing with a PIN. The client generates or reuses a
long-term Ed25519 identity (`clientId`, 32-byte seed `clientLtsk`, derived
public key `clientLtpk`).

| Message | Direction | Content |
| --- | --- | --- |
| M1 | client → receiver | `method=0`, `state=1` (`/pair-setup`, `Content-Type: application/octet-stream`, `X-Apple-HKP: 3`; transient uses `X-Apple-HKP: 4` and `flags=0x00000010`) |
| M2 | receiver → client | `state=2`, `salt`, `publicKey` = SRP server value B |
| M3 | client → receiver | `state=3`, `publicKey` = A, `proof` = client proof M1 |
| M4 | receiver → client | `state=4`, `proof` = server proof M2 (or `error`) |
| M5 | client → receiver | `state=5`, `encryptedData` = ChaCha20-Poly1305 of `{identifier, publicKey, signature}` with nonce `PS-Msg05` |
| M6 | receiver → client | `state=6`, `encryptedData` = ChaCha20-Poly1305 of receiver `{identifier, publicKey, signature}` with nonce `PS-Msg06` |

If M1 answers HTTP 470, the client retries M1 once with `X-Apple-HKP: 3`
(Apple TV returns 470 for HKP 4 on the PIN path).

**SRP-6a parameters:** N is the 3072-bit MODP group (RFC 5054 / RFC 3526 group
3072), generator g = 5, hash SHA-512, username `Pair-Setup`, password = the
4-digit PIN. With PAD() meaning left-padding to 384 bytes:

- k = H(PAD(N) | PAD(g))
- x = H(salt | H(`Pair-Setup:PIN`))
- A = g^a mod N, B from the receiver
- u = H(PAD(A) | PAD(B))
- S = (B − k·g^x)^(a + u·x) mod N, K = H(S)
- client proof M1 = H((H(N) xor H(g)) | H(username) | salt | A | B | K)
- server proof M2 = H(A | M1 | K), checked in constant time

**Key derivation (HKDF-SHA512, 32 bytes each):**

| Purpose | Salt | Info |
| --- | --- | --- |
| Encrypt M5/M6 | `Pair-Setup-Encrypt-Salt` | `Pair-Setup-Encrypt-Info` |
| Sign client identity | `Pair-Setup-Controller-Sign-Salt` | `Pair-Setup-Controller-Sign-Info` |
| Verify receiver identity | `Pair-Setup-Accessory-Sign-Salt` | `Pair-Setup-Accessory-Sign-Info` |

The client signs `clientInfo = deviceX | clientId | clientLtpk` with Ed25519
(`clientLtsk`). M6 is decrypted with the encrypt key, then the receiver's
signature over `accessoryX | accessoryId | accessoryLtpk` is verified with
Ed25519. The result is a `PairingCredentials` holding both identities; the
caller stores the seed, the receiver's public key and identifier, so later
casts can use pair-verify instead of asking for a PIN.

**Transient pairing** (non-Apple TV receivers, no PIN prompt): M1 carries
`flags=0x00000010` and the SRP password is the fixed transient PIN `3939`.
The exchange stops after M4: the SRP session key K is the session root and the
same TCP connection is upgraded to HAP encryption.

**One-time PIN pairing** (tvOS 27 fallback): the normal PIN exchange runs
M1–M4, the PIN is correct, but the receiver refuses the M5/M6 identity
exchange with `kTLVError_Unknown`. The SRP session key K from M1–M4 is still
valid, so the client stops after M4, uses K as the session root on the same
connection, and remembers that this receiver needs a fresh PIN on every cast.

### Pair-verify (reconnect without PIN)

On a fresh TCP connection to the receiver's AirPlay port:

| Message | Direction | Content |
| --- | --- | --- |
| M1 | client → receiver | `state=1`, ephemeral X25519 public key |
| M2 | receiver → client | `state=2`, receiver ephemeral X25519 public key, `encryptedData` |
| M3 | client → receiver | `state=3`, `encryptedData` |
| M4 | receiver → client | `state=4` (or `error`) |

Requests carry `X-Apple-HKP: 3` and `Content-Type: application/octet-stream`.
The shared secret is `X25519(client ephemeral private, receiver ephemeral
public)`. The M2/M3 encryption key is
HKDF(shared, `Pair-Verify-Encrypt-Salt`, `Pair-Verify-Encrypt-Info`).
M2 is opened with nonce `PV-Msg02` and its TLV `{identifier, signature}` is
checked against the stored `accessoryLtpk` over
`receiverPublic | identifier | clientPublic`; if a stored identifier exists it
must match. M3 is sealed with nonce `PV-Msg03` and contains
`{identifier, signature}` where the signature is Ed25519 over
`clientPublic | clientId | receiverPublic`.

The raw ECDH shared secret (not the verify encryption key) is the session root
for the encrypted control channel.

## 3. HAP encrypted transport

After pair-verify (or after transient/one-time pair-setup), the same TCP
connection is switched to HAP encryption:

- Plaintext is split into blocks of at most 1024 bytes.
- Each block is sent as: 2-byte little-endian length (plaintext block length)
  followed by `ChaCha20-Poly1305.Seal(key, nonce, block, aad = lengthBytes)`.
  The tag (16 bytes) is part of the sealed output.
- Nonce = 4 zero bytes followed by the 64-bit frame counter in little-endian
  (12 bytes total). Read and write directions keep separate counters, both
  starting at 0, incremented once per block.
- Keys are derived with HKDF-SHA512 from the session root:

| Channel | Direction | Salt | Info |
| --- | --- | --- | --- |
| Control | client → receiver (write) | `Control-Salt` | `Control-Write-Encryption-Key` |
| Control | receiver → client (read) | `Control-Salt` | `Control-Read-Encryption-Key` |
| Event | client → receiver (write) | `Events-Salt` | `Events-Read-Encryption-Key` |
| Event | receiver → client (read) | `Events-Salt` | `Events-Write-Encryption-Key` |

The event-channel names are reversed on purpose: the receiver originates the
messages on that channel, so the receiver encrypts with `Events-Write` and the
sender answers with `Events-Read`.

A frame whose length is 0 or above 1024, or whose authentication tag fails, is
a protocol error and closes the channel.

## 4. RTSP/HTTP session and URL playback

All control messages travel inside the HAP-encrypted control connection. Native
AirPlay uses RTSP-style requests for session setup and plain HTTP/1.1 for the
play-queue commands. Common headers are `CSeq`, `User-Agent: AirPlay/870.14.1`,
`DACP-ID`, `Active-Remote: 1` and `Client-Instance`; binary-plist bodies use
`Content-Type: application/x-apple-binary-plist`. Bodies are Apple binary plists
(`bplist00`) encoded and decoded by `BinaryPlist`.

### SETUP #1: base session

`SETUP rtsp://<localIp>/<sessionId> RTSP/1.0` with a binary plist body:

- `deviceID`, `macAddress`: a random locally-administered MAC
  (`(firstByte & 0xFC) | 0x02`)
- `sessionUUID`: upper-case UUID for this session
- `sessionCorrelationUUID`: another upper-case UUID (required by tvOS 26+)
- `isMultiSelectAirPlay: true`
- `timingProtocol: "NTP"`, `timingPort`: the UDP port of the local timing server
- `name: "PocoCast"`, `model: "iPhone14,3"`, `osName: "iPhone OS"`,
  `osVersion: "16.5"`, `osBuildVersion: "20F66"`, `sourceVersion: "690.7.1"`
- `senderSupportsRelay: true`, `statsCollectionEnabled: false`,
  `groupContainsGroupLeader: false`

The response is a binary plist containing `eventPort`. A non-2xx response fails
the session. If `eventPort` is missing or zero, the event channel is skipped
and the session continues. The first SETUP can take up to about 15 seconds on
a receiver that asks the user to allow the connection, so the request timeout
is 20 seconds.

### Event channel

The sender opens a second TCP connection to the receiver's `eventPort` and
speaks HAP encryption there with the reversed `Events-*` keys (section 3).
The receiver pushes RTSP-style requests on it (for example `POST /command`).
The sender parses each complete request, reports its request line and body to
the session listener, and answers:

```
RTSP/1.0 200 OK
Content-Length: 0
Audio-Latency: 0
Server: <echoed if the request had one>
CSeq: <echoed if the request had one>
```

Without this channel the receiver can withhold the `RECORD` response and keep
the session paused.

### RECORD

`RECORD rtsp://<localIp>/<sessionId> RTSP/1.0` with the common RTSP headers.
Some tvOS versions answer immediately with 200 and some do not answer at all;
a timeout here is tolerated and does not fail session setup.

### SETUP #2: play-queue remote-control stream

`SETUP rtsp://<localIp>/<sessionId> RTSP/1.0` with:

```
streams: [ {
  clientUUID:  <upper-case UUID>,
  clientTypeUUID: A6B27562-B43A-4F2D-B75F-82391E250194,
  channelID:   <deviceID>-RCS-1,
  controlType: 1,
  type:        130
} ]
```

The response contains `streams[0].streamID`, the stream identifier used by the
play-queue commands.

### Play-queue commands (tvOS 26 and newer)

Each command is `POST /command HTTP/1.1` with headers `CSeq`, `DACP-ID`,
`Active-Remote`, `Client-Instance`, `User-Agent: AirPlay/870.14.1`,
`X-Apple-ProtocolVersion: 1`, `X-Apple-Session-ID: <sessionUUID>` and
`X-Apple-StreamID: <streamID>` (note: no hyphen in `StreamID`, unlike the
legacy `X-Apple-Stream-ID`). The body is a binary plist whose `params.data`
value is itself the binary plist of the command:

```
{ "params": { "data": <binary plist command> } }
```

The four commands, in order, all of which must return 2xx:

1. `{"type":"insertPlayQueueItem","item":{"uuid":<UUID>,"mediaType":"file","Content-Location":<url>,"Start-Position-Seconds":<seconds>}}`
2. `{"type":"setProperty","value":true,"property":"isInterestedInDateRange","item":{"uuid":<UUID>}}`
3. `{"type":"setProperty","value":1,"property":"actionAtItemEnd"}`
4. `{"type":"setRate","rate":1.0}`

The sender can repeat `setRate(1.0)` shortly after (default 1.5 s later, then
once more 1.5 s after that) so a receiver that resets the rate while loading
the item starts playing; repeat failures are ignored. If any of the four
required commands or SETUP #2 fails, or the response has no `streamID`,
playback falls back to the legacy path below.

### Legacy fallback (`/play`)

Used when the play-queue path fails and by older receivers:

1. `POST /play HTTP/1.1` with a binary plist body: `Content-Location`,
   `Start-Position-Seconds`, `SenderMACAddress`, `model: "iPhone14,3"`,
   `osBuildVersion`, `clientBundleID: "com.pococast"`,
   `clientProcName: "PocoCast"`, `mediaType: "file"`, `streamType: 1`,
   `rate: 1.0`, `uuid`, `volume: 1.0`,
   `mightSupportStorePastisKeyRequests: true`, timing fields at 0,
   `playbackRestrictions: 0`, `referenceRestrictions: 3`. Headers:
   `User-Agent: AirPlay/550.10`, `X-Apple-Session-ID: <lower-case UUID>`,
   `X-Apple-ProtocolVersion: 1`, `X-Apple-Stream-ID: 1`.
2. `PUT /setProperty?isInterestedInDateRange` with `{"value": true}`.
3. `PUT /setProperty?actionAtItemEnd` with `{"value": 0}`.
4. `POST /rate?value=1.000000` (the `/play` item starts paused; rate 1 starts
   it).

Other requests used by the session: `POST /rate?value=<N>.000000` and
`POST /scrub?position=<seconds>` (play-queue `setRate` command when active),
`POST /stop`, and `GET /playback-info` (the play-queue path returns no
playback info because tvOS 26 answers `/playback-info` with 500).

## 5. Timing server

The first SETUP advertises `timingProtocol: "NTP"` and a local UDP port. The
receiver sends 32-byte timing requests to it, and the sender answers, so the
receiver can align its playback clock. Packet layout (all big-endian, 32 bytes):

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 1 | protocol byte (0x80) |
| 1 | 1 | type: 0xD2 request, 0xD3 response |
| 2 | 2 | sequence number |
| 4 | 4 | padding |
| 8 | 8 | reference time (echo of the request's transmit time) |
| 16 | 8 | receive time (server NTP now) |
| 24 | 8 | transmit time (server NTP now) |

An NTP timestamp is 32-bit seconds since 1900 (Unix seconds + 2208988800)
followed by a 32-bit binary fraction. The reply copies the request, sets
byte 1 to `0xD3`, copies request bytes 24..31 into response bytes 8..15, and
writes the current NTP time at bytes 16..23 and again at 24..31. The server
runs on a daemon thread and closes its UDP socket with the session.

## 6. Keepalive

Every 2 seconds the session sends `POST /feedback` (RTSP/1.0, empty body, common
RTSP headers) on the encrypted control connection. Feedback is best effort; two
consecutive failures mean the receiver or network is gone, and the session
reports `onConnectionLost` once. `close()` stops the loop before closing the
event channel, timing server and control connection.

## 7. Security notes and failure modes

- Pairing keys never leave the phone and are kept in the app's private
  preferences (Ed25519 seed, receiver public key, optional receiver
  identifier, one-time flag). They are not sent anywhere except the receiver's
  public key during pair-verify.
- Pair-verify checks the receiver's Ed25519 signature against the stored
  `accessoryLtpk`. A receiver that cannot prove that key is rejected rather
  than trusted.
- M6's receiver identity signature is verified during pair-setup. The
  pair-setup proofs are compared in constant time.
- All RTSP commands are sent only after the encrypted channel is up; plaintext
  control requests are refused by the local code path. The LAN media server
  accepts only LAN and loopback clients and serves one random path.
- tvOS 27 refuses the M5/M6 identity exchange even with the correct PIN
  (`kTLVError_Unknown`). The app records that host as one-time-pairing and
  runs the M1–M4 exchange plus a fresh PIN on each cast.
- A wrong PIN fails at M4 with TLV error `0x02` (Authentication). An Apple TV
  may hold a short pairing backoff after a refused attempt; the app retries
  M1 after 5 s, 15 s and 30 s.
- Receivers can take up to 15 seconds to answer the first SETUP, and some
  ignore `RECORD`; both are tolerated with the timeouts described above.
- Play-queue is the default because tvOS 26 accepts the four `/command`
  requests but ignores the legacy `/play` flow; the legacy flow remains the
  fallback for anything that rejects the play-queue setup or commands.

## 8. Where each step lives

| Protocol step | Source file |
| --- | --- |
| mDNS `_airplay._tcp` discovery, TXT parsing | `airplay/src/main/java/com/pococast/airplay/discovery/AirplayDiscovery.kt`, `AirplayTxt.kt` |
| LAN address choice | `airplay/src/main/java/com/pococast/airplay/discovery/LanAddress.kt` |
| TLV8 codec | `airplay/src/main/java/com/pococast/airplay/pairing/Tlv8.kt` |
| SRP-6a client | `airplay/src/main/java/com/pococast/airplay/crypto/Srp6a.kt` |
| HKDF, ChaCha20-Poly1305, Ed25519, X25519, key derivation | `airplay/src/main/java/com/pococast/airplay/crypto/HapCrypto.kt` |
| pair-pin-start, pair-setup M1–M6, transient, one-time, pair-verify | `airplay/src/main/java/com/pococast/airplay/pairing/HapPairing.kt`, `PairingCredentials.kt` |
| binary plist (`bplist00`) | `airplay/src/main/java/com/pococast/airplay/plist/BinaryPlist.kt` |
| HTTP/RTSP message encoding and parsing | `airplay/src/main/java/com/pococast/airplay/transport/HttpMessage.kt` |
| HAP framing and encryption | `airplay/src/main/java/com/pococast/airplay/transport/HapChannel.kt` |
| persistent socket, plaintext HTTP then upgrade | `airplay/src/main/java/com/pococast/airplay/transport/AirplayConnection.kt` |
| SETUP/RECORD/`/command`/`/play` bodies and parsing | `airplay/src/main/java/com/pococast/airplay/rtsp/RtspMessages.kt` |
| session setup, play/play-queue/fallback, keepalive, stop | `airplay/src/main/java/com/pococast/airplay/session/AirplaySession.kt` |
| NTP-style UDP timing server | `airplay/src/main/java/com/pococast/airplay/timing/TimingServer.kt` |
| encrypted event channel | `airplay/src/main/java/com/pococast/airplay/events/EventChannel.kt` |
| app-side built-in sender backend and switch | `app/src/main/java/com/pococast/BuiltInCastBackend.kt`, `CastBackend.kt`, `Prefs.kt` |
| LAN media HTTP server for the built-in path | `app/src/main/java/com/pococast/LanMediaServer.kt` |
| fake receiver used by JVM tests | `airplay/src/test/java/com/pococast/airplay/fake/FakeAirplayDevice.kt` |

## 9. Validation status

- **JVM unit tests only.** `./gradlew :airplay:testDebugUnitTest` runs tests
  without a phone or a TV: TLV8 vectors from pyatv's test suite, RFC test
  vectors for ChaCha20-Poly1305, X25519 and Ed25519, independently computed
  HKDF-SHA512 and SRP-6a known-answer vectors, binary-plist vectors, pairing against a
  fake receiver that implements the server side of HAP, and full URL-playback
  sessions against a fake AirPlay device (encrypted SETUP #1, timing server,
  event channel, RECORD, SETUP #2, the four play-queue commands, legacy
  fallback, keepalive and stop).
- **Not tested on a real Apple TV yet.** The module was written against the
  protocol behaviour captured from Apple TV 4K on tvOS 26 and 27 by the
  existing AirSonic-based path and by pyatv, but this new implementation has
  not run on real hardware. Expect to report and fix differences in timing,
  pairing headers or receiver responses during the first real-device test.
- The built-in sender is therefore an experimental switch in Extras and is off
  by default; the default path still uses the AirSonic sender library until
  the built-in module has been validated on a TV and the library can be
  removed.
