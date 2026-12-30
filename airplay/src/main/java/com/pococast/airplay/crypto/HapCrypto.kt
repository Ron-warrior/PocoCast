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

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Cryptographic primitives used by HomeKit Accessory Protocol pairing and by
 * the encrypted AirPlay control/event channels.
 *
 * Layout and key-derivation strings follow pyatv's `pyatv/auth/hap_srp.py` and
 * `pyatv/protocols/airplay/auth/__init__.py` (MIT). Bouncy Castle provides the
 * curve, AEAD and HKDF implementations.
 */
object HapCrypto {

    private val rng = SecureRandom()

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { rng.nextBytes(it) }

    fun sha512(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-512")
        for (part in parts) digest.update(part)
        return digest.digest()
    }

    /** HKDF-SHA512 with the textual salt/info strings AirPlay uses. */
    fun hkdfSha512(ikm: ByteArray, salt: String, info: String, length: Int = 32): ByteArray =
        hkdfSha512Bytes(ikm, salt.toByteArray(Charsets.US_ASCII), info.toByteArray(Charsets.US_ASCII), length)

    /** HKDF-SHA512 with raw salt and info bytes (RFC 5869). */
    fun hkdfSha512Bytes(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        val hkdf = HKDFBytesGenerator(SHA512Digest())
        hkdf.init(HKDFParameters(ikm, salt, info))
        val out = ByteArray(length)
        hkdf.generateBytes(out, 0, length)
        return out
    }

    /** ChaCha20-Poly1305 seal; returns ciphertext followed by the 16-byte tag. */
    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray? = null): ByteArray {
        require(nonce.size == 12) { "ChaCha20-Poly1305 needs a 12-byte nonce" }
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key), TAG_BITS, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        var written = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        written += cipher.doFinal(out, written)
        return if (written == out.size) out else out.copyOf(written)
    }

    /** ChaCha20-Poly1305 open. Throws on a bad tag or malformed ciphertext. */
    fun open(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray? = null): ByteArray {
        require(nonce.size == 12) { "ChaCha20-Poly1305 needs a 12-byte nonce" }
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(key), TAG_BITS, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(ciphertext.size))
        var written = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
        written += cipher.doFinal(out, written)
        return if (written == out.size) out else out.copyOf(written)
    }

    /**
     * Nonce built from an 8-byte ASCII tag, left-padded with four zero bytes:
     * `PV-Msg02`, `PV-Msg03`, `PS-Msg05`, `PS-Msg06`.
     */
    fun nonceFromTag(tag: String): ByteArray {
        val bytes = tag.toByteArray(Charsets.US_ASCII)
        require(bytes.size <= 12) { "nonce tag too long: $tag" }
        val out = ByteArray(12)
        bytes.copyInto(out, 12 - bytes.size)
        return out
    }

    /** Nonce for HAP transport frames: 4 zero bytes followed by the counter, little-endian. */
    fun frameNonce(counter: Long): ByteArray {
        val out = ByteArray(12)
        for (i in 0 until 8) {
            out[4 + i] = ((counter ushr (8 * i)) and 0xFF).toByte()
        }
        return out
    }

    // ---- Ed25519 long-term identity ----

    fun ed25519Public(seed: ByteArray): ByteArray {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        return Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
    }

    fun ed25519Sign(seed: ByteArray, message: ByteArray): ByteArray {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(seed, 0))
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    fun ed25519Verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        return try {
            val signer = Ed25519Signer()
            signer.init(false, Ed25519PublicKeyParameters(publicKey, 0))
            signer.update(message, 0, message.size)
            signer.verifySignature(signature)
        } catch (_: RuntimeException) {
            false
        }
    }

    // ---- X25519 ephemeral key agreement (pair-verify) ----

    fun x25519Public(privateKey: ByteArray): ByteArray {
        require(privateKey.size == 32) { "X25519 private key must be 32 bytes" }
        return X25519PrivateKeyParameters(privateKey, 0).generatePublicKey().encoded
    }

    fun x25519Shared(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        require(privateKey.size == 32) { "X25519 private key must be 32 bytes" }
        require(peerPublicKey.size == 32) { "X25519 public key must be 32 bytes" }
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(privateKey, 0))
        val out = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(peerPublicKey, 0), out, 0)
        return out
    }

    // ---- HAP channel key derivation ----

    /**
     * Control-channel keys. Returns (writeKey, readKey) from the client's point
     * of view: the client encrypts outgoing frames with `Control-Write-Encryption-Key`
     * and decrypts incoming frames with `Control-Read-Encryption-Key`.
     */
    fun deriveControlKeys(sharedSecret: ByteArray): Pair<ByteArray, ByteArray> {
        val write = hkdfSha512(sharedSecret, "Control-Salt", "Control-Write-Encryption-Key")
        val read = hkdfSha512(sharedSecret, "Control-Salt", "Control-Read-Encryption-Key")
        return write to read
    }

    /**
     * Event-channel keys. The receiver opens this connection, so its direction
     * is reversed: we encrypt our acknowledgements with `Events-Read-Encryption-Key`
     * and decrypt receiver events with `Events-Write-Encryption-Key`.
     */
    fun deriveEventKeys(sharedSecret: ByteArray): Pair<ByteArray, ByteArray> {
        val write = hkdfSha512(sharedSecret, "Events-Salt", "Events-Read-Encryption-Key")
        val read = hkdfSha512(sharedSecret, "Events-Salt", "Events-Write-Encryption-Key")
        return write to read
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    private const val TAG_BITS = 128
}
