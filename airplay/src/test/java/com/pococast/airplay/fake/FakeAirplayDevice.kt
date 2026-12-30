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

package com.pococast.airplay.fake

import com.pococast.airplay.crypto.HapCrypto
import com.pococast.airplay.pairing.Tlv8
import com.pococast.airplay.plist.BinaryPlist
import com.pococast.airplay.transport.HapChannel
import com.pococast.airplay.transport.HttpCodec
import com.pococast.airplay.transport.HttpMessageReader
import com.pococast.airplay.transport.HttpRequest
import com.pococast.airplay.transport.HttpResponse
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-process AirPlay receiver for JVM tests. It speaks the same HAP pair-setup,
 * pair-verify, encrypted RTSP and play-queue protocol as the real sender's peer
 * and records everything it receives so tests can assert the wire sequence.
 *
 * Server identity constants come from pyatv's test receiver
 * (`pyatv/auth/server_auth.py`): PIN 1111, Ed25519 seed 0xaa * 32, identifier
 * `5D797FD3-3538-427E-A47B-A32FC6CF3A6A`.
 */
class FakeAirplayDevice(
    val pin: Int = DEFAULT_PIN,
    val requirePairVerify: Boolean = true,
    val failPlayQueueCommand: Boolean = false,
    val failPlayQueueSetup: Boolean = false,
    val failRecordResponse: Boolean = false
) : Closeable {

    /** When true, PIN pair-setup stops after M4 and upgrades the socket to HAP. */
    @Volatile var oneTimePairing: Boolean = false

    private val serverSocket = ServerSocket(0, 50, LOOPBACK)
    val port: Int get() = serverSocket.localPort

    /** Every request as `"METHOD target"`, in arrival order. */
    val requests = CopyOnWriteArrayList<String>()
    val requestHeaders = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
    val clientNames = CopyOnWriteArrayList<String>()
    val commands = CopyOnWriteArrayList<Map<String, Any?>>()
    val setupBodies = CopyOnWriteArrayList<Map<String, Any?>>()
    val setPropertyBodies = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
    val rateQueries = CopyOnWriteArrayList<String>()
    val eventResponses = CopyOnWriteArrayList<HttpResponse>()

    @Volatile var lastPlayBody: Map<String, Any?>? = null
    @Volatile var playUrl: String? = null
    @Volatile var feedbackCount: Int = 0
        private set
    @Volatile var timingPort: Int = 0
        private set
    @Volatile var pairedClientId: String? = null
        private set
    @Volatile var pairedClientLtpk: ByteArray? = null
        private set
    @Volatile var pairVerifySucceeded: Boolean = false
        private set
    @Volatile var lastEventResponse: HttpResponse? = null
        private set
    @Volatile var eventPushCount: Int = 0
        private set

    private val controlSockets = CopyOnWriteArrayList<Socket>()
    private val eventSockets = CopyOnWriteArrayList<Socket>()
    @Volatile private var closed = false
    @Volatile private var sessionSharedSecret: ByteArray? = null
    @Volatile private var eventChannel: HapChannel? = null
    @Volatile private var eventReader: HttpMessageReader? = null
    private val eventLock = Any()
    private val eventPushSeq = AtomicInteger(0)
    private var eventServerSocket: ServerSocket? = null
    @Volatile private var eventPort: Int = 0
    private val acceptThread: Thread

    init {
        acceptThread = Thread({ acceptLoop() }, "fake-airplay-accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun acceptLoop() {
        while (!closed && !serverSocket.isClosed) {
            val socket = try {
                serverSocket.accept()
            } catch (_: Throwable) {
                break
            }
            controlSockets.add(socket)
            Thread({ ControlConnection(socket).run() }, "fake-airplay-control").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Closes every control socket, as if the receiver dropped the connection. */
    fun dropControlConnections() {
        for (socket in controlSockets) runCatching { socket.close() }
    }

    /**
     * Sends one 32-byte NTP-style timing request to the sender's advertised
     * timing port and returns the raw reply, or null when no port was seen.
     */
    fun probeTiming(): ByteArray? {
        val port = timingPort
        if (port <= 0) return null
        return try {
            DatagramSocket().use { udp ->
                udp.soTimeout = 2_000
                val request = ByteArray(32)
                request[0] = 0x80.toByte()
                request[1] = 0xD2.toByte()
                request[2] = 0
                request[3] = 1
                val now = ntpNow()
                for (i in 0 until 8) {
                    request[24 + i] = ((now ushr (8 * (7 - i))) and 0xFF).toByte()
                }
                udp.send(DatagramPacket(request, request.size, LOOPBACK, port))
                val buf = ByteArray(64)
                val reply = DatagramPacket(buf, buf.size)
                udp.receive(reply)
                buf.copyOf(reply.length)
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Pushes an RTSP-style request to the sender over the event channel and
     * waits for the sender's 200 response. Returns null when the event channel
     * is not connected or the sender does not answer.
     */
    fun pushEvent(
        requestLine: String = "POST /command RTSP/1.0",
        body: ByteArray = ByteArray(0)
    ): HttpResponse? {
        synchronized(eventLock) {
            var channel = eventChannel
            val deadline = System.currentTimeMillis() + 3_000
            while (channel == null && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    break
                }
                channel = eventChannel
            }
            val ch = channel ?: return null
            val reader = eventReader ?: return null
            val parts = requestLine.trim().split(" ")
            val method = parts.getOrElse(0) { "POST" }
            val target = parts.getOrElse(1) { "/command" }
            val protocol = parts.getOrElse(2) { "RTSP/1.0" }
            val cseq = 100 + eventPushSeq.getAndIncrement()
            val headers = linkedMapOf("CSeq" to cseq.toString())
            if (body.isNotEmpty()) headers["Content-Type"] = "application/x-apple-binary-plist"
            return try {
                ch.send(HttpCodec.encodeRequest(method, target, protocol, headers, body))
                val response = reader.readResponse()
                eventPushCount++
                lastEventResponse = response
                if (response != null) eventResponses.add(response)
                response
            } catch (_: Throwable) {
                null
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { serverSocket.close() }
        runCatching { eventServerSocket?.close() }
        for (socket in controlSockets) runCatching { socket.close() }
        for (socket in eventSockets) runCatching { socket.close() }
        runCatching { eventChannel?.close() }
    }

    // ---- control connection ----

    private inner class ControlConnection(private val socket: Socket) {
        private val input: InputStream = socket.getInputStream()
        private val output: OutputStream = socket.getOutputStream()
        private var channel: HapChannel? = null
        private var reader: HttpMessageReader = plainReader()
        private var srp: FakeSrpServer? = null
        private var setupTransient = false
        private var verifyShared: ByteArray? = null
        private var verifyKey: ByteArray? = null
        private var verifyClientPub: ByteArray? = null
        private var verifyServerPub: ByteArray? = null

        private fun plainReader(): HttpMessageReader = HttpMessageReader {
            val buf = ByteArray(8192)
            val n = input.read(buf)
            if (n < 0) null else buf.copyOf(n)
        }

        fun run() {
            try {
                socket.tcpNoDelay = true
                while (!closed && !socket.isClosed) {
                    val request = reader.readRequest() ?: break
                    if (channel == null) dispatchPlain(request) else dispatchEncrypted(request)
                }
            } catch (_: Throwable) {
                // Connection closed by the client or by the test.
            } finally {
                runCatching { channel?.close() }
                runCatching { socket.close() }
                controlSockets.remove(socket)
            }
        }

        private fun respondPlain(
            request: HttpRequest,
            status: Int,
            body: ByteArray = ByteArray(0),
            contentType: String? = null
        ) {
            output.write(encodeResponse(request, status, body, contentType))
            output.flush()
        }

        private fun respondEncrypted(
            request: HttpRequest,
            status: Int,
            body: ByteArray = ByteArray(0),
            contentType: String? = null
        ) {
            channel?.send(encodeResponse(request, status, body, contentType))
        }

        /** Switches this socket to HAP control frames keyed by [shared]. */
        fun finishUpgrade(shared: ByteArray) {
            sessionSharedSecret = shared
            val (clientWrite, clientRead) = HapCrypto.deriveControlKeys(shared)
            // Server writes with the key the client reads and reads with the
            // key the client writes.
            val ch = HapChannel(input, output, clientRead, clientWrite)
            channel = ch
            reader = HttpMessageReader { ch.read() }
        }

        private fun dispatchPlain(request: HttpRequest) {
            record(request)
            when (request.target.substringBefore('?')) {
                "/pair-pin-start" -> respondPlain(request, 200)
                "/pair-setup" -> handlePairSetup(request)
                "/pair-verify" -> handlePairVerify(request)
                else -> respondPlain(request, 404)
            }
        }

        private fun handlePairSetup(request: HttpRequest) {
            val tlv = Tlv8.decode(request.body)
            val state = tlv[Tlv8.STATE]?.firstOrNull()?.toInt()?.and(0xFF) ?: 0
            when (state) {
                1 -> {
                    val flags = tlv[Tlv8.FLAGS]
                    setupTransient = flags != null && flags.any { (it.toInt() and 0x10) != 0 }
                    val secret = if (setupTransient) TRANSIENT_PIN else pin.toString()
                    val server = FakeSrpServer(secret)
                    srp = server
                    val body = Tlv8.encode(
                        listOf(
                            Tlv8.STATE to byteArrayOf(2),
                            Tlv8.SALT to server.salt,
                            Tlv8.PUBLIC_KEY to server.publicB
                        )
                    )
                    respondPlain(request, 200, body, OCTET_STREAM)
                }
                3 -> {
                    val server = srp
                    val a = tlv[Tlv8.PUBLIC_KEY]
                    val proof = tlv[Tlv8.PROOF]
                    if (server == null || a == null || proof == null) {
                        respondTlvError(request, 4)
                        return
                    }
                    val m2 = server.processClientPublicAndProof(a, proof)
                    if (m2 == null) {
                        respondTlvError(request, 4)
                        return
                    }
                    val body = Tlv8.encode(
                        listOf(
                            Tlv8.STATE to byteArrayOf(4),
                            Tlv8.PROOF to m2
                        )
                    )
                    respondPlain(request, 200, body, OCTET_STREAM)
                    if (setupTransient || oneTimePairing) {
                        finishUpgrade(server.sessionKey)
                    }
                }
                5 -> handlePairSetupM5(request)
                else -> respondPlain(request, 400)
            }
        }

        private fun handlePairSetupM5(request: HttpRequest) {
            val server = srp
            val encryptedData = Tlv8.decode(request.body)[Tlv8.ENCRYPTED_DATA]
            if (server == null || encryptedData == null) {
                respondTlvError(request, 6)
                return
            }
            val sessionKey = server.sessionKey
            val encryptKey = HapCrypto.hkdfSha512(
                sessionKey,
                "Pair-Setup-Encrypt-Salt",
                "Pair-Setup-Encrypt-Info"
            )
            val innerBytes = runCatching {
                HapCrypto.open(encryptKey, HapCrypto.nonceFromTag("PS-Msg05"), encryptedData)
            }.getOrNull()
            val inner = innerBytes?.let { Tlv8.decode(it) }
            val id = inner?.get(Tlv8.IDENTIFIER)
            val ltpk = inner?.get(Tlv8.PUBLIC_KEY)
            val signature = inner?.get(Tlv8.SIGNATURE)
            if (id == null || ltpk == null || signature == null) {
                respondTlvError(request, 6)
                return
            }
            val controllerX = HapCrypto.hkdfSha512(
                sessionKey,
                "Pair-Setup-Controller-Sign-Salt",
                "Pair-Setup-Controller-Sign-Info"
            )
            val deviceInfo = concat(controllerX, id, ltpk)
            if (!HapCrypto.ed25519Verify(ltpk, deviceInfo, signature)) {
                respondTlvError(request, 6)
                return
            }
            pairedClientId = String(id, Charsets.UTF_8)
            pairedClientLtpk = ltpk

            val accessoryX = HapCrypto.hkdfSha512(
                sessionKey,
                "Pair-Setup-Accessory-Sign-Salt",
                "Pair-Setup-Accessory-Sign-Info"
            )
            val accessoryLtpk = HapCrypto.ed25519Public(SERVER_SEED)
            val accessoryInfo = concat(accessoryX, SERVER_ID_BYTES, accessoryLtpk)
            val accessorySignature = HapCrypto.ed25519Sign(SERVER_SEED, accessoryInfo)
            val innerResponse = Tlv8.encode(
                listOf(
                    Tlv8.IDENTIFIER to SERVER_ID_BYTES,
                    Tlv8.PUBLIC_KEY to accessoryLtpk,
                    Tlv8.SIGNATURE to accessorySignature
                )
            )
            val encrypted = HapCrypto.seal(encryptKey, HapCrypto.nonceFromTag("PS-Msg06"), innerResponse)
            val body = Tlv8.encode(
                listOf(
                    Tlv8.STATE to byteArrayOf(6),
                    Tlv8.ENCRYPTED_DATA to encrypted
                )
            )
            respondPlain(request, 200, body, OCTET_STREAM)
        }

        private fun respondTlvError(request: HttpRequest, state: Int) {
            val body = Tlv8.encode(
                listOf(
                    Tlv8.STATE to byteArrayOf(state.toByte()),
                    Tlv8.ERROR to byteArrayOf(0x02)
                )
            )
            respondPlain(request, 200, body, OCTET_STREAM)
        }

        private fun handlePairVerify(request: HttpRequest) {
            val tlv = Tlv8.decode(request.body)
            val state = tlv[Tlv8.STATE]?.firstOrNull()?.toInt()?.and(0xFF) ?: 0
            when (state) {
                1 -> {
                    val clientPub = tlv[Tlv8.PUBLIC_KEY]
                    if (clientPub == null) {
                        respondTlvError(request, 4)
                        return
                    }
                    val shared = HapCrypto.x25519Shared(SERVER_SEED, clientPub)
                    val serverPub = HapCrypto.x25519Public(SERVER_SEED)
                    val verifyKey = HapCrypto.hkdfSha512(
                        shared,
                        "Pair-Verify-Encrypt-Salt",
                        "Pair-Verify-Encrypt-Info"
                    )
                    val info = concat(serverPub, SERVER_ID_BYTES, clientPub)
                    val signature = HapCrypto.ed25519Sign(SERVER_SEED, info)
                    val inner = Tlv8.encode(
                        listOf(
                            Tlv8.IDENTIFIER to SERVER_ID_BYTES,
                            Tlv8.SIGNATURE to signature
                        )
                    )
                    val encrypted = HapCrypto.seal(verifyKey, HapCrypto.nonceFromTag("PV-Msg02"), inner)
                    verifyShared = shared
                    this.verifyKey = verifyKey
                    verifyClientPub = clientPub
                    verifyServerPub = serverPub
                    val body = Tlv8.encode(
                        listOf(
                            Tlv8.STATE to byteArrayOf(2),
                            Tlv8.PUBLIC_KEY to serverPub,
                            Tlv8.ENCRYPTED_DATA to encrypted
                        )
                    )
                    respondPlain(request, 200, body, OCTET_STREAM)
                }
                3 -> handlePairVerifyM3(request)
                else -> respondPlain(request, 400)
            }
        }

        private fun handlePairVerifyM3(request: HttpRequest) {
            val shared = verifyShared
            val key = verifyKey
            val clientPub = verifyClientPub
            val serverPub = verifyServerPub
            val encryptedData = Tlv8.decode(request.body)[Tlv8.ENCRYPTED_DATA]
            val decrypted = if (key != null && encryptedData != null) {
                runCatching { HapCrypto.open(key, HapCrypto.nonceFromTag("PV-Msg03"), encryptedData) }.getOrNull()
            } else {
                null
            }
            val inner = decrypted?.let { Tlv8.decode(it) }
            val id = inner?.get(Tlv8.IDENTIFIER)
            val signature = inner?.get(Tlv8.SIGNATURE)

            var ok = shared != null && clientPub != null && serverPub != null && id != null && signature != null
            if (ok) {
                val expectedLtpk = pairedClientLtpk
                if (expectedLtpk != null) {
                    val info = concat(clientPub!!, id!!, serverPub!!)
                    ok = HapCrypto.ed25519Verify(expectedLtpk, info, signature!!)
                    val expectedId = pairedClientId
                    if (ok && expectedId != null) {
                        ok = String(id, Charsets.UTF_8) == expectedId
                    }
                } else if (requirePairVerify) {
                    ok = false
                }
            }

            if (!ok) {
                respondTlvError(request, 4)
                return
            }
            val body = Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(4)))
            respondPlain(request, 200, body, OCTET_STREAM)
            pairVerifySucceeded = true
            finishUpgrade(shared!!)
        }

        private fun dispatchEncrypted(request: HttpRequest) {
            record(request)
            val path = request.target.substringBefore('?')
            when {
                request.method == "SETUP" -> handleEncryptedSetup(request)
                request.method == "RECORD" -> {
                    if (!failRecordResponse) respondEncrypted(request, 200)
                }
                request.method == "SET_PARAMETER" -> respondEncrypted(request, 200)
                request.method == "POST" && path == "/command" -> handleCommand(request)
                request.method == "POST" && path == "/play" -> handlePlay(request)
                path == "/setProperty" || path.startsWith("/setProperty") -> {
                    val map = stringKeyMap(
                        runCatching { BinaryPlist.decode(request.body) as? Map<*, *> }.getOrNull()
                    )
                    if (map != null) setPropertyBodies.add(request.target to map)
                    respondEncrypted(request, 200)
                }
                request.method == "POST" && path == "/rate" -> {
                    rateQueries.add(request.target)
                    respondEncrypted(request, 200)
                }
                request.method == "POST" && path == "/scrub" -> respondEncrypted(request, 200)
                request.method == "POST" && path == "/stop" -> respondEncrypted(request, 200)
                request.method == "POST" && path == "/feedback" -> {
                    feedbackCount++
                    respondEncrypted(request, 200)
                }
                request.method == "GET" && path == "/playback-info" -> {
                    val body = BinaryPlist.encode(mapOf("position" to 12.5, "duration" to 100.0))
                    respondEncrypted(request, 200, body, BPLIST)
                }
                else -> respondEncrypted(request, 404)
            }
        }

        private fun handleEncryptedSetup(request: HttpRequest) {
            val map = runCatching { BinaryPlist.decode(request.body) as? Map<*, *> }.getOrNull()
            val decoded = stringKeyMap(map)
            if (decoded != null) setupBodies.add(decoded)
            val hasStreams = decoded?.containsKey("streams") == true
            if (!hasStreams) {
                // SETUP #1: basic session, timing port and event port.
                timingPort = (decoded?.get("timingPort") as? Number)?.toInt() ?: 0
                val event = ensureEventServer()
                val body = BinaryPlist.encode(mapOf("eventPort" to event))
                respondEncrypted(request, 200, body, BPLIST)
            } else {
                // SETUP #2: remote-control stream for play-queue commands.
                if (failPlayQueueSetup) {
                    respondEncrypted(request, 500)
                    return
                }
                val body = BinaryPlist.encode(
                    mapOf("streams" to listOf(mapOf("streamID" to FAKE_STREAM_ID)))
                )
                respondEncrypted(request, 200, body, BPLIST)
            }
        }

        private fun handleCommand(request: HttpRequest) {
            val outer = runCatching { BinaryPlist.decode(request.body) as? Map<*, *> }.getOrNull()
            val params = outer?.get("params") as? Map<*, *>
            val data = params?.get("data") as? ByteArray
            val inner = data?.let {
                runCatching { BinaryPlist.decode(it) as? Map<*, *> }.getOrNull()
            }
            val command = stringKeyMap(inner)
            if (command != null) commands.add(command)
            if (failPlayQueueCommand) {
                respondEncrypted(request, 500)
            } else {
                respondEncrypted(request, 200)
            }
        }

        private fun handlePlay(request: HttpRequest) {
            val map = stringKeyMap(
                runCatching { BinaryPlist.decode(request.body) as? Map<*, *> }.getOrNull()
            )
            lastPlayBody = map
            playUrl = map?.get("Content-Location") as? String
            respondEncrypted(request, 200)
        }
    }

    // ---- event channel ----

    @Synchronized
    private fun ensureEventServer(): Int {
        val existing = eventServerSocket
        if (existing != null && !existing.isClosed) return eventPort
        val server = ServerSocket(0, 5, LOOPBACK)
        eventServerSocket = server
        eventPort = server.localPort
        Thread({ eventAcceptLoop(server) }, "fake-airplay-event-accept").apply {
            isDaemon = true
            start()
        }
        return eventPort
    }

    private fun eventAcceptLoop(server: ServerSocket) {
        while (!closed && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: Throwable) {
                break
            }
            eventSockets.add(socket)
            try {
                socket.soTimeout = 5_000
                socket.tcpNoDelay = true
                val shared = sessionSharedSecret ?: ByteArray(32)
                val (clientWrite, clientRead) = HapCrypto.deriveEventKeys(shared)
                // The receiver writes with Events-Write (client's read key)
                // and reads with Events-Read (client's write key).
                val ch = HapChannel(
                    socket.getInputStream(),
                    socket.getOutputStream(),
                    clientRead,
                    clientWrite
                )
                eventChannel = ch
                eventReader = HttpMessageReader { ch.read() }
            } catch (_: Throwable) {
                runCatching { socket.close() }
            }
        }
    }

    // ---- helpers ----

    private fun record(request: HttpRequest) {
        requests.add("${request.method} ${request.target}")
        requestHeaders.add(request.target to request.headers)
        request.header("x-apple-client-name")?.let { clientNames.add(it) }
    }

    private fun encodeResponse(
        request: HttpRequest,
        status: Int,
        body: ByteArray,
        contentType: String?
    ): ByteArray {
        val protocol = if (request.protocol.startsWith("RTSP")) "RTSP/1.0" else "HTTP/1.1"
        val text = StringBuilder()
        text.append(protocol).append(' ').append(status).append(' ').append(reason(status)).append("\r\n")
        request.header("cseq")?.let { text.append("CSeq: ").append(it).append("\r\n") }
        if (contentType != null) text.append("Content-Type: ").append(contentType).append("\r\n")
        text.append("Content-Length: ").append(body.size).append("\r\n\r\n")
        val head = text.toString().toByteArray(Charsets.US_ASCII)
        val out = ByteArray(head.size + body.size)
        head.copyInto(out)
        body.copyInto(out, head.size)
        return out
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        404 -> "Not Found"
        500 -> "Internal Server Error"
        else -> "Status"
    }

    private fun stringKeyMap(map: Map<*, *>?): Map<String, Any?>? {
        if (map == null) return null
        val out = LinkedHashMap<String, Any?>()
        for ((key, value) in map) out[key.toString()] = value
        return out
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    private fun ntpNow(): Long {
        val millis = System.currentTimeMillis()
        val seconds = millis / 1000 + 2_208_988_800L
        val fraction = ((millis % 1000) * 1_000_000L shl 32) / 1_000_000L
        return (seconds shl 32) or (fraction and 0xFFFFFFFFL)
    }

    companion object {
        const val DEFAULT_PIN = 1111
        const val TRANSIENT_PIN = "3939"
        const val FAKE_STREAM_ID = 42
        private const val OCTET_STREAM = "application/octet-stream"
        private const val BPLIST = "application/x-apple-binary-plist"
        private const val SERVER_ID = "5D797FD3-3538-427E-A47B-A32FC6CF3A6A"
        private val SERVER_ID_BYTES = SERVER_ID.toByteArray(Charsets.UTF_8)
        private val SERVER_SEED = ByteArray(32) { 0xAA.toByte() }
        private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
    }
}
