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

package com.pococast.airplay.session

import com.pococast.airplay.events.EventChannel
import com.pococast.airplay.pairing.HapPairing
import com.pococast.airplay.pairing.PairingCredentials
import com.pococast.airplay.plist.BinaryPlist
import com.pococast.airplay.rtsp.RtspMessages
import com.pococast.airplay.timing.TimingServer
import com.pococast.airplay.transport.AirplayConnection
import com.pococast.airplay.transport.HttpResponse
import java.io.Closeable
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One AirPlay 2 video session with a receiver.
 *
 * The class owns the control connection (HAP-encrypted after pair-verify or a
 * transient/one-time pair-setup), the NTP timing server, the event channel and
 * the `/feedback` keepalive. [play] first tries the tvOS 26+ play-queue command
 * path and falls back to the legacy `/play` path when any play-queue step is
 * refused.
 *
 * Public methods block and are safe to call from a worker thread. All requests
 * share one encrypted socket, so they are serialised with [sendLock].
 */
class AirplaySession(
    private val host: String,
    private val port: Int,
    private val clientName: String = "PocoCast",
    private val feedbackIntervalMs: Long = 2_000L,
    private val postPlayRateRepeatMs: Long = 1_500L,
    private val log: (String) -> Unit = {}
) : Closeable {

    /** Receiver-pushed event bodies: first line of the event request, body bytes. */
    @Volatile var onEvent: ((firstLine: String, body: ByteArray) -> Unit)? = null

    /** Called once if the feedback keepalive fails twice in a row. */
    @Volatile var onConnectionLost: (() -> Unit)? = null

    @Volatile var lastStatus: Int = -1
        private set
    @Volatile var lastError: String = ""
        private set

    @Volatile var isConnected: Boolean = false
        private set

    /** True when the last successful [play] used the play-queue command flow. */
    @Volatile var isPlayQueueActive: Boolean = false
        private set

    /** UDP port of the timing server announced in SETUP #1. */
    @Volatile var timingPort: Int = 0
        private set

    val feedbackCount: Int get() = feedbackOk.get()

    private val sendLock = Any()
    private val cseq = AtomicLong(0)
    private val feedbackOk = AtomicInteger(0)

    private val sessionUuid = UUID.randomUUID().toString().uppercase(Locale.US)
    private val correlationUuid = UUID.randomUUID().toString().uppercase(Locale.US)
    private val playSessionId = UUID.randomUUID().toString().lowercase(Locale.US)
    private val rtspSessionId: Long = SecureRandom().nextLong() and 0xFFFFFFFFL
    private val senderDeviceId: String = randomSenderDeviceId()
    private val dacpId: String = "%016X".format(Locale.US, SecureRandom().nextLong())

    @Volatile private var localIp: String = "0.0.0.0"
    @Volatile private var connection: AirplayConnection? = null
    @Volatile private var sharedSecret: ByteArray? = null
    @Volatile private var timingServer: TimingServer? = null
    @Volatile private var eventChannel: EventChannel? = null
    @Volatile private var playQueueStreamId: Int? = null
    @Volatile private var keepaliveStop = false
    @Volatile private var keepaliveStarted = false
    private var keepaliveThread: Thread? = null

    /**
     * Opens a fresh TCP connection to the receiver, runs HAP pair-verify with
     * [credentials], enables control encryption and sets up the session.
     */
    fun connect(credentials: PairingCredentials): Boolean {
        close()
        return try {
            val conn = AirplayConnection.connect(host, port)
            connection = conn
            localIp = runCatching { conn.localAddress.hostAddress }.getOrNull() ?: "0.0.0.0"
            val shared = HapPairing(conn, clientName, log).pairVerify(credentials)
            if (shared == null) {
                lastError = "pair-verify failed"
                log("pair-verify failed")
                runCatching { conn.close() }
                connection = null
                return false
            }
            sharedSecret = shared
            conn.upgrade(shared)
            val ok = setupSession(conn, shared)
            if (!ok) {
                closeInternal()
                return false
            }
            true
        } catch (t: Throwable) {
            lastError = "connect failed: ${t.javaClass.simpleName}: ${t.message}"
            log(lastError)
            closeInternal()
            false
        }
    }

    /**
     * Uses an already-open pairing connection whose pair-setup ended after M4
     * (transient or one-time PIN pairing). The same socket is upgraded with
     * the SRP session key, then the normal session setup runs on it.
     */
    fun connectPaired(conn: AirplayConnection, shared: ByteArray): Boolean {
        closeInternal(closeConnection = false)
        return try {
            connection = conn
            sharedSecret = shared
            localIp = runCatching { conn.localAddress.hostAddress }.getOrNull() ?: "0.0.0.0"
            conn.upgrade(shared)
            val ok = setupSession(conn, shared)
            if (!ok) {
                closeInternal()
                return false
            }
            true
        } catch (t: Throwable) {
            lastError = "connect failed: ${t.javaClass.simpleName}: ${t.message}"
            log(lastError)
            closeInternal()
            false
        }
    }

    /**
     * Plays [url] on the receiver. Tries the tvOS 26+ play-queue flow first and
     * falls back to the legacy `/play` + `/rate` flow. Blocks until the receiver
     * answered the commands.
     */
    fun play(url: String, startPositionSeconds: Double = 0.0): Boolean {
        if (!isConnected) {
            lastError = "not connected"
            return false
        }
        if (playViaPlayQueue(url, startPositionSeconds)) {
            isPlayQueueActive = true
            return true
        }
        log("play-queue flow failed, falling back to legacy /play")
        isPlayQueueActive = false
        return playLegacy(url, startPositionSeconds)
    }

    /** 1 = play, 0 = pause. Uses setRate on the play-queue stream, /rate otherwise. */
    fun rate(value: Int): Boolean {
        if (isPlayQueueActive && playQueueStreamId != null) {
            val resp = sendCommand(mapOf("type" to "setRate", "rate" to value.toDouble()))
            return resp?.isSuccess == true
        }
        return httpReq("POST", "/rate?value=" + String.format(Locale.US, "%.6f", value.toDouble()))
            ?.isSuccess == true
    }

    /** Seeks the legacy playback path. */
    fun scrub(positionSeconds: Double): Boolean =
        httpReq("POST", "/scrub?position=$positionSeconds")?.isSuccess == true

    /** Stops playback on the receiver. */
    fun stop(): Boolean = httpReq("POST", "/stop", ByteArray(0))?.isSuccess == true

    /**
     * Position and duration in seconds from `/playback-info`. Returns null on
     * the play-queue path, where tvOS 26 answers `/playback-info` with 500 and
     * reports state through the event channel instead.
     */
    fun playbackInfo(): Pair<Double, Double>? {
        if (isPlayQueueActive) return null
        val resp = httpReq("GET", "/playback-info", ByteArray(0)) ?: return null
        if (!resp.isSuccess) return null
        val map = runCatching { BinaryPlist.decode(resp.body) as? Map<*, *> }.getOrNull() ?: return null
        val position = (map["position"] as? Number)?.toDouble() ?: 0.0
        val duration = (map["duration"] as? Number)?.toDouble() ?: 0.0
        return position to duration
    }

    override fun close() = closeInternal(closeConnection = true)

    // ---- session setup ----

    private fun setupSession(conn: AirplayConnection, shared: ByteArray): Boolean {
        val timing = TimingServer()
        timingServer = timing
        val boundTimingPort = runCatching { timing.start() }.getOrDefault(0)
        timingPort = boundTimingPort
        if (boundTimingPort <= 0) {
            lastError = "could not start the timing server"
            log(lastError)
            return false
        }

        val previousTimeout = conn.soTimeoutMs
        conn.soTimeoutMs = SETUP_TIMEOUT_MS
        val setupBody = BinaryPlist.encode(
            RtspMessages.sessionSetupBody(
                deviceId = senderDeviceId,
                sessionUuid = sessionUuid,
                correlationUuid = correlationUuid,
                timingPort = boundTimingPort,
                name = clientName
            )
        )
        val setup = rtsp("SETUP", setupBody, RtspMessages.BPLIST_CONTENT_TYPE)
        conn.soTimeoutMs = previousTimeout
        if (setup == null || !setup.isSuccess) {
            lastError = "SETUP #1 failed: ${lastError.ifEmpty { "no response" }}"
            log(lastError)
            return false
        }
        val eventPort = RtspMessages.parseEventPort(setup.body)
        log("SETUP #1 ok, eventPort=$eventPort, timingPort=$boundTimingPort")

        if (eventPort > 0) startEventChannel(eventPort, shared)

        // RECORD can go unanswered on real receivers; do not fail the session.
        val record = rtsp("RECORD")
        log("RECORD -> ${record?.statusCode ?: "no response"}")

        isConnected = true
        startKeepalive()
        return true
    }

    private fun startEventChannel(eventPort: Int, shared: ByteArray) {
        var attempt = 0
        while (attempt < EVENT_CONNECT_ATTEMPTS) {
            attempt++
            val channel = EventChannel(
                host = host,
                port = eventPort,
                sharedSecret = shared,
                onEvent = { firstLine, body ->
                    log("event: $firstLine body=${body.size}B")
                    runCatching { onEvent?.invoke(firstLine, body) }
                },
                log = log
            )
            if (channel.start()) {
                eventChannel = channel
                log("event channel connected to $host:$eventPort")
                return
            }
            runCatching { channel.close() }
            if (attempt < EVENT_CONNECT_ATTEMPTS) {
                runCatching { Thread.sleep(EVENT_CONNECT_RETRY_MS) }
            }
        }
        log("event channel could not connect to $host:$eventPort; continuing")
    }

    private fun startKeepalive() {
        if (keepaliveStarted) return
        keepaliveStarted = true
        keepaliveStop = false
        keepaliveThread = Thread({
            var failures = 0
            while (!keepaliveStop) {
                try {
                    Thread.sleep(feedbackIntervalMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (keepaliveStop) break
                val ok = feedback()
                failures = if (ok) 0 else failures + 1
                if (failures >= 2 && !keepaliveStop) {
                    log("feedback failed twice; reporting connection lost")
                    runCatching { onConnectionLost?.invoke() }
                    break
                }
            }
        }, "pococast-airplay-feedback").apply {
            isDaemon = true
            start()
        }
    }

    private fun feedback(): Boolean {
        val resp = request(
            method = "POST",
            target = "/feedback",
            protocol = "RTSP/1.0",
            headers = linkedMapOf(
                "CSeq" to nextCSeq(),
                "User-Agent" to RtspMessages.USER_AGENT_COMMAND,
                "DACP-ID" to dacpId,
                "Active-Remote" to "1",
                "Client-Instance" to dacpId
            )
        )
        val ok = resp?.isSuccess == true
        if (ok) feedbackOk.incrementAndGet()
        return ok
    }

    // ---- playback flows ----

    private fun playViaPlayQueue(url: String, startPositionSeconds: Double): Boolean {
        val streamId = setupPlayQueueStream() ?: return false
        playQueueStreamId = streamId
        log("SETUP #2 ok, streamID=$streamId")

        val itemUuid = UUID.randomUUID().toString().uppercase(Locale.US)
        val commands = RtspMessages.playQueueCommands(url, startPositionSeconds, itemUuid)
        for (command in commands) {
            val resp = sendCommand(command) ?: return false
            if (!resp.isSuccess) {
                log("/command ${command["type"]} -> ${resp.statusCode}")
                return false
            }
        }

        // Real receivers sometimes reset the rate to 0 while the item loads;
        // repeating setRate after a short pause settles it into Playing.
        if (postPlayRateRepeatMs > 0) {
            repeat(2) {
                try {
                    Thread.sleep(postPlayRateRepeatMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@repeat
                }
                sendCommand(mapOf("type" to "setRate", "rate" to 1.0))
            }
        }
        return true
    }

    private fun setupPlayQueueStream(): Int? {
        val body = BinaryPlist.encode(RtspMessages.remoteControlStreamSetupBody(senderDeviceId))
        val resp = rtsp("SETUP", body, RtspMessages.BPLIST_CONTENT_TYPE) ?: return null
        if (!resp.isSuccess) {
            log("SETUP #2 -> ${resp.statusCode}")
            return null
        }
        val streamId = RtspMessages.parseFirstStreamId(resp.body)
        if (streamId == null) log("SETUP #2 response had no streams[0].streamID")
        return streamId
    }

    private fun playLegacy(url: String, startPositionSeconds: Double): Boolean {
        val body = BinaryPlist.encode(RtspMessages.legacyPlayBody(url, startPositionSeconds))
        val play = httpReq("POST", "/play", body, RtspMessages.BPLIST_CONTENT_TYPE)
        if (play == null || !play.isSuccess) {
            log("legacy /play -> ${play?.statusCode ?: "no response"}")
            return false
        }
        httpReq(
            "PUT",
            "/setProperty?isInterestedInDateRange",
            BinaryPlist.encode(mapOf("value" to true)),
            RtspMessages.BPLIST_CONTENT_TYPE
        )
        httpReq(
            "PUT",
            "/setProperty?actionAtItemEnd",
            BinaryPlist.encode(mapOf("value" to 0)),
            RtspMessages.BPLIST_CONTENT_TYPE
        )
        val rate = httpReq("POST", "/rate?value=1.000000")
        if (rate == null || !rate.isSuccess) {
            log("legacy /rate -> ${rate?.statusCode ?: "no response"}")
            return false
        }
        return true
    }

    private fun sendCommand(command: Map<String, Any?>): HttpResponse? {
        val streamId = playQueueStreamId ?: return null
        return request(
            method = "POST",
            target = "/command",
            protocol = "HTTP/1.1",
            headers = linkedMapOf(
                "CSeq" to nextCSeq(),
                "DACP-ID" to dacpId,
                "Active-Remote" to "1",
                "Client-Instance" to dacpId,
                "User-Agent" to RtspMessages.USER_AGENT_COMMAND,
                "X-Apple-ProtocolVersion" to "1",
                "X-Apple-Session-ID" to sessionUuid,
                "X-Apple-StreamID" to streamId.toString(),
                "Content-Type" to RtspMessages.BPLIST_CONTENT_TYPE
            ),
            body = RtspMessages.commandEnvelope(command)
        )
    }

    // ---- request helpers ----

    private fun rtsp(method: String, body: ByteArray = ByteArray(0), contentType: String? = null): HttpResponse? {
        val headers = linkedMapOf(
            "CSeq" to nextCSeq(),
            "User-Agent" to RtspMessages.USER_AGENT_COMMAND,
            "DACP-ID" to dacpId,
            "Active-Remote" to "1",
            "Client-Instance" to dacpId
        )
        if (contentType != null) headers["Content-Type"] = contentType
        return request(method, "rtsp://$localIp/$rtspSessionId", "RTSP/1.0", headers, body)
    }

    private fun legacyHeaders(contentType: String? = null): Map<String, String> {
        val headers = linkedMapOf(
            "User-Agent" to RtspMessages.USER_AGENT_LEGACY,
            "X-Apple-Session-ID" to playSessionId,
            "X-Apple-ProtocolVersion" to "1",
            "X-Apple-Stream-ID" to "1"
        )
        if (contentType != null) headers["Content-Type"] = contentType
        return headers
    }

    private fun httpReq(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        contentType: String? = null
    ): HttpResponse? = request(method, path, "HTTP/1.1", legacyHeaders(contentType), body)

    private fun request(
        method: String,
        target: String,
        protocol: String,
        headers: Map<String, String>,
        body: ByteArray = ByteArray(0)
    ): HttpResponse? {
        val conn = connection ?: run {
            lastError = "no connection"
            return null
        }
        return synchronized(sendLock) {
            try {
                val resp = conn.request(method, target, protocol, headers, body)
                lastStatus = resp.statusCode
                lastError = "status=${resp.statusCode}"
                log("$method $target -> ${resp.statusCode} (${resp.body.size}B)")
                resp
            } catch (t: Throwable) {
                lastStatus = -1
                lastError = "exc:${t.javaClass.simpleName}:${t.message}"
                log("$method $target failed: ${t.javaClass.simpleName}: ${t.message}")
                null
            }
        }
    }

    private fun nextCSeq(): String = cseq.getAndIncrement().toString()

    private fun closeInternal(closeConnection: Boolean = true) {
        keepaliveStop = true
        keepaliveStarted = false
        keepaliveThread?.interrupt()
        keepaliveThread = null
        val evt = eventChannel
        eventChannel = null
        runCatching { evt?.close() }
        val timing = timingServer
        timingServer = null
        runCatching { timing?.close() }
        if (closeConnection) {
            val conn = connection
            connection = null
            runCatching { conn?.close() }
        } else {
            connection = null
        }
        sharedSecret = null
        playQueueStreamId = null
        isPlayQueueActive = false
        isConnected = false
    }

    private companion object {
        const val SETUP_TIMEOUT_MS = 20_000
        const val EVENT_CONNECT_ATTEMPTS = 5
        const val EVENT_CONNECT_RETRY_MS = 250L

        /** Locally administered, unicast MAC; receivers only check the format. */
        fun randomSenderDeviceId(): String {
            val bytes = ByteArray(6).also { SecureRandom().nextBytes(it) }
            bytes[0] = ((bytes[0].toInt() and 0xFC) or 0x02).toByte()
            return bytes.joinToString(":") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
        }
    }
}
