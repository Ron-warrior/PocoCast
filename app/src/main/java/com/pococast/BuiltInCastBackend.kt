// Copyright (C) 2026 Ron-warrior
// This file is part of PocoCast.
// PocoCast is free software: you can redistribute it and/or modify it under the
// terms of the GNU General Public License as published by the Free Software
// Foundation, either version 3 of the License, or (at your option) any later version.
// PocoCast is distributed in the hope that it will be useful, but WITHOUT ANY
// WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR
// A PARTICULAR PURPOSE. See the GNU General Public License for more details.
// You should have received a copy of the GNU General Public License along with
// PocoCast. If not, see <https://www.gnu.org/licenses/>.

package com.pococast

import android.content.Context
import android.content.SharedPreferences
import android.os.PowerManager
import android.util.Base64
import com.pococast.airplay.AirplayDevice
import com.pococast.airplay.crypto.HapCrypto
import com.pococast.airplay.discovery.AirplayDiscovery
import com.pococast.airplay.discovery.AirplayDiscoveryListener
import com.pococast.airplay.discovery.LanAddress
import com.pococast.airplay.pairing.HapPairing
import com.pococast.airplay.pairing.PairSetupResult
import com.pococast.airplay.pairing.PairingCredentials
import com.pococast.airplay.session.AirplaySession
import com.pococast.airplay.transport.AirplayConnection
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.SecureRandom

/**
 * Casting with PocoCast's own AirPlay sender (`:airplay`, GPL-3.0).
 *
 * The pairing ceremony and credential storage follow the same flow the old
 * AirSonic path proved on Apple TV hardware: transient pairing is tried for
 * non-Apple TV receivers, an Apple TV goes straight to PIN pair-setup, and a
 * receiver that refuses the M5/M6 identity exchange falls back to one-time
 * pairing (fresh PIN every cast). Media preparation is the same as the legacy
 * backend; only the LAN server is PocoCast's own [LanMediaServer].
 *
 * This backend has not been tried on a real Apple TV yet. It is behind the
 * `sender.builtin` switch in Extras and logs every step to [Diag].
 */
class BuiltInCastBackend(private val appContext: Context) : CastBackend {

    private var discovery: AirplayDiscovery? = null
    private var session: AirplaySession? = null
    private var server: LanMediaServer? = null
    private var serverPort: Int? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var target: CastDevice? = null
    private var mediaUrl: String? = null

    private val deviceLock = Any()
    private val _devices = mutableListOf<CastDevice>()

    override val devices: List<CastDevice>
        get() = synchronized(deviceLock) { _devices.toList() }

    override fun about(): String = buildString {
        val device = target
        appendLine(
            "selected: " + (device?.let {
                it.name + " " + it.host + ":" + it.port + " model=" + it.model +
                    " txt=" + it.txtRecords
            } ?: "none")
        )
        appendLine("backend: built-in AirPlay sender (airplay module)")
        val current = session
        appendLine(
            "session: " + (current?.let {
                "connected=" + it.isConnected + " playQueue=" + it.isPlayQueueActive +
                    " lastStatus=" + it.lastStatus + " lastError=" + it.lastError +
                    " feedback=" + it.feedbackCount + " timingPort=" + it.timingPort
            } ?: "none")
        )
        appendLine("media server: " + (server?.let { "port=" + serverPort + " path=" + it.path } ?: "none"))
        appendLine("media url: " + (mediaUrl ?: "none"))
        appendLine("discovered: " + devices.joinToString { it.name + "@" + it.host })
    }

    override fun startDiscovery(onChanged: () -> Unit, onError: (String) -> Unit) {
        val existing = discovery
        if (existing != null) {
            existing.start(listener(onChanged, onError))
            return
        }
        val found = AirplayDiscovery(appContext)
        discovery = found
        found.start(listener(onChanged, onError))
    }

    override fun stopDiscovery() {
        discovery?.stop()
        discovery = null
    }

    private fun listener(onChanged: () -> Unit, onError: (String) -> Unit) =
        object : AirplayDiscoveryListener {
            override fun onDeviceFound(device: AirplayDevice) {
                Diag.log(
                    "discovery: found " + device.name + " " + device.host + ":" + device.port +
                        " model=" + device.model
                )
                val mapped = CastDevice(
                    id = device.id,
                    name = device.name,
                    host = device.host,
                    port = device.port,
                    model = device.model,
                    txtRecords = device.txtRecords
                )
                synchronized(deviceLock) {
                    _devices.removeAll { it.id == mapped.id }
                    _devices.add(mapped)
                }
                onChanged()
            }

            override fun onDeviceLost(device: AirplayDevice) {
                Diag.log("discovery: lost " + device.name)
                synchronized(deviceLock) {
                    _devices.removeAll {
                        it.name == device.name ||
                            (device.host.isNotEmpty() && it.host == device.host && it.port == device.port)
                    }
                }
                onChanged()
            }

            override fun onDiscoveryFailed(reason: String) {
                Diag.log("discovery: failed " + reason)
                onError(reason)
            }
        }

    override fun cast(
        context: Context,
        target: CastDevice,
        raw: String,
        say: (String) -> Unit,
        askPin: () -> String?
    ) {
        this.target = target
        Recents.rememberTv(context, target.host, target.name)
        if (Prefs.isOn(context, "extra.history")) Recents.remember(context, raw)
        Diag.log(
            "cast: backend=builtin target=" + target.name + " " + target.host + ":" + target.port +
                " model=" + target.model + " txt=" + target.txtRecords
        )
        Diag.log("cast: input=" + raw.take(160))

        if (Prefs.isOn(context, "extra.keep_awake")) keepAwake(context)
        val outcome = pair(context, target, say, askPin)
            ?: throw IOException("pairing with ${target.name} failed")

        say("Setting up the AirPlay session…")
        val connected: Boolean
        val ready: AirplaySession
        when (outcome) {
            is PairOutcome.Credentials -> {
                Diag.log("pairing: completed, identity ready for pair-verify")
                var attempt = newSession(target).also(::attach)
                var ok = try {
                    attempt.connect(outcome.credentials)
                } catch (error: Throwable) {
                    Diag.log("session: connect threw: " + error.message)
                    false
                }
                Diag.log(
                    "session: connect=" + ok + " lastStatus=" + attempt.lastStatus +
                        " lastError=" + attempt.lastError
                )
                if (!ok && Prefs.isOn(context, "extra.retry_once")) {
                    // The first SETUP after a long idle is the one that times out; a
                    // fresh socket straight away is the cheapest way to find out.
                    Diag.log("session: first connect failed, retrying once")
                    say("No answer in time — retrying once…")
                    runCatching { attempt.close() }
                    attempt = newSession(target).also(::attach)
                    ok = try {
                        attempt.connect(outcome.credentials)
                    } catch (error: Throwable) {
                        Diag.log("session: retry connect threw: " + error.message)
                        false
                    }
                    Diag.log(
                        "session: retry connect=" + ok + " lastStatus=" + attempt.lastStatus +
                            " lastError=" + attempt.lastError
                    )
                }
                connected = ok
                ready = attempt
            }
            is PairOutcome.PairedSession -> {
                Diag.log("pairing: session root ready, key=${outcome.sharedSecret.size}B")
                var attempt = newSession(target).also(::attach)
                var ok = try {
                    attempt.connectPaired(outcome.connection, outcome.sharedSecret)
                } catch (error: Throwable) {
                    Diag.log("session: connect threw: " + error.message)
                    false
                }
                Diag.log(
                    "session: connect=" + ok + " lastStatus=" + attempt.lastStatus +
                        " lastError=" + attempt.lastError
                )
                val retryCredentials = outcome.retryCredentials
                if (!ok && retryCredentials != null && Prefs.isOn(context, "extra.retry_once")) {
                    // A verified identity can pair-verify again on a fresh socket;
                    // transient and one-time sockets have no reusable identity.
                    Diag.log("session: first connect failed, retrying once")
                    say("No answer in time — retrying once…")
                    runCatching { attempt.close() }
                    attempt = newSession(target).also(::attach)
                    ok = try {
                        attempt.connect(retryCredentials)
                    } catch (error: Throwable) {
                        Diag.log("session: retry connect threw: " + error.message)
                        false
                    }
                    Diag.log(
                        "session: retry connect=" + ok + " lastStatus=" + attempt.lastStatus +
                            " lastError=" + attempt.lastError
                    )
                }
                if (!ok) runCatching { outcome.connection.close() }
                connected = ok
                ready = attempt
            }
        }
        session = ready
        if (!connected) {
            throw IOException("the Apple TV refused the session setup (SETUP/RECORD)")
        }

        val playable = prepare(context, target, raw, say)
        mediaUrl = playable
        say("Asking ${target.name} to play…")
        val played = try {
            ready.play(playable)
        } catch (error: Throwable) {
            Diag.log("play: threw " + error.message)
            false
        }
        Diag.log(
            "play: result=" + played + " playQueue=" + ready.isPlayQueueActive +
                " lastStatus=" + ready.lastStatus + " lastError=" + ready.lastError
        )
        if (!played) {
            throw IOException("the Apple TV refused the play command")
        }
    }

    override fun stop() {
        runCatching { session?.stop() }
        runCatching { session?.close() }
        session = null
        server?.stop(); server = null
        serverPort = null
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        Diag.log("session: stopped")
    }

    // ---- pairing ----

    private sealed class PairOutcome {
        data class Credentials(val credentials: PairingCredentials) : PairOutcome()
        data class PairedSession(
            val connection: AirplayConnection,
            val sharedSecret: ByteArray,
            /** Set when the socket completed pair-verify; lets a failed SETUP retry on a new socket. */
            val retryCredentials: PairingCredentials? = null
        ) : PairOutcome()
    }

    private fun airplayLog(message: String) {
        Diag.log("airplay: " + message)
    }

    private fun pair(
        context: Context,
        target: CastDevice,
        say: (String) -> Unit,
        askPin: () -> String?
    ): PairOutcome? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seed = seedOf(prefs)
        val storedLtpk = prefs.getString("ltpk:${target.host}", null)?.let {
            runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull()
        }
        val storedAtvId = prefs.getString("atvid:${target.host}", null).orEmpty()
        Diag.log("pairing: stored accessory key=" + (storedLtpk != null))

        if (storedLtpk != null && storedLtpk.size == 32) {
            say("Reconnecting to ${target.name}…")
            val known = PairingCredentials(
                clientId = CLIENT_ID,
                clientLtsk = seed,
                clientLtpk = HapCrypto.ed25519Public(seed),
                accessoryId = storedAtvId,
                accessoryLtpk = storedLtpk
            )
            val verified = verifyKnown(target, known)
            Diag.log("pairing: pair-verify with stored key=" + (verified != null))
            if (verified != null) return verified
            prefs.edit().remove("ltpk:${target.host}").remove("atvid:${target.host}").apply()
        }

        if (prefs.getBoolean("onetime:${target.host}", false)) {
            say("Pairing with ${target.name}…")
            return pairOneTime(target, seed, say, askPin)
        }

        say("Pairing with ${target.name}…")
        if (!isAppleTv(target)) {
            val conn = connect(target)
            val result = try {
                HapPairing(conn, CLIENT_NAME, log = ::airplayLog)
                    .pairSetup("3939", CLIENT_ID, seed, transient = true)
            } catch (error: Throwable) {
                PairSetupResult.Failed(error.message ?: error.javaClass.simpleName)
            }
            when (result) {
                is PairSetupResult.SessionReady -> {
                    Diag.log("pairing: transient pair-setup succeeded")
                    return PairOutcome.PairedSession(conn, result.sharedSecret)
                }
                is PairSetupResult.Paired -> {
                    runCatching { conn.close() }
                    Diag.log("pairing: transient pair-setup succeeded (stored identity)")
                    return PairOutcome.Credentials(result.credentials)
                }
                is PairSetupResult.Failed -> {
                    runCatching { conn.close() }
                    Diag.log("pairing: transient pair-setup refused (" + result.message + "), trying PIN")
                }
            }
        } else {
            // An Apple TV refuses transient pairing and then holds a short
            // pairing backoff, which made the PIN attempt's M1 fail straight
            // afterwards. Skip straight to the exchange it actually wants.
            Diag.log("pairing: Apple TV, skipping transient and going straight to PIN")
        }

        var conn = connect(target)
        var handshake = HapPairing(conn, CLIENT_NAME, log = ::airplayLog)
        var started = beginPin(handshake, say)
        var attempt = 0
        while (!started && attempt < PAIRING_RETRIES_MS.size) {
            val waitMs = PAIRING_RETRIES_MS[attempt]
            attempt++
            say("The TV is not ready to pair yet — waiting ${waitMs / 1000}s…")
            Diag.log("pairing: M1 failed, retry #" + attempt + " in " + waitMs + "ms")
            runCatching { conn.close() }
            Thread.sleep(waitMs)
            conn = connect(target)
            handshake = HapPairing(conn, CLIENT_NAME, log = ::airplayLog)
            started = beginPin(handshake, say)
        }
        Diag.log("pairing: pair-setup begin=" + started + " attempts=" + (attempt + 1))
        if (!started) {
            runCatching { conn.close() }
            throw IOException(
                "the Apple TV refused pair-setup — it may still be backing off; wait a minute and try again"
            )
        }
        say("Look at the TV for the 4-digit PIN")
        val pin = askPin()
        if (pin == null) {
            runCatching { conn.close() }
            return null
        }
        Diag.log("pairing: PIN entered (" + pin.length + " digits)")
        val result = safeComplete(handshake, pin, seed, oneTime = false)
        when (result) {
            is PairSetupResult.Paired -> {
                runCatching { conn.close() }
                prefs.edit()
                    .putString(
                        "ltpk:${target.host}",
                        Base64.encodeToString(result.credentials.accessoryLtpk, Base64.NO_WRAP)
                    )
                    .putString("atvid:${target.host}", result.credentials.accessoryId)
                    .apply()
                Diag.log("pairing: pair-setup complete, accessory id=" + result.credentials.accessoryId)
                return PairOutcome.Credentials(result.credentials)
            }
            is PairSetupResult.SessionReady -> {
                Diag.log("pairing: pair-setup returned a session key, using it")
                return PairOutcome.PairedSession(conn, result.sharedSecret)
            }
            is PairSetupResult.Failed -> {
                runCatching { conn.close() }
                Diag.log(
                    "pairing: pair-setup failed: " + result.message +
                        " (error=" + result.errorCode + ")"
                )
                if (isIdentityExchangeFailure(result)) {
                    // tvOS 27 answers the identity exchange (M5/M6) with kTLVError_Unknown
                    // even when the PIN is right. The SRP session from M1-M4 is still
                    // valid, so pair one-time instead and remember this TV needs it.
                    Diag.log("pairing: identity exchange refused, switching to one-time pairing")
                    prefs.edit().putBoolean("onetime:${target.host}", true).apply()
                    return pairOneTime(target, seed, say, askPin)
                }
                return null
            }
        }
    }

    /**
     * Runs pair-verify on a fresh connection and keeps that socket open on
     * success: the encrypted session setup continues on the same TCP stream,
     * exactly as the legacy path did.
     */
    private fun verifyKnown(target: CastDevice, credentials: PairingCredentials): PairOutcome.PairedSession? {
        var conn: AirplayConnection? = null
        return try {
            val opened = AirplayConnection.connect(target.host, target.port, CONNECT_TIMEOUT_MS)
            conn = opened
            val shared = HapPairing(opened, CLIENT_NAME, log = ::airplayLog).pairVerify(credentials)
            if (shared == null) {
                runCatching { opened.close() }
                null
            } else {
                PairOutcome.PairedSession(opened, shared, credentials)
            }
        } catch (error: Throwable) {
            runCatching { conn?.close() }
            Diag.log("pairing: pair-verify failed: " + error.message)
            null
        }
    }

    private fun beginPin(handshake: HapPairing, say: (String) -> Unit): Boolean {
        val shown = runCatching { handshake.pairPinStart() }.getOrDefault(-1)
        Diag.log("pairing: pair-pin-start status=" + shown)
        if (shown in 200..299) say("Look at the TV for the 4-digit PIN")
        val started = runCatching { handshake.beginPairSetup(transient = false) }.getOrDefault(false)
        Diag.log("pairing: begin pair-setup=" + started)
        return started
    }

    /**
     * Pair-setup that stops after M4, using the SRP session key as the session
     * root. Nothing is stored on either side, so the TV shows a fresh code for
     * every cast — but it works where the full identity exchange is refused.
     */
    private fun pairOneTime(
        target: CastDevice,
        seed: ByteArray,
        say: (String) -> Unit,
        askPin: () -> String?
    ): PairOutcome? {
        val conn = connect(target)
        val handshake = HapPairing(conn, CLIENT_NAME, log = ::airplayLog)
        val shown = runCatching { handshake.pairPinStart() }.getOrDefault(-1)
        Diag.log("pairing: pair-pin-start status=" + shown)
        if (shown in 200..299) say("Look at the TV for the 4-digit PIN")
        val started = runCatching { handshake.beginPairSetup(transient = false) }.getOrDefault(false)
        Diag.log("pairing: one-time begin=" + started)
        if (!started) {
            runCatching { conn.close() }
            throw IOException(
                "the Apple TV refused pair-setup — it may still be backing off; wait a minute and try again"
            )
        }
        say("Look at the TV for the 4-digit PIN")
        val code = askPin()
        if (code == null) {
            runCatching { conn.close() }
            return null
        }
        Diag.log("pairing: one-time code entered (" + code.length + " digits)")
        val result = safeComplete(handshake, code, seed, oneTime = true)
        if (result is PairSetupResult.SessionReady) {
            Diag.log("pairing: one-time session ready, key=" + result.sharedSecret.size + "B")
            return PairOutcome.PairedSession(conn, result.sharedSecret)
        }
        runCatching { conn.close() }
        Diag.log(
            "pairing: one-time pair-setup failed" +
                ((result as? PairSetupResult.Failed)?.message?.let { ": " + it } ?: "")
        )
        return null
    }

    private fun safeComplete(
        handshake: HapPairing,
        pin: String,
        seed: ByteArray,
        oneTime: Boolean
    ): PairSetupResult = try {
        handshake.completePairSetup(pin, CLIENT_ID, seed, oneTime = oneTime)
    } catch (error: Throwable) {
        PairSetupResult.Failed(error.message ?: error.javaClass.simpleName)
    }

    private fun isIdentityExchangeFailure(result: PairSetupResult.Failed): Boolean {
        val message = result.message.lowercase()
        if (message.contains("m6") || message.contains("m5") ||
            message.contains("identity") || message.contains("accessory")
        ) {
            return true
        }
        // kTLVError_Unknown (1) is what tvOS 27 sends for the refused M5. Wrong
        // PIN is kTLVError_Authentication (2) and must not trigger a second prompt.
        return result.errorCode == 1
    }

    private fun connect(target: CastDevice): AirplayConnection = try {
        AirplayConnection.connect(target.host, target.port, CONNECT_TIMEOUT_MS)
    } catch (error: Exception) {
        Diag.log("pairing: connect failed: " + error.message)
        throw IOException(
            "could not connect to ${target.name} at ${target.host}:${target.port}: ${error.message}",
            error
        )
    }

    private fun newSession(target: CastDevice): AirplaySession = AirplaySession(
        host = target.host,
        port = target.port,
        clientName = CLIENT_NAME,
        log = ::airplayLog
    )

    private fun attach(active: AirplaySession) {
        active.onEvent = { firstLine, body ->
            Diag.log("event: " + firstLine + " body=" + body.size + "B")
        }
        active.onConnectionLost = {
            Diag.log("session: connection lost (feedback keepalive failed)")
        }
    }

    private fun seedOf(prefs: SharedPreferences): ByteArray {
        val stored = prefs.getString("seed", null)
        if (stored != null) {
            val decoded = runCatching { Base64.decode(stored, Base64.NO_WRAP) }.getOrNull()
            if (decoded != null && decoded.size == 32) return decoded
            throw IOException("the stored pairing seed is damaged — clear PocoCast's data and pair again")
        }
        val seed = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString("seed", Base64.encodeToString(seed, Base64.NO_WRAP)).apply()
        return seed
    }

    private fun isAppleTv(device: CastDevice): Boolean {
        val model = device.model.ifEmpty {
            device.txtRecords["model"] ?: device.txtRecords["am"] ?: ""
        }
        return model.startsWith("AppleTV", ignoreCase = true) ||
            (model.isEmpty() && device.name.contains("Apple TV", ignoreCase = true))
    }

    // ---- media ----

    private fun prepare(
        context: Context,
        target: CastDevice,
        raw: String,
        say: (String) -> Unit
    ): String {
        YouTube.videoIdIn(raw)?.let { id ->
            val media = YouTube.resolve(id, say)
            media.directUrl?.let {
                Diag.log("media: YouTube gave a direct URL, the TV fetches it itself")
                return it
            }
            say("Downloading ${media.title}…")
            val dir = File(context.cacheDir, "cast").apply { mkdirs() }
            val videoFile = File(dir, "video.mp4").apply { delete() }
            val audioFile = File(dir, "audio.m4a").apply { delete() }
            download(media.videoUrl!!, videoFile, say)
            download(media.audioUrl!!, audioFile, say)
            Diag.log("media: downloaded video=" + videoFile.length() + "B audio=" + audioFile.length() + "B")
            val output = File(dir, "youtube.mp4").apply { delete() }
            val joined = Remuxer.combine(videoFile, audioFile, output, { false }) { percent ->
                say("Joining the tracks… $percent%")
            }
            Diag.log("media: joined=" + joined.file.length() + "B")
            videoFile.delete(); audioFile.delete()
            return serve(joined.file, "video/mp4", target)
        }

        val info = StreamSource.probe(raw)
        Diag.log("media: probe container=" + info.container + " " + info.describe())
        val host = runCatching { URL(raw).host }.getOrNull()
        val loopback = host == "127.0.0.1" || host == "localhost" || host == "::1"
        if (!loopback && (info.container == StreamInfo.Container.MP4 ||
                info.container == StreamInfo.Container.HLS)) {
            say("The TV can fetch this ${info.describe()} itself")
            Diag.log("media: handing the URL to the TV directly")
            return raw
        }

        say("Downloading ${info.describe()}…")
        val dir = File(context.cacheDir, "cast").apply { mkdirs() }
        val source = File(dir, "source.bin").apply { delete() }
        StreamSource.download(
            url = raw,
            dest = source,
            cancelled = { false },
            onProgress = { done, total ->
                val percent = if (total > 0) " ${done * 100 / total}%" else ""
                say("Downloading ${StreamSource.formatSize(done)}$percent")
            }
        )
        Diag.log("media: downloaded " + source.length() + "B")
        if (info.container == StreamInfo.Container.MP4) {
            return serve(source, "video/mp4", target)
        }

        say("Repackaging for the Apple TV…")
        val output = File(dir, "cast.mp4").apply { delete() }
        val result = Remuxer.remux(source, output, { false }) { percent ->
            say("Repackaging $percent%")
        }
        Diag.log("media: remuxed " + result.file.length() + "B")
        source.delete()
        return serve(result.file, "video/mp4", target)
    }

    private fun download(url: String, dest: File, say: (String) -> Unit) {
        StreamSource.download(
            url = url,
            dest = dest,
            cancelled = { false },
            onProgress = { done, total ->
                val percent = if (total > 0) " ${done * 100 / total}%" else ""
                say("Downloading ${StreamSource.formatSize(done)}$percent")
            }
        )
    }

    private fun serve(file: File, mime: String, target: CastDevice): String {
        val total = file.length()
        val http = LanMediaServer(file, mime) { message -> Diag.log("media: " + message) }
        val port = http.start()
        server?.stop()
        server = http
        serverPort = port
        val ip = LanAddress.pickLanIpForTarget(LanAddress.localIpv4Addresses(), target.host)
            ?: throw IOException("no LAN address to serve the video from")
        val url = "http://$ip:$port${http.path}"
        Diag.log("media: serving " + total + "B at " + url)
        return url
    }

    private fun keepAwake(context: Context) {
        if (wakeLock?.isHeld == true) return
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pococast:cast")
            .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
    }

    companion object {
        private const val PREFS = "pococast"
        private const val CLIENT_NAME = "PocoCast"
        /** Same client id the legacy handshake used, so earlier pairings stay valid. */
        private const val CLIENT_ID = "PocoCast-Android"
        private const val CONNECT_TIMEOUT_MS = 5000
        /** Pairing backoff after a refused attempt; TV clears it within ~30s. */
        private val PAIRING_RETRIES_MS = longArrayOf(5_000L, 15_000L, 30_000L)
    }
}
