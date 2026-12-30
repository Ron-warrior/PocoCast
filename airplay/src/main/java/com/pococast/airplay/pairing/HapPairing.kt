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
import com.pococast.airplay.crypto.Srp6aClient
import com.pococast.airplay.transport.HttpResponse

/** Outcome of a HAP pair-setup exchange. */
sealed class PairSetupResult {
    /** Full pairing finished (M1-M6); the receiver stored our long-term key. */
    data class Paired(val credentials: PairingCredentials) : PairSetupResult()

    /**
     * Transient or one-time pairing stopped after M4. The SRP session key is
     * the root for the HAP channel keys on the same TCP connection.
     */
    data class SessionReady(val sharedSecret: ByteArray) : PairSetupResult()

    data class Failed(val message: String, val errorCode: Int? = null) : PairSetupResult()
}

/**
 * HomeKit Accessory Protocol pairing for AirPlay:
 *
 *  - `/pair-pin-start` asks the receiver to show a 4-digit PIN.
 *  - pair-setup M1-M6 exchanges an Ed25519 identity after SRP-6a proves the PIN.
 *  - transient / one-time pair-setup stops after M4 and uses the SRP key directly.
 *  - pair-verify proves the stored Ed25519 identity on a fresh connection and
 *    yields the X25519 shared secret used for channel encryption.
 *
 * Header values and message layout follow pyatv's `AirPlayHapPairSetupProcedure`,
 * `AirPlayHapPairVerifyProcedure` and `hap_transient.py` (MIT). `X-Apple-Client-Name`
 * is sent on pairing requests because tvOS 27 refuses /pair-setup without it.
 */
class HapPairing(
    private val io: PairingIo,
    private val clientName: String = "PocoCast",
    private val log: (String) -> Unit = {}
) {
    private var salt: ByteArray? = null
    private var serverPublicKey: ByteArray? = null
    private var hkpVersion: String = "3"
    private var beganTransient: Boolean = false

    /**
     * POST /pair-pin-start. No Content-Type and no X-Apple-HKP: Apple TV answers
     * 501 when either is present on this endpoint. Returns the HTTP status or -1.
     */
    fun pairPinStart(): Int = try {
        val response = io.post("/pair-pin-start", ByteArray(0), baseHeaders(hkp = null, contentType = false))
        response.statusCode
    } catch (t: Throwable) {
        log("pair-pin-start failed: ${t.message}")
        -1
    }

    /**
     * Sends pair-setup M1 and consumes M2. For a PIN exchange, use
     * `transient = false` and pass the PIN to [completePairSetup] after the TV
     * shows it. For transient pairing the PIN is fixed ("3939") and flags
     * announce transient mode. Returns true when salt and B were received.
     */
    fun beginPairSetup(transient: Boolean = false): Boolean {
        salt = null
        serverPublicKey = null
        beganTransient = transient
        hkpVersion = if (transient) "4" else "3"
        val m1Entries = mutableListOf(
            Tlv8.METHOD to byteArrayOf(0x00),
            Tlv8.STATE to byteArrayOf(0x01)
        )
        if (transient) {
            // kTLVType_Flags = kTLVFlag_PairSetupTransient (0x10), 4-byte integer.
            m1Entries.add(Tlv8.FLAGS to byteArrayOf(0x00, 0x00, 0x00, 0x10))
        }
        val m1 = Tlv8.encode(m1Entries)
        return try {
            var response = postSetup(m1)
            if (response.statusCode == 470 && hkpVersion != "3") {
                log("pair-setup M1 answered 470; retrying with X-Apple-HKP: 3")
                hkpVersion = "3"
                response = postSetup(m1)
            }
            if (!response.isSuccess) {
                log("pair-setup M1 failed: HTTP ${response.statusCode}")
                return false
            }
            val tlv = Tlv8.decode(response.body)
            val error = errorCode(tlv)
            if (error != null) {
                log("pair-setup M2 error TLV $error")
                return false
            }
            val state = stateOf(tlv)
            if (state != null && state != 2) {
                log("pair-setup M2 unexpected state $state")
                return false
            }
            val receivedSalt = tlv[Tlv8.SALT]
            val receivedKey = tlv[Tlv8.PUBLIC_KEY]
            if (receivedSalt == null || receivedSalt.isEmpty() ||
                receivedKey == null || receivedKey.isEmpty()
            ) {
                log("pair-setup M2 missing salt or server public key")
                return false
            }
            salt = receivedSalt
            serverPublicKey = receivedKey
            log("pair-setup M2 received salt=${receivedSalt.size}B B=${receivedKey.size}B")
            true
        } catch (t: Throwable) {
            log("pair-setup M1/M2 failed: ${t.message}")
            false
        }
    }

    /** Convenience wrapper: M1/M2, then M3-M6 with the given PIN. */
    fun pairSetup(
        pin: String,
        clientId: String,
        clientLtsk: ByteArray,
        transient: Boolean = false,
        oneTime: Boolean = false
    ): PairSetupResult {
        if (!beginPairSetup(transient)) {
            return PairSetupResult.Failed("pair-setup M1/M2 failed")
        }
        return completePairSetup(pin, clientId, clientLtsk, oneTime = oneTime, transient = transient)
    }

    /**
     * Runs pair-setup M3-M6 with the PIN shown on the receiver. Call
     * [beginPairSetup] first. For a one-time session (`oneTime = true`) or a
     * transient exchange, stops after M4 and returns [PairSetupResult.SessionReady].
     */
    fun completePairSetup(
        pin: String,
        clientId: String,
        clientLtsk: ByteArray,
        oneTime: Boolean = false,
        transient: Boolean = false
    ): PairSetupResult {
        val currentSalt = salt
        val currentServerKey = serverPublicKey
        if (currentSalt == null || currentServerKey == null) {
            return PairSetupResult.Failed("beginPairSetup was not called")
        }
        if (clientLtsk.size != 32) {
            return PairSetupResult.Failed("client Ed25519 seed must be 32 bytes")
        }
        return try {
            val srp = Srp6aClient(password = pin)
            val proofM1 = srp.process(currentSalt, currentServerKey)
            val m3 = Tlv8.encode(
                listOf(
                    Tlv8.STATE to byteArrayOf(0x03),
                    Tlv8.PUBLIC_KEY to srp.publicKeyA,
                    Tlv8.PROOF to proofM1
                )
            )
            val response3 = postSetup(m3)
            if (!response3.isSuccess) {
                return PairSetupResult.Failed("pair-setup M3 failed: HTTP ${response3.statusCode}")
            }
            val tlv4 = Tlv8.decode(response3.body)
            errorCode(tlv4)?.let { code ->
                return PairSetupResult.Failed("pair-setup M4 error TLV $code (wrong PIN?)", code)
            }
            val state4 = stateOf(tlv4)
            if (state4 != null && state4 != 4) {
                return PairSetupResult.Failed("pair-setup M4 unexpected state $state4")
            }
            val serverProof = tlv4[Tlv8.PROOF]
                ?: return PairSetupResult.Failed("pair-setup M4 missing server proof")
            if (!srp.verifyServerProof(serverProof)) {
                return PairSetupResult.Failed("pair-setup M4 server proof mismatch")
            }
            log("pair-setup M4 verified")

            if (oneTime || transient || beganTransient) {
                log("pair-setup session ready after M4 (${if (oneTime) "one-time" else "transient"})")
                return PairSetupResult.SessionReady(srp.sessionKey)
            }

            val sessionKey = srp.sessionKey
            val encryptKey = HapCrypto.hkdfSha512(
                sessionKey, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info"
            )
            val controllerX = HapCrypto.hkdfSha512(
                sessionKey, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info"
            )
            val clientLtpk = HapCrypto.ed25519Public(clientLtsk)
            val clientIdBytes = clientId.toByteArray(Charsets.UTF_8)
            val deviceInfo = controllerX + clientIdBytes + clientLtpk
            val deviceSignature = HapCrypto.ed25519Sign(clientLtsk, deviceInfo)
            val deviceTlv = Tlv8.encode(
                listOf(
                    Tlv8.IDENTIFIER to clientIdBytes,
                    Tlv8.PUBLIC_KEY to clientLtpk,
                    Tlv8.SIGNATURE to deviceSignature
                )
            )
            val encrypted5 = HapCrypto.seal(
                encryptKey, HapCrypto.nonceFromTag("PS-Msg05"), deviceTlv
            )
            val m5 = Tlv8.encode(
                listOf(
                    Tlv8.STATE to byteArrayOf(0x05),
                    Tlv8.ENCRYPTED_DATA to encrypted5
                )
            )
            val response5 = postSetup(m5)
            if (!response5.isSuccess) {
                return PairSetupResult.Failed("pair-setup M5 failed: HTTP ${response5.statusCode}")
            }
            val tlv6 = Tlv8.decode(response5.body)
            errorCode(tlv6)?.let { code ->
                // tvOS 27 answers M5 with kTLVError_Unknown even for a correct
                // PIN; callers use the error code to switch to one-time pairing.
                return PairSetupResult.Failed("pair-setup M6 error TLV $code", code)
            }
            val state6 = stateOf(tlv6)
            if (state6 != null && state6 != 6) {
                return PairSetupResult.Failed("pair-setup M6 unexpected state $state6")
            }
            val encrypted6 = tlv6[Tlv8.ENCRYPTED_DATA]
                ?: return PairSetupResult.Failed("pair-setup M6 missing encrypted identity")
            val accessoryTlv = Tlv8.decode(
                HapCrypto.open(encryptKey, HapCrypto.nonceFromTag("PS-Msg06"), encrypted6)
            )
            val accessoryId = accessoryTlv[Tlv8.IDENTIFIER]
            val accessoryLtpk = accessoryTlv[Tlv8.PUBLIC_KEY]
            val accessorySignature = accessoryTlv[Tlv8.SIGNATURE]
            if (accessoryId == null || accessoryLtpk == null || accessorySignature == null) {
                return PairSetupResult.Failed("pair-setup M6 identity is incomplete")
            }
            val accessoryX = HapCrypto.hkdfSha512(
                sessionKey, "Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info"
            )
            val accessoryInfo = accessoryX + accessoryId + accessoryLtpk
            if (!HapCrypto.ed25519Verify(accessoryLtpk, accessoryInfo, accessorySignature)) {
                return PairSetupResult.Failed("pair-setup M6 accessory signature mismatch")
            }
            log("pair-setup M6 accessory identity verified")
            PairSetupResult.Paired(
                PairingCredentials(
                    clientId = clientId,
                    clientLtsk = clientLtsk.copyOf(),
                    clientLtpk = clientLtpk,
                    accessoryId = String(accessoryId, Charsets.UTF_8),
                    accessoryLtpk = accessoryLtpk
                )
            )
        } catch (t: Throwable) {
            log("pair-setup failed: ${t.message}")
            PairSetupResult.Failed("pair-setup failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * Runs pair-verify M1-M4 with stored credentials and returns the raw X25519
     * shared secret (the root for control and event channel keys), or null.
     */
    fun pairVerify(credentials: PairingCredentials): ByteArray? {
        if (credentials.clientLtsk.size != 32) {
            log("pair-verify: bad client seed size")
            return null
        }
        return try {
            val ephemeralPrivate = HapCrypto.randomBytes(32)
            val ourPublic = HapCrypto.x25519Public(ephemeralPrivate)
            val m1 = Tlv8.encode(
                listOf(
                    Tlv8.STATE to byteArrayOf(0x01),
                    Tlv8.PUBLIC_KEY to ourPublic
                )
            )
            val response1 = postVerify(m1)
            if (!response1.isSuccess) {
                log("pair-verify M1 failed: HTTP ${response1.statusCode}")
                return null
            }
            val tlv2 = Tlv8.decode(response1.body)
            errorCode(tlv2)?.let {
                log("pair-verify M2 error TLV $it")
                return null
            }
            val serverPublic = tlv2[Tlv8.PUBLIC_KEY]
            val encrypted2 = tlv2[Tlv8.ENCRYPTED_DATA]
            if (serverPublic == null || encrypted2 == null) {
                log("pair-verify M2 missing public key or encrypted data")
                return null
            }
            val shared = HapCrypto.x25519Shared(ephemeralPrivate, serverPublic)
            val verifyKey = HapCrypto.hkdfSha512(
                shared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info"
            )
            val accessoryTlv = Tlv8.decode(
                HapCrypto.open(verifyKey, HapCrypto.nonceFromTag("PV-Msg02"), encrypted2)
            )
            val accessoryId = accessoryTlv[Tlv8.IDENTIFIER]
            val accessorySignature = accessoryTlv[Tlv8.SIGNATURE]
            if (credentials.accessoryLtpk.isNotEmpty()) {
                if (accessoryId == null || accessorySignature == null) {
                    log("pair-verify M2 has no accessory identity to verify")
                    return null
                }
                val accessoryInfo = serverPublic + accessoryId + ourPublic
                if (!HapCrypto.ed25519Verify(credentials.accessoryLtpk, accessoryInfo, accessorySignature)) {
                    log("pair-verify M2 accessory signature mismatch")
                    return null
                }
                if (credentials.accessoryId.isNotEmpty() &&
                    String(accessoryId, Charsets.UTF_8) != credentials.accessoryId
                ) {
                    log("pair-verify M2 accessory identifier mismatch")
                    return null
                }
            }

            val clientIdBytes = credentials.clientId.toByteArray(Charsets.UTF_8)
            val ourInfo = ourPublic + clientIdBytes + serverPublic
            val ourSignature = HapCrypto.ed25519Sign(credentials.clientLtsk, ourInfo)
            val clientTlv = Tlv8.encode(
                listOf(
                    Tlv8.IDENTIFIER to clientIdBytes,
                    Tlv8.SIGNATURE to ourSignature
                )
            )
            val encrypted3 = HapCrypto.seal(
                verifyKey, HapCrypto.nonceFromTag("PV-Msg03"), clientTlv
            )
            val m3 = Tlv8.encode(
                listOf(
                    Tlv8.STATE to byteArrayOf(0x03),
                    Tlv8.ENCRYPTED_DATA to encrypted3
                )
            )
            val response3 = postVerify(m3)
            if (!response3.isSuccess) {
                log("pair-verify M3 failed: HTTP ${response3.statusCode}")
                return null
            }
            val tlv4 = Tlv8.decode(response3.body)
            errorCode(tlv4)?.let {
                log("pair-verify M4 error TLV $it")
                return null
            }
            val state4 = stateOf(tlv4)
            if (state4 != null && state4 != 4) {
                log("pair-verify M4 unexpected state $state4")
                return null
            }
            log("pair-verify complete")
            shared
        } catch (t: Throwable) {
            log("pair-verify failed: ${t.message}")
            null
        }
    }

    // ---- internals ----

    private fun postSetup(body: ByteArray): HttpResponse =
        io.post("/pair-setup", body, baseHeaders(hkp = hkpVersion, contentType = true))

    private fun postVerify(body: ByteArray): HttpResponse =
        io.post("/pair-verify", body, baseHeaders(hkp = "3", contentType = true))

    private fun baseHeaders(hkp: String?, contentType: Boolean): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = USER_AGENT
        headers["X-Apple-Client-Name"] = clientName
        if (contentType) headers["Content-Type"] = "application/octet-stream"
        if (hkp != null) headers["X-Apple-HKP"] = hkp
        headers["Connection"] = "keep-alive"
        return headers
    }

    private fun errorCode(tlv: Map<Int, ByteArray>): Int? =
        tlv[Tlv8.ERROR]?.firstOrNull()?.let { it.toInt() and 0xFF }

    private fun stateOf(tlv: Map<Int, ByteArray>): Int? =
        tlv[Tlv8.STATE]?.firstOrNull()?.let { it.toInt() and 0xFF }

    companion object {
        const val USER_AGENT = "AirPlay/950.7.1"

        /** Pairing PIN the receiver shows. */
        const val TRANSIENT_PIN = "3939"
    }
}
