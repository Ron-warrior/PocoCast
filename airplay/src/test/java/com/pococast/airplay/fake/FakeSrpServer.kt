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
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Server half of SRP-6a for the fake receiver in tests. It mirrors the HAP
 * parameters the real receiver uses: 3072-bit MODP group, g = 5, SHA-512,
 * username "Pair-Setup".
 */
internal class FakeSrpServer(
    pin: String,
    random: SecureRandom = SecureRandom()
) {
    val salt: ByteArray = ByteArray(16).also {
        random.nextBytes(it)
        if (it[0] == 0.toByte()) it[0] = 0x11
    }

    private val b: BigInteger = BigInteger(512, random).mod(N).max(BigInteger.ONE)

    /** k = H(PAD(N) | PAD(g)). */
    private val k: BigInteger = BigInteger(
        1,
        HapCrypto.sha512(pad(N), pad(G))
    )

    /** x = H(salt | H(user | ":" | pin)). */
    private val x: BigInteger = BigInteger(
        1,
        HapCrypto.sha512(
            salt,
            HapCrypto.sha512(concat(USER, byteArrayOf(':'.code.toByte()), pin.toByteArray(Charsets.US_ASCII)))
        )
    )

    /** v = g^x mod N. */
    private val verifier: BigInteger = G.modPow(x, N)

    /** B = k*v + g^b mod N. */
    private val bigB: BigInteger = k.multiply(verifier).add(G.modPow(b, N)).mod(N)

    val publicB: ByteArray = bigB.minimalBytes()

    var sessionKey: ByteArray = ByteArray(0)
        private set

    /**
     * Processes the client's public key and proof. Returns the server proof M2
     * on success, or null when the client proof does not match (wrong PIN).
     */
    fun processClientPublicAndProof(clientPublicA: ByteArray, clientProof: ByteArray): ByteArray? {
        val a = BigInteger(1, clientPublicA)
        if (a.mod(N) == BigInteger.ZERO) return null
        if (bigB.mod(N) == BigInteger.ZERO) return null

        val u = BigInteger(1, HapCrypto.sha512(pad(a), pad(bigB)))
        if (u.mod(N) == BigInteger.ZERO) return null

        // S = (A * v^u)^b mod N, then K = H(S).
        val s = a.multiply(verifier.modPow(u, N)).mod(N).modPow(b, N)
        sessionKey = HapCrypto.sha512(s.minimalBytes())

        val hN = BigInteger(1, HapCrypto.sha512(N.minimalBytes()))
        val hG = BigInteger(1, HapCrypto.sha512(G.minimalBytes()))
        val hXor = hN.xor(hG).minimalBytes()

        val expectedM1 = HapCrypto.sha512(
            hXor,
            HapCrypto.sha512(USER),
            salt,
            a.minimalBytes(),
            bigB.minimalBytes(),
            sessionKey
        )
        if (!MessageDigest.isEqual(expectedM1, clientProof)) return null
        return HapCrypto.sha512(a.minimalBytes(), expectedM1, sessionKey)
    }

    private companion object {
        val USER = "Pair-Setup".toByteArray(Charsets.US_ASCII)
        const val PAD_LENGTH = 384
        val G: BigInteger = BigInteger.valueOf(5)
        val N: BigInteger = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E08" +
                "8A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B" +
                "302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9" +
                "A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE6" +
                "49286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8" +
                "FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
                "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C" +
                "180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
                "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D" +
                "04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7D" +
                "B3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D226" +
                "1AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
                "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFC" +
                "E0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
            16
        )

        fun pad(value: BigInteger): ByteArray {
            val raw = value.minimalBytes()
            val out = ByteArray(PAD_LENGTH)
            if (raw.size >= PAD_LENGTH) {
                raw.copyInto(out, 0, raw.size - PAD_LENGTH, raw.size)
            } else {
                raw.copyInto(out, PAD_LENGTH - raw.size)
            }
            return out
        }

        fun concat(vararg parts: ByteArray): ByteArray {
            val out = ByteArray(parts.sumOf { it.size })
            var offset = 0
            for (part in parts) {
                part.copyInto(out, offset)
                offset += part.size
            }
            return out
        }
    }
}

internal fun BigInteger.minimalBytes(): ByteArray {
    if (signum() == 0) return ByteArray(0)
    val raw = toByteArray()
    return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
}
