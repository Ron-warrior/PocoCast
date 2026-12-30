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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

/**
 * Known-answer vector generated independently with a python3 script (hashlib +
 * built-in pow) for the HAP SRP group: RFC 5054 3072-bit MODP modulus,
 * generator 5, SHA-512, username "Pair-Setup", password "1111", fixed a, b
 * and salt. Script (also kept in airplay/src/test/resources/srp3072_vector.py):
 *
 *   N = int(RFC3526_GROUP_3072_HEX, 16); g = 5; H = sha512
 *   a = int("01"*32 + "23"*32, 16) % N; b = int("45"*32 + "67"*32, 16) % N
 *   salt = bytes.fromhex("00112233445566778899aabbccddeeff")
 *   A = pow(g, a, N)
 *   k = int(H(pad384(N) + pad384(g)))
 *   x = int(H(min(salt) + H(b"Pair-Setup:1111")))
 *   B = (k * g^x + g^b) % N
 *   u = int(H(pad384(A) + pad384(B)))
 *   S = (B - k * g^x)^(a + u*x) % N
 *   K = H(min(S)); M1 = H(H(min(N)) xor H(min(g)) | H(user) | min(salt) | min(A) | min(B) | K)
 *   M2 = H(min(A) | M1 | K)
 */
class Srp6aTest {

    private val aHex =
        "0101010101010101010101010101010101010101010101010101010101010101" +
            "2323232323232323232323232323232323232323232323232323232323232323"
    private val saltHex = "00112233445566778899aabbccddeeff"
    private val aHexExpected =
        "664de511a3caf6ae33c1abe5c91c00eddc1e825235ec483691ac8730f096d14906e6d865c831258893133eb86a339be87ac517efa25b2c058f81f45f5b0669d40b3a70bec9c109c784c2001653d0fb3a4a1192566902a9a483c71bb61f6ed3a2df26867f792343a0d620021d197d2f31cebb2a2f2e33a755bc024afa362972fe572f856e60d77a97b4006a7a16c95232a1eccb69104e3034a6fb88fe59721f4845f18a11c1a28d68482d4158f6b58f073831bd6e921dc722843ddf84af82e0ee13934e9c64231c438be8ed9cd1e7183f49bcb0c31c1d6e9b1ee64a44894966dc42ed3a2ceaefc6aaa3176f4f1ab403d10b19cab476e6484514af2b50fddfc9647e3622360f6e10b39c73554c49542080d5f7259738bd4216b88e2308030836afd6203e30d54f9813b2ec343740f1d823e7a3c462385e7961e39f9dd08ea16d857483e080208c28d6990785e485bcf1a3039adcbfa3729ae81c423d491f64dccf42715f86d7afe180a05900f295780a20801f9219d57e39473e93b62d40e224b4"
    private val bHex =
        "4720bdcb0dd533d6ddf9bb849573f5d6ec515ad596affa45b953cc237393074c3c4de0a9841288a4c91899859b0c20714c5f4c0831e84fe5236f851e19c9817a37e15f029966cba4d6ad564ede442d948213e0440f8800532dcd340ffab1e54195597a397e6bbde297f4aaba9d5b6cd3cac78c019f696d7228dd5527f89838a3147a9092489d724314c8d0de9ed017440bfdf872ce4fc93df6b76ddd9e77ddd278db36fb3af8d4585b6ce7c94179e76fe1c8792aeb7b90d06c8f73d6098d6fd99e39e5019929544a2e05f21a00ec6af97ae9a103d3db07796928e5aaee15c608fb6ac8a4186b6a47db9f51e70fc142c89475ff82361cecfe04be1a0ff3d62eaaabd6aad7a66a4700e7954f9359c43d0a9f4b6bd197969f6cead2cec2d792f2a192b4bdf2a29d602bc411e608d02459ef6fc44965e44ce9d03f23cd6ae760085b6f63818be3cf926c7b82af10f09a9c1c805df4496c0296fdbdec504e1eb13d266bcb9e51dd733b9e0687d5abbd4a5446baf24952ee4a9d94128ca72617ceea9e"
    private val kHex = "63baddacde1aebc98978aea1af721ea0b63d48fa17a5a5f38827c008f74a1568b27c292526d08f098b45b734c770ce2a62ec790cd7c0d7a9f4d008aa051d3150"
    private val m1Hex = "8910421f78aff638a7c21793a8fb929ecc486bcd26939d1491eafffb6f1aaf6b8ac8e04cbf951757e266ee7297a7dd876610078fea7d6c56d40cef334f89ba77"
    private val m2Hex = "2e58912b0fc5fa71a2ec2aab0913af586de356501be0a28baa9a74011e027fa94c125370c257fccb49280ae8d0c4cbcdd8a86819b06ac847bda8452b1d9315a2"

    @Test
    fun matchesIndependentKnownAnswerVector() {
        val client = Srp6aClient(password = "1111", privateA = BigInteger(aHex, 16))
        assertArrayEquals(hex(aHexExpected), client.publicKeyA)

        val m1 = client.process(hex(saltHex), hex(bHex))
        assertArrayEquals(hex(m1Hex), m1)
        assertArrayEquals(hex(kHex), client.sessionKey)
        assertTrue(client.verifyServerProof(hex(m2Hex)))
    }

    @Test
    fun rejectsWrongServerProof() {
        val client = Srp6aClient(password = "1111", privateA = BigInteger(aHex, 16))
        client.process(hex(saltHex), hex(bHex))
        val bad = hex(m2Hex)
        bad[0] = (bad[0].toInt() xor 0x80).toByte()
        assertFalse(client.verifyServerProof(bad))
        assertFalse(client.verifyServerProof(ByteArray(0)))
    }

    @Test
    fun wrongPinChangesProofAndKey() {
        val right = Srp6aClient(password = "1111", privateA = BigInteger(aHex, 16))
        val wrong = Srp6aClient(password = "0000", privateA = BigInteger(aHex, 16))
        val rightProof = right.process(hex(saltHex), hex(bHex))
        val wrongProof = wrong.process(hex(saltHex), hex(bHex))
        assertNotEquals(rightProof.toHex(), wrongProof.toHex())
        assertNotEquals(right.sessionKey.toHex(), wrong.sessionKey.toHex())
    }

    @Test
    fun paddedServerPublicKeyIsAccepted() {
        val client = Srp6aClient(password = "1111", privateA = BigInteger(aHex, 16))
        val paddedB = ByteArray(384).also { hex(bHex).copyInto(it, 384 - hex(bHex).size) }
        assertArrayEquals(hex(m1Hex), client.process(hex(saltHex), paddedB))
    }

    @Test
    fun rejectsZeroServerPublicKey() {
        val client = Srp6aClient(password = "1111", privateA = BigInteger(aHex, 16))
        try {
            client.process(hex(saltHex), ByteArray(384))
            fail("B = 0 must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
