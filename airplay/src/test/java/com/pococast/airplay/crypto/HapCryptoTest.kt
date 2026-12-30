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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HapCryptoTest {

    @Test
    fun chacha20Poly1305MatchesRfc8439() {
        // RFC 8439 section 2.8.2 AEAD test vector.
        val key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = hex("070000004041424344454647")
        val aad = hex("50515253c0c1c2c3c4c5c6c7")
        val plaintext = (
            "Ladies and Gentlemen of the class of '99: If I could offer you only " +
                "one tip for the future, sunscreen would be it."
            ).toByteArray(Charsets.US_ASCII)
        val ciphertext = hex(
            "d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d6" +
                "3dbea45e8ca9671282fafb69da92728b1a71de0a9e060b2905d6a5b67ecd3b36" +
                "92ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7bc" +
                "3ff4def08e4b7a9de576d26586cec64b6116"
        )
        val tag = hex("1ae10b594f09e26a7e902ecbd0600691")

        val sealed = HapCrypto.seal(key, nonce, plaintext, aad)
        assertArrayEquals(ciphertext + tag, sealed)
        assertArrayEquals(plaintext, HapCrypto.open(key, nonce, sealed, aad))

        val tampered = sealed.copyOf()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        try {
            HapCrypto.open(key, nonce, tampered, aad)
            fail("tampered ciphertext must not authenticate")
        } catch (_: Exception) {
            // expected: Poly1305 tag mismatch
        }
    }

    @Test
    fun x25519MatchesRfc7748() {
        val alicePrivate = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePublic = hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        val bobPrivate = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobPublic = hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        val shared = hex("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")

        assertArrayEquals(alicePublic, HapCrypto.x25519Public(alicePrivate))
        assertArrayEquals(bobPublic, HapCrypto.x25519Public(bobPrivate))
        assertArrayEquals(shared, HapCrypto.x25519Shared(alicePrivate, bobPublic))
        assertArrayEquals(shared, HapCrypto.x25519Shared(bobPrivate, alicePublic))
    }

    @Test
    fun ed25519MatchesRfc8032() {
        // RFC 8032 section 7.1 TEST 1 (empty message).
        val seed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val publicKey = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val signature = hex(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        )
        assertArrayEquals(publicKey, HapCrypto.ed25519Public(seed))
        assertArrayEquals(signature, HapCrypto.ed25519Sign(seed, ByteArray(0)))
        assertTrue(HapCrypto.ed25519Verify(publicKey, ByteArray(0), signature))
        val bad = signature.copyOf()
        bad[10] = (bad[10].toInt() xor 0x01).toByte()
        assertFalse(HapCrypto.ed25519Verify(publicKey, ByteArray(0), bad))
        assertFalse(HapCrypto.ed25519Verify(publicKey, byteArrayOf(1), signature))
    }

    @Test
    fun hkdfSha512MatchesIndependentPythonVector() {
        // RFC 5869 algorithm with SHA-512; expected output computed independently
        // with python3 hmac/hashlib.
        val ikm = ByteArray(22) { (0x0b + it).toByte() }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        val expected = hex(
            "867879ebb23f4613284925136152801fb38e1b224cca3e2bcd1e9cc6efc2963ef" +
                "4ad736d601e9dd08caa"
        )
        assertArrayEquals(expected, HapCrypto.hkdfSha512Bytes(ikm, salt, info, 42))
    }

    @Test
    fun textualHkdfMatchesRawBytesAndChannelKeyInfoStrings() {
        val shared = ByteArray(32) { 0x11 }
        val raw = HapCrypto.hkdfSha512Bytes(
            shared,
            "Control-Salt".toByteArray(Charsets.US_ASCII),
            "Control-Write-Encryption-Key".toByteArray(Charsets.US_ASCII)
        )
        val (controlWrite, controlRead) = HapCrypto.deriveControlKeys(shared)
        assertArrayEquals(raw, controlWrite)
        assertArrayEquals(
            HapCrypto.hkdfSha512(shared, "Control-Salt", "Control-Read-Encryption-Key"),
            controlRead
        )
        assertFalse(controlWrite.contentEquals(controlRead))

        val (eventWrite, eventRead) = HapCrypto.deriveEventKeys(shared)
        assertArrayEquals(
            HapCrypto.hkdfSha512(shared, "Events-Salt", "Events-Read-Encryption-Key"),
            eventWrite
        )
        assertArrayEquals(
            HapCrypto.hkdfSha512(shared, "Events-Salt", "Events-Write-Encryption-Key"),
            eventRead
        )
        assertFalse(eventWrite.contentEquals(controlWrite))
    }

    @Test
    fun nonceHelpers() {
        assertArrayEquals(hex("0000000050562d4d73673032"), HapCrypto.nonceFromTag("PV-Msg02"))
        assertArrayEquals(hex("0000000050532d4d73673035"), HapCrypto.nonceFromTag("PS-Msg05"))
        assertArrayEquals(hex("000000000100000000000000"), HapCrypto.frameNonce(1))
        assertArrayEquals(hex("00000000ffffffff00000000"), HapCrypto.frameNonce(0xFFFFFFFFL))
    }

    @Test
    fun constantTimeEquals() {
        assertTrue(HapCrypto.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3)))
        assertFalse(HapCrypto.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 4)))
        assertFalse(HapCrypto.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2)))
        assertEquals(32, HapCrypto.randomBytes(32).size)
    }

    private fun hex(text: String): ByteArray {
        require(text.length % 2 == 0)
        return ByteArray(text.length / 2) { i ->
            text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
