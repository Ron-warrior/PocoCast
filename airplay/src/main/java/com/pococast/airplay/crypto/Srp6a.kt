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

package com.pococast.airplay.crypto

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SRP-6a client for HAP pair-setup (AirPlay / HomeKit use the 3072-bit MODP
 * group, generator 5, SHA-512, username "Pair-Setup").
 *
 * The exact byte forms of the hashed integers are Apple's: the group elements
 * and salt are hashed as minimal unsigned big-endian integers, while the
 * multipliers k and u hash the left-padded 384-byte forms. This is the same
 * construction as pyatv's `SRPAuthHandler` (via `srptools`) and has been
 * validated against Apple TV receivers by earlier AirPlay senders.
 */
class Srp6aClient(
    private val username: String = "Pair-Setup",
    private val password: String,
    privateA: BigInteger? = null
) {
    private val privateKey: BigInteger = (privateA ?: BigInteger(512, rng)).mod(N).let {
        if (it.signum() == 0) BigInteger.ONE else it
    }
    private val bigA: BigInteger = G.modPow(privateKey, N)

    /** A = g^a mod N as minimal unsigned big-endian bytes. */
    val publicKeyA: ByteArray get() = bigA.toMinimalBytes()

    /** SRP session key K = H(S), valid after [process]. */
    var sessionKey: ByteArray = ByteArray(0)
        private set

    private var clientProof: ByteArray = ByteArray(0)

    /**
     * Consumes the receiver's salt and public key B, derives K and returns the
     * client proof M1 for pair-setup M3.
     */
    fun process(salt: ByteArray, serverPublicKeyB: ByteArray): ByteArray {
        require(salt.isNotEmpty()) { "SRP salt must not be empty" }
        val b = BigInteger(1, serverPublicKeyB)
        require(b.mod(N) != BigInteger.ZERO) { "invalid SRP server public key B" }

        val k = BigInteger(1, hash(pad(N), pad(G)))
        val u = BigInteger(1, hash(pad(bigA), pad(b)))
        require(u.mod(N) != BigInteger.ZERO) { "invalid SRP scrambler u" }

        val inner = hash("$username:".toByteArray(Charsets.US_ASCII) + password.toByteArray(Charsets.US_ASCII))
        val x = BigInteger(1, hash(minimal(salt), inner))
        val gx = G.modPow(x, N)
        val base = b.subtract(k.multiply(gx)).mod(N)
        val exponent = privateKey.add(u.multiply(x))
        val s = base.modPow(exponent, N)
        val key = hash(s.toMinimalBytes())

        val hN = BigInteger(1, hash(N.toMinimalBytes()))
        val hG = BigInteger(1, hash(G.toMinimalBytes()))
        val hXor = hN.xor(hG).toMinimalBytes()
        val m1 = hash(
            hXor,
            hash(username.toByteArray(Charsets.US_ASCII)),
            minimal(salt),
            bigA.toMinimalBytes(),
            b.toMinimalBytes(),
            key
        )
        sessionKey = key
        clientProof = m1
        return m1
    }

    /** Checks the receiver's proof M2 = H(A | M1 | K). */
    fun verifyServerProof(serverProof: ByteArray): Boolean {
        if (sessionKey.isEmpty() || clientProof.isEmpty()) return false
        val expected = hash(bigA.toMinimalBytes(), clientProof, sessionKey)
        return MessageDigest.isEqual(expected, serverProof)
    }

    private fun hash(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-512")
        for (part in parts) digest.update(part)
        return digest.digest()
    }

    private fun pad(value: BigInteger): ByteArray {
        val raw = value.toMinimalBytes()
        require(raw.size <= N_BYTES) { "SRP value wider than the group" }
        if (raw.size == N_BYTES) return raw
        return ByteArray(N_BYTES).also { raw.copyInto(it, N_BYTES - raw.size) }
    }

    /** Strips leading zero bytes, matching Python's minimal unsigned encoding. */
    private fun minimal(bytes: ByteArray): ByteArray {
        var start = 0
        while (start < bytes.size - 1 && bytes[start] == 0.toByte()) start++
        return if (start == 0) bytes else bytes.copyOfRange(start, bytes.size)
    }

    companion object {
        private val rng = SecureRandom()
        private const val N_BYTES = 384
        private val G: BigInteger = BigInteger.valueOf(5)

        /** RFC 5054 / RFC 3526 3072-bit MODP group modulus. */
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

        /** Minimal unsigned big-endian bytes; zero is the single byte 0x00. */
        internal fun BigInteger.toMinimalBytes(): ByteArray {
            if (signum() == 0) return byteArrayOf(0)
            val raw = toByteArray()
            return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        }
    }
}
