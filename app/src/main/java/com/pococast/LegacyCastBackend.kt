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
import android.os.PowerManager
import android.util.Base64
import com.airsonic.sender.api.AirDevice
import com.airsonic.sender.api.DeviceListener
import com.airsonic.sender.api.DeviceType
import com.airsonic.sender.discovery.AirplayDiscovery
import com.airsonic.sender.discovery.pickLanIpForTarget
import com.airsonic.sender.pairing.PairingHandshake
import com.airsonic.sender.streaming.AirplayVideoController
import com.airsonic.sender.streaming.LocalMediaHttpServer
import com.airsonic.sender.streaming.RangeSource
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * The original PocoCast path: discovery, pairing, media prep and playback all
 * go through the AirSonic sender library in `sender/`. Behaviour is kept as it
 * was before the backend split; only device handling is translated to
 * [CastDevice] at the edge so the UI no longer sees AirSonic types.
 */
class LegacyCastBackend(private val appContext: Context) : CastBackend {

    private var discovery: AirplayDiscovery? = null
    private var video: AirplayVideoController? = null
    private var server: LocalMediaHttpServer? = null
    private var serverPort: Int? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var target: AirDevice? = null
    private var mediaUrl: String? = null

    private val legacyDevices = ConcurrentHashMap<String, AirDevice>()
    private val deviceLock = Any()
    private val _devices = mutableListOf<CastDevice>()

    override val devices: List<CastDevice>
        get() = synchronized(deviceLock) { _devices.toList() }

    /** Summary for the diagnostic file. */
    override fun about(): String = buildString {
        val device = target
        appendLine(
            "selected: " + (device?.let {
                it.name + " " + it.host + ":" + it.port + " type=" + it.type +
                    " caps=" + it.capabilities + " txt=" + it.txtRecords
            } ?: "none")
        )
        appendLine(
            "controller: " + (video?.let {
                "lastStatus=" + it.lastStatus + " lastError=" + it.lastError
            } ?: "none")
        )
        appendLine(
            "media server: " + (server?.let { "port=" + serverPort + " path=" + it.path } ?: "none")
        )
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

    private fun listener(onChanged: () -> Unit, onError: (String) -> Unit) = object : DeviceListener {
        override fun onDeviceFound(device: AirDevice) {
            Diag.log("discovery: found " + device.name + " " + device.host + ":" + device.port)
            val mapped = device.toCastDevice()
            legacyDevices[mapped.id] = device
            synchronized(deviceLock) {
                _devices.removeAll { it.id == mapped.id }
                _devices.add(mapped)
            }
            onChanged()
        }

        override fun onDeviceLost(device: AirDevice) {
            Diag.log("discovery: lost " + device.name)
            legacyDevices.keys.toList().forEach { key ->
                val known = legacyDevices[key]
                if (known != null && (known.name == device.name || known.id == device.id)) {
                    legacyDevices.remove(key)
                }
            }
            synchronized(deviceLock) { _devices.removeAll { it.name == device.name } }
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
        castLegacy(context, target.toLegacyDevice(), raw, say, askPin)
    }

    private fun AirDevice.toCastDevice(): CastDevice = CastDevice(
        id = id,
        name = name,
        host = host,
        port = port,
        model = txtRecords["model"] ?: txtRecords["am"] ?: "",
        txtRecords = txtRecords
    )

    private fun CastDevice.toLegacyDevice(): AirDevice {
        legacyDevices[id]?.let { return it }
        val model = txtRecords["model"] ?: txtRecords["am"] ?: ""
        val type = when {
            model.startsWith("AppleTV", ignoreCase = true) -> DeviceType.APPLE_TV
            name.contains("Apple TV", ignoreCase = true) && model.isEmpty() -> DeviceType.APPLE_TV
            else -> DeviceType.UNKNOWN
        }
        return AirDevice(
            name = name,
            host = host,
            port = port,
            type = type,
            txtRecords = txtRecords
        )
    }

    /** Casts [raw] to [target]; [askPin] runs on the caller's thread and blocks for the PIN. */
    private fun castLegacy(
        context: Context,
        target: AirDevice,
        raw: String,
        say: (String) -> Unit,
        askPin: () -> String?
    ) {
        this.target = target
        Recents.rememberTv(context, target.host, target.name)
        if (Prefs.isOn(context, "extra.history")) Recents.remember(context, raw)
        Diag.log("cast: backend=airsonic target=" + target.name + " " + target.host + ":" + target.port +
            " type=" + target.type + " caps=" + target.capabilities)
        Diag.log("cast: input=" + raw.take(160))

        if (Prefs.isOn(context, "extra.keep_awake")) keepAwake(context)
        val handshake = pair(context, target, say, askPin)
            ?: throw IOException("pairing with ${target.name} failed")
        Diag.log("pairing: completed, sessionKey=" + (handshake.sessionKey?.size ?: 0) + "B")

        say("Setting up the AirPlay session…")
        var controller = AirplayVideoController(target.host, handshake)
        val attach = {
            controller.onEvent = { firstLine, body ->
                Diag.log("event: " + firstLine + " body=" + body.size + "B")
            }
            controller.onConnectionLost = {
                Diag.log("session: connection lost (feedback keepalive failed)")
            }
        }
        attach()
        var connected = controller.connect()
        Diag.log("session: connect=" + connected + " lastStatus=" + controller.lastStatus +
            " lastError=" + controller.lastError)
        if (!connected && Prefs.isOn(context, "extra.retry_once")) {
            // The first SETUP after a long idle is the one that times out; a fresh
            // socket straight away is the cheapest way to find out if it was idle.
            Diag.log("session: first connect failed, retrying once")
            say("No answer in time — retrying once…")
            runCatching { controller.close() }
            controller = AirplayVideoController(target.host, handshake)
            attach()
            connected = controller.connect()
            Diag.log("session: retry connect=" + connected + " lastStatus=" +
                controller.lastStatus + " lastError=" + controller.lastError)
        }
        if (!connected) {
            throw IOException("the Apple TV refused the session setup (SETUP/RECORD)")
        }
        video = controller

        val playable = prepare(context, target, raw, say)
        mediaUrl = playable
        say("Asking ${target.name} to play…")
        val played = controller.play(playable)
        Diag.log("play: result=" + played + " lastStatus=" + controller.lastStatus +
            " lastError=" + controller.lastError)
        if (!played) {
            throw IOException("the Apple TV refused the play command")
        }
    }

    override fun stop() {
        runCatching { video?.stop() }
        runCatching { video?.close() }
        video = null
        server?.stop(); server = null
        serverPort = null
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        Diag.log("session: stopped")
    }

    // ---- pairing ----

    private fun pair(
        context: Context,
        target: AirDevice,
        say: (String) -> Unit,
        askPin: () -> String?
    ): PairingHandshake? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seed = seedOf(prefs)
        val storedLtpk = prefs.getString("ltpk:${target.host}", null)
            ?.let { Base64.decode(it, Base64.NO_WRAP) }
        Diag.log("pairing: stored accessory key=" + (storedLtpk != null))

        if (storedLtpk != null) {
            say("Reconnecting to ${target.name}…")
            val known = handshake(target, seed).apply { knownAccessoryLtpk = storedLtpk }
            val verified = known.pairVerify { step ->
                if (step is PairingHandshake.Step.Failure) Diag.log("pairing: verify failed " + step.message)
            }
            Diag.log("pairing: pair-verify with stored key=" + verified +
                " lastPinStart=" + known.lastPinStartStatus)
            if (verified) return known
            prefs.edit().remove("ltpk:${target.host}").apply()
        }

        if (prefs.getBoolean("onetime:${target.host}", false)) {
            say("Pairing with ${target.name}…")
            return pairOneTime(target, seed, say, askPin)
        }

        say("Pairing with ${target.name}…")
        if (!isAppleTv(target)) {
            val open = handshake(target, seed)
            if (open.pairSetup("3939", onStep = {}, transient = true)) {
                Diag.log("pairing: transient pair-setup succeeded")
                return open
            }
            Diag.log("pairing: transient pair-setup refused, trying PIN")
        } else {
            // An Apple TV refuses transient pairing and then holds a short
            // pairing backoff, which made the PIN attempt's M1 fail straight
            // afterwards. Skip straight to the exchange it actually wants.
            Diag.log("pairing: Apple TV, skipping transient and going straight to PIN")
        }

        var pinHs = beginPinPairing(target, seed, say)
        var started = pinHs.pairSetupBegin(stepLogger())
        var attempt = 0
        while (!started && attempt < PAIRING_RETRIES_MS.size) {
            val waitMs = PAIRING_RETRIES_MS[attempt]
            attempt++
            say("The TV is not ready to pair yet — waiting ${waitMs / 1000}s…")
            Diag.log("pairing: M1 failed, retry #" + attempt + " in " + waitMs + "ms")
            Thread.sleep(waitMs)
            pinHs = beginPinPairing(target, seed, say)
            started = pinHs.pairSetupBegin(stepLogger())
        }
        Diag.log(
            "pairing: pair-setup begin=" + started + " attempts=" + (attempt + 1) +
                " pinStartStatus=" + pinHs.lastPinStartStatus
        )
        if (!started) {
            throw IOException(
                "the Apple TV refused pair-setup — it may still be backing off; wait a minute and try again"
            )
        }
        say("Look at the TV for the 4-digit PIN")
        val pin = askPin() ?: return null
        Diag.log("pairing: PIN entered (" + pin.length + " digits)")
        if (!pinHs.pairSetupWithPin(pin, stepLogger())) {
            // tvOS 27 answers the identity exchange (M5) with kTLVError_Unknown even
            // when the PIN is right, so it will not store us as a controller. The
            // SRP session from M1-M4 is still valid, so pair one-time instead and
            // remember that this TV needs it.
            Diag.log("pairing: identity exchange refused, switching to one-time pairing")
            prefs.edit().putBoolean("onetime:${target.host}", true).apply()
            return pairOneTime(target, seed, say, askPin)
        }
        pinHs.lastAccessoryLtpk?.let {
            prefs.edit().putString("ltpk:${target.host}", Base64.encodeToString(it, Base64.NO_WRAP)).apply()
        }
        val verified = handshake(target, seed).apply { knownAccessoryLtpk = pinHs.lastAccessoryLtpk }
        val ok = verified.pairVerify { }
        Diag.log("pairing: pair-verify after PIN=" + ok)
        return if (ok) verified else null
    }

    /**
     * Pair-setup that stops after M4, using the SRP session key as the session
     * root. Nothing is stored on either side, so the TV shows a fresh code for
     * every cast — but it works where the full identity exchange is refused.
     */
    private fun pairOneTime(
        target: AirDevice,
        seed: ByteArray,
        say: (String) -> Unit,
        askPin: () -> String?
    ): PairingHandshake? {
        val once = beginPinPairing(target, seed, say)
        val code = askPin() ?: return null
        Diag.log("pairing: one-time code entered (" + code.length + " digits)")
        if (!once.pairSetup(code, stepLogger(), oneTime = true)) {
            Diag.log("pairing: one-time pair-setup failed")
            return null
        }
        Diag.log("pairing: one-time session ready, key=" + (once.sessionKey?.size ?: 0) + "B")
        return once
    }

    private fun handshake(target: AirDevice, seed: ByteArray) =
        PairingHandshake(target.host, target.port, "PocoCast-Android", seed)

    private fun isAppleTv(device: AirDevice): Boolean =
        device.type == DeviceType.APPLE_TV ||
            device.txtRecords["model"]?.startsWith("AppleTV", ignoreCase = true) == true

    /**
     * /pair-pin-start is what puts a 4-digit code on the TV. Without it an Apple
     * TV never enters pairing mode and the pair-setup M1 below is answered with
     * an error TLV, which reads on screen as "no PIN ever appears".
     */
    private fun beginPinPairing(
        target: AirDevice,
        seed: ByteArray,
        say: (String) -> Unit
    ): PairingHandshake {
        val handshake = handshake(target, seed)
        val shown = handshake.pairPinStart()
        Diag.log(
            "pairing: pair-pin-start=" + shown + " status=" + handshake.lastPinStartStatus
        )
        if (shown) say("Look at the TV for the 4-digit PIN")
        return handshake
    }

    private fun stepLogger(): (PairingHandshake.Step) -> Unit = { step ->
        val text = when (step) {
            is PairingHandshake.Step.Info -> step.message
            is PairingHandshake.Step.Success -> step.message
            is PairingHandshake.Step.Failure -> "FAILED: " + step.message
        }
        Diag.log("pairing: " + text)
    }

    private fun seedOf(prefs: android.content.SharedPreferences): ByteArray {
        prefs.getString("seed", null)?.let { return Base64.decode(it, Base64.NO_WRAP) }
        val seed = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString("seed", Base64.encodeToString(seed, Base64.NO_WRAP)).apply()
        return seed
    }

    // ---- media ----

    private fun prepare(
        context: Context,
        target: AirDevice,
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

    private fun serve(file: File, mime: String, target: AirDevice): String {
        val total = file.length()
        val source = object : RangeSource {
            override val length: Long = total
            override val mimeType: String = mime
            override fun open(offset: Long): InputStream {
                Diag.log("media: TV requested offset=" + offset + " of " + total + "B (" + mime + ")")
                val base = FileInputStream(file).apply { channel.position(offset) }
                return object : FilterInputStream(base) {
                    private var served = 0L
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n > 0) served += n
                        return n
                    }
                    override fun close() {
                        Diag.log("media: stream closed after " + served + "B")
                        super.close()
                    }
                }
            }
        }
        val http = LocalMediaHttpServer(source)
        val port = http.start()
        server?.stop()
        server = http
        serverPort = port
        val ip = pickLanIpForTarget(localAddresses(), target.host)
            ?: throw IOException("no LAN address to serve the video from")
        val url = "http://$ip:$port${http.path}"
        Diag.log("media: serving " + total + "B at " + url)
        return url
    }

    private fun localAddresses(): List<String> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .filter { !it.isLoopbackAddress }
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    private fun keepAwake(context: Context) {
        if (wakeLock?.isHeld == true) return
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pococast:cast")
            .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
    }

    companion object {
        private const val PREFS = "pococast"
        /** Pairing backoff after a refused attempt; TV clears it within ~30s. */
        private val PAIRING_RETRIES_MS = longArrayOf(5_000L, 15_000L, 30_000L)
    }
}
