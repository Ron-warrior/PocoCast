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

package com.pococast.airplay.pairing

import com.pococast.airplay.crypto.HapCrypto
import com.pococast.airplay.transport.HttpMessageReader
import com.pococast.airplay.transport.HttpRequest
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/**
 * Loopback AirPlay pairing receiver for JVM tests. It speaks the server half
 * of HAP pair-setup (PIN, transient and one-time) and pair-verify over real
 * TCP sockets.
 *
 * The receiver identity constants come from pyatv's `auth/server_auth.py`
 * (MIT): Ed25519 seed 32 x 0xaa, identifier `5D797FD3-...`, PIN 1111. The SRP
 * server arithmetic is implemented here independently of the production
 * client and checked against the same RFC 5054 group.
 */
class FakePairingServer(
    private val pin: String = PIN_CODE.toString(),
    private val requireHkp3OnPairSetup: Boolean = false,
    private val rejectM6WithUnknown: Boolean = false,
    private val corruptPairSetupSignature: Boolean = false,
    private val corruptVerifySignature: Boolean = false
) : Closeable {

    data class RecordedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    val requests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())

    @Volatile var pairedClientId: String? = null
        private set
    @Volatile var pairedClientLtpk: ByteArray? = null
        private set
    @Volatile var lastSrpSalt: ByteArray? = null
        private set
    @Volatile var lastSrpServerPublicB: ByteArray? = null
        private set
    @Volatile var lastSrpSharedSecret: ByteArray? = null
        private set
    @Volatile var lastVerifySharedSecret: ByteArray? = null
        private set
    @Volatile var verifySucceeded: Boolean = false
        private set

    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = serverSocket.localPort
    @Volatile private var running = true
    private val clients: MutableList<Socket> = Collections.synchronizedList(mutableListOf())
    private val threads: MutableList<Thread> = Collections.synchronizedList(mutableListOf())
    private val acceptThread = Thread({ acceptLoop() }, "fake-pairing-accept").apply {
        isDaemon = true
        start()
    }

    private class ConnState {
        var pairSalt: ByteArray? = null
        var pairBigB: BigInteger? = null
        var pairBigBPrivate: BigInteger? = null
        var pairVerifier: BigInteger? = null
        var pairKey: ByteArray? = null
        var verifyKey: ByteArray? = null
        var verifyShared: ByteArray? = null
        var verifyClientPublic: ByteArray? = null
        var verifyServerPublic: ByteArray? = null
    }

    private fun acceptLoop() {
        while (running) {
            val socket = try {
                serverSocket.accept()
            } catch (_: Exception) {
                break
            }
            clients.add(socket)
            val worker = Thread({ handle(socket) }, "fake-pairing-client").apply {
                isDaemon = true
                start()
            }
            threads.add(worker)
        }
    }

    private fun handle(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val reader = HttpMessageReader {
            val buf = ByteArray(8192)
            val n = input.read(buf)
            if (n < 0) null else buf.copyOf(n)
        }
        val state = ConnState()
        try {
            while (running) {
                val request = reader.readRequest() ?: break
                requests.add(
                    RecordedRequest(request.method, request.target, request.headers, request.body)
                )
                val (status, body) = route(request, state)
                writeResponse(output, status, body)
            }
        } catch (_: Exception) {
            // client closed or test finished
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun route(request: HttpRequest, state: ConnState): Pair<Int, ByteArray> {
        if (request.method != "POST") return 404 to ByteArray(0)
        return when (request.target) {
            "/pair-pin-start" -> 200 to ByteArray(0)
            "/pair-setup" -> handlePairSetup(request, state)
            "/pair-verify" -> handlePairVerify(request, state)
            else -> 404 to ByteArray(0)
        }
    }

    private fun handlePairSetup(request: HttpRequest, state: ConnState): Pair<Int, ByteArray> {
        if (requireHkp3OnPairSetup && request.headers["x-apple-hkp"] != "3") {
            return 470 to ByteArray(0)
        }
        val tlv = Tlv8.decode(request.body)
        val seq = tlv[Tlv8.STATE]?.firstOrNull()?.toInt()?.and(0xFF)
            ?: return 200 to errorTlv(2, 0x01)
        return when (seq) {
            1 -> {
                val transient = tlv.containsKey(Tlv8.FLAGS)
                val usePin = if (transient) HapPairing.TRANSIENT_PIN else pin
                val salt = HapCrypto.randomBytes(16)
                val b = BigInteger(1, HapCrypto.randomBytes(64)).mod(N).let {
                    if (it.signum() == 0) BigInteger.ONE else it
                }
                val x = BigInteger(
                    1,
                    sha512(minimal(salt), sha512("Pair-Setup:$usePin".toByteArray(Charsets.US_ASCII)))
                )
                val verifier = G.modPow(x, N)
                val k = BigInteger(1, sha512(pad(N), pad(G)))
                val bigB = k.multiply(verifier).add(G.modPow(b, N)).mod(N)
                state.pairSalt = salt
                state.pairBigB = bigB
                state.pairBigBPrivate = b
                state.pairVerifier = verifier
                state.pairKey = null
                lastSrpSalt = salt
                lastSrpServerPublicB = minimal(bigB)
                200 to Tlv8.encode(
                    listOf(
                        Tlv8.STATE to byteArrayOf(0x02),
                        Tlv8.SALT to salt,
                        Tlv8.PUBLIC_KEY to pad(bigB)
                    )
                )
            }
            3 -> {
                val salt = state.pairSalt ?: return 200 to errorTlv(4, 0x02)
                val bigB = state.pairBigB ?: return 200 to errorTlv(4, 0x02)
                val b = state.pairBigBPrivate ?: return 200 to errorTlv(4, 0x02)
                val verifier = state.pairVerifier ?: return 200 to errorTlv(4, 0x02)
                val aBytes = tlv[Tlv8.PUBLIC_KEY] ?: return 200 to errorTlv(4, 0x02)
                val proof = tlv[Tlv8.PROOF] ?: return 200 to errorTlv(4, 0x02)
                val bigA = BigInteger(1, aBytes)
                if (bigA.mod(N) == BigInteger.ZERO) return 200 to errorTlv(4, 0x02)
                val u = BigInteger(1, sha512(pad(bigA), pad(bigB)))
                val s = bigA.multiply(verifier.modPow(u, N)).mod(N).modPow(b, N)
                val key = sha512(minimal(s))
                val hXor = BigInteger(1, sha512(minimal(N)))
                    .xor(BigInteger(1, sha512(minimal(G))))
                    .let { minimal(it) }
                val expectedProof = sha512(
                    hXor,
                    sha512("Pair-Setup".toByteArray(Charsets.US_ASCII)),
                    minimal(salt),
                    minimal(bigA),
                    minimal(bigB),
                    key
                )
                if (!HapCrypto.constantTimeEquals(expectedProof, proof)) {
                    return 200 to errorTlv(4, 0x02)
                }
                val m2 = sha512(minimal(bigA), proof, key)
                state.pairKey = key
                lastSrpSharedSecret = key
                200 to Tlv8.encode(
                    listOf(
                        Tlv8.STATE to byteArrayOf(0x04),
                        Tlv8.PROOF to m2
                    )
                )
            }
            5 -> {
                val key = state.pairKey ?: return 200 to errorTlv(6, 0x02)
                if (rejectM6WithUnknown) return 200 to errorTlv(6, 0x01)
                val encrypted = tlv[Tlv8.ENCRYPTED_DATA] ?: return 200 to errorTlv(6, 0x02)
                try {
                    val encKey = HapCrypto.hkdfSha512(
                        key, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info"
                    )
                    val inner = Tlv8.decode(
                        HapCrypto.open(encKey, HapCrypto.nonceFromTag("PS-Msg05"), encrypted)
                    )
                    val clientId = inner[Tlv8.IDENTIFIER] ?: return 200 to errorTlv(6, 0x02)
                    val clientLtpk = inner[Tlv8.PUBLIC_KEY] ?: return 200 to errorTlv(6, 0x02)
                    val clientSig = inner[Tlv8.SIGNATURE] ?: return 200 to errorTlv(6, 0x02)
                    val controllerX = HapCrypto.hkdfSha512(
                        key, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info"
                    )
                    if (!HapCrypto.ed25519Verify(clientLtpk, controllerX + clientId + clientLtpk, clientSig)) {
                        return 200 to errorTlv(6, 0x02)
                    }
                    pairedClientId = String(clientId, Charsets.UTF_8)
                    pairedClientLtpk = clientLtpk

                    val accessoryX = HapCrypto.hkdfSha512(
                        key, "Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info"
                    )
                    val idBytes = SERVER_ID.toByteArray(Charsets.UTF_8)
                    var signature = HapCrypto.ed25519Sign(
                        SERVER_SEED, accessoryX + idBytes + serverLtpk
                    )
                    if (corruptPairSetupSignature) {
                        signature = signature.copyOf()
                        signature[0] = (signature[0].toInt() xor 0x01).toByte()
                    }
                    val accessoryTlv = Tlv8.encode(
                        listOf(
                            Tlv8.IDENTIFIER to idBytes,
                            Tlv8.PUBLIC_KEY to serverLtpk,
                            Tlv8.SIGNATURE to signature
                        )
                    )
                    val sealed = HapCrypto.seal(
                        encKey, HapCrypto.nonceFromTag("PS-Msg06"), accessoryTlv
                    )
                    200 to Tlv8.encode(
                        listOf(
                            Tlv8.STATE to byteArrayOf(0x06),
                            Tlv8.ENCRYPTED_DATA to sealed
                        )
                    )
                } catch (_: Throwable) {
                    200 to errorTlv(6, 0x02)
                }
            }
            else -> 200 to errorTlv(seq, 0x01)
        }
    }

    private fun handlePairVerify(request: HttpRequest, state: ConnState): Pair<Int, ByteArray> {
        val tlv = Tlv8.decode(request.body)
        val seq = tlv[Tlv8.STATE]?.firstOrNull()?.toInt()?.and(0xFF)
            ?: return 200 to errorTlv(2, 0x01)
        return when (seq) {
            1 -> {
                val clientPublic = tlv[Tlv8.PUBLIC_KEY] ?: return 200 to errorTlv(2, 0x02)
                if (clientPublic.size != 32) return 200 to errorTlv(2, 0x02)
                val ephemeralPrivate = HapCrypto.randomBytes(32)
                val serverPublic = HapCrypto.x25519Public(ephemeralPrivate)
                val shared = HapCrypto.x25519Shared(ephemeralPrivate, clientPublic)
                val verifyKey = HapCrypto.hkdfSha512(
                    shared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info"
                )
                val idBytes = SERVER_ID.toByteArray(Charsets.UTF_8)
                var signature = HapCrypto.ed25519Sign(
                    SERVER_SEED, serverPublic + idBytes + clientPublic
                )
                if (corruptVerifySignature) {
                    signature = signature.copyOf()
                    signature[0] = (signature[0].toInt() xor 0x01).toByte()
                }
                val inner = Tlv8.encode(
                    listOf(
                        Tlv8.IDENTIFIER to idBytes,
                        Tlv8.SIGNATURE to signature
                    )
                )
                val sealed = HapCrypto.seal(
                    verifyKey, HapCrypto.nonceFromTag("PV-Msg02"), inner
                )
                state.verifyKey = verifyKey
                state.verifyShared = shared
                state.verifyClientPublic = clientPublic
                state.verifyServerPublic = serverPublic
                200 to Tlv8.encode(
                    listOf(
                        Tlv8.STATE to byteArrayOf(0x02),
                        Tlv8.PUBLIC_KEY to serverPublic,
                        Tlv8.ENCRYPTED_DATA to sealed
                    )
                )
            }
            3 -> {
                val verifyKey = state.verifyKey ?: return 200 to errorTlv(4, 0x02)
                val shared = state.verifyShared ?: return 200 to errorTlv(4, 0x02)
                val clientPublic = state.verifyClientPublic ?: return 200 to errorTlv(4, 0x02)
                val serverPublic = state.verifyServerPublic ?: return 200 to errorTlv(4, 0x02)
                val encrypted = tlv[Tlv8.ENCRYPTED_DATA] ?: return 200 to errorTlv(4, 0x02)
                return try {
                    val inner = Tlv8.decode(
                        HapCrypto.open(verifyKey, HapCrypto.nonceFromTag("PV-Msg03"), encrypted)
                    )
                    val clientId = inner[Tlv8.IDENTIFIER] ?: return 200 to errorTlv(4, 0x02)
                    val signature = inner[Tlv8.SIGNATURE] ?: return 200 to errorTlv(4, 0x02)
                    val expectedId = pairedClientId ?: return 200 to errorTlv(4, 0x02)
                    val expectedLtpk = pairedClientLtpk ?: return 200 to errorTlv(4, 0x02)
                    if (String(clientId, Charsets.UTF_8) != expectedId) {
                        return 200 to errorTlv(4, 0x02)
                    }
                    if (!HapCrypto.ed25519Verify(expectedLtpk, clientPublic + clientId + serverPublic, signature)) {
                        return 200 to errorTlv(4, 0x02)
                    }
                    lastVerifySharedSecret = shared
                    verifySucceeded = true
                    200 to Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(0x04)))
                } catch (_: Throwable) {
                    200 to errorTlv(4, 0x02)
                }
            }
            else -> 200 to errorTlv(seq, 0x01)
        }
    }

    private fun writeResponse(output: OutputStream, status: Int, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            404 -> "Not Found"
            470 -> "Connection Authorization Required"
            else -> "Error"
        }
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: keep-alive\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }

    private fun errorTlv(state: Int, code: Int): ByteArray = Tlv8.encode(
        listOf(
            Tlv8.STATE to byteArrayOf(state.toByte()),
            Tlv8.ERROR to byteArrayOf(code.toByte())
        )
    )

    override fun close() {
        running = false
        runCatching { serverSocket.close() }
        synchronized(clients) { clients.forEach { runCatching { it.close() } } }
        runCatching { acceptThread.join(1000) }
        synchronized(threads) { threads.forEach { runCatching { it.join(500) } } }
    }

    companion object {
        const val SERVER_ID = "5D797FD3-3538-427E-A47B-A32FC6CF3A6A"
        const val PIN_CODE = 1111
        val SERVER_SEED: ByteArray = ByteArray(32) { 0xaa.toByte() }
        val serverLtpk: ByteArray get() = HapCrypto.ed25519Public(SERVER_SEED)

        private val G: BigInteger = BigInteger.valueOf(5)
        private val N: BigInteger = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
                "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
                "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
                "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D" +
                "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
                "83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
                "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
                "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9" +
                "DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
                "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64" +
                "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
                "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B" +
                "F12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
                "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31" +
                "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
            16
        )

        private fun sha512(vararg parts: ByteArray): ByteArray = HapCrypto.sha512(*parts)

        private fun minimal(value: BigInteger): ByteArray {
            if (value.signum() == 0) return byteArrayOf(0)
            val raw = value.toByteArray()
            return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        }

        private fun minimal(value: ByteArray): ByteArray {
            var start = 0
            while (start < value.size - 1 && value[start] == 0.toByte()) start++
            return value.copyOfRange(start, value.size)
        }

        private fun pad(value: BigInteger): ByteArray {
            val raw = minimal(value)
            if (raw.size == 384) return raw
            return ByteArray(384).also { raw.copyInto(it, 384 - raw.size) }
        }
    }
}
