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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HapPairingTest {

    private val clientId = "PocoCast-Android"
    private val clientSeed = ByteArray(32) { (0x10 + it).toByte() }

    @Test
    fun pinPairSetupAndPairVerifyRoundTrip() {
        FakePairingServer().use { server ->
            assertEquals(200, rawIo(server).use { io ->
                HapPairing(io, "PocoCast").pairPinStart()
            })

            val credentials = rawIo(server).use { io ->
                val pairing = HapPairing(io, "PocoCast")
                assertTrue(pairing.pairPinStart() in 200..299)
                assertTrue(pairing.beginPairSetup())
                val result = pairing.completePairSetup("1111", clientId, clientSeed)
                assertTrue("pair-setup failed: $result", result is PairSetupResult.Paired)
                (result as PairSetupResult.Paired).credentials
            }

            assertArrayEquals(HapCrypto.ed25519Public(clientSeed), credentials.clientLtpk)
            assertEquals(FakePairingServer.SERVER_ID, credentials.accessoryId)
            assertArrayEquals(FakePairingServer.serverLtpk, credentials.accessoryLtpk)
            assertEquals(clientId, server.pairedClientId)
            assertArrayEquals(credentials.clientLtpk, server.pairedClientLtpk)

            val shared = rawIo(server).use { io ->
                HapPairing(io, "PocoCast").pairVerify(credentials)
            }
            assertNotNull(shared)
            assertTrue(server.verifySucceeded)
            assertArrayEquals(server.lastVerifySharedSecret, shared)
            assertEquals(32, shared!!.size)

            // Every pairing request must name the client (tvOS 27 requirement).
            val setupAndVerify = server.requests.filter {
                it.path == "/pair-setup" || it.path == "/pair-verify"
            }
            assertTrue(setupAndVerify.isNotEmpty())
            setupAndVerify.forEach { request ->
                assertEquals("PocoCast", request.headers["x-apple-client-name"])
                assertEquals("AirPlay/950.7.1", request.headers["user-agent"])
                assertEquals("application/octet-stream", request.headers["content-type"])
            }
            val pinStart = server.requests.first { it.path == "/pair-pin-start" }
            assertEquals("PocoCast", pinStart.headers["x-apple-client-name"])
            assertNull(pinStart.headers["content-type"])
            assertNull(pinStart.headers["x-apple-hkp"])
        }
    }

    @Test
    fun wrongPinFailsAtM4() {
        FakePairingServer().use { server ->
            rawIo(server).use { io ->
                val pairing = HapPairing(io, "PocoCast")
                assertTrue(pairing.beginPairSetup())
                val result = pairing.completePairSetup("9999", clientId, clientSeed)
                assertTrue(result is PairSetupResult.Failed)
                assertEquals(0x02, (result as PairSetupResult.Failed).errorCode)
            }
            assertNull(server.pairedClientId)
            assertFalse(server.verifySucceeded)
        }
    }

    @Test
    fun conveniencePairSetupReturnsFailedForWrongPin() {
        FakePairingServer().use { server ->
            rawIo(server).use { io ->
                val result = HapPairing(io).pairSetup("0000", clientId, clientSeed)
                assertTrue(result is PairSetupResult.Failed)
            }
        }
    }

    @Test
    fun transientPairSetupStopsAfterM4WithSrpSharedSecret() {
        FakePairingServer().use { server ->
            rawIo(server).use { io ->
                val pairing = HapPairing(io, "PocoCast")
                assertTrue(pairing.beginPairSetup(transient = true))
                val result = pairing.completePairSetup(
                    HapPairing.TRANSIENT_PIN, clientId, clientSeed, transient = true
                )
                assertTrue("transient failed: $result", result is PairSetupResult.SessionReady)
                val shared = (result as PairSetupResult.SessionReady).sharedSecret
                assertArrayEquals(server.lastSrpSharedSecret, shared)
            }
            assertNull(server.pairedClientId)
            assertTrue(server.requests.none { it.path == "/pair-verify" })
            // M1 carried the transient flags TLV; there was no M5.
            val m1Tlv = Tlv8.decode(server.requests.first { it.path == "/pair-setup" }.body)
            assertTrue(m1Tlv.containsKey(Tlv8.FLAGS))
            assertEquals("4", server.requests.first { it.path == "/pair-setup" }.headers["x-apple-hkp"])
            assertEquals(
                2,
                server.requests.count { it.path == "/pair-setup" }
            )
        }
    }

    @Test
    fun oneTimePairSetupStopsAfterM4WithoutTransientFlag() {
        FakePairingServer().use { server ->
            rawIo(server).use { io ->
                val pairing = HapPairing(io, "PocoCast")
                assertTrue(pairing.beginPairSetup())
                val result = pairing.completePairSetup(
                    "1111", clientId, clientSeed, oneTime = true
                )
                assertTrue("one-time failed: $result", result is PairSetupResult.SessionReady)
                assertArrayEquals(server.lastSrpSharedSecret, (result as PairSetupResult.SessionReady).sharedSecret)
            }
            assertNull(server.pairedClientId)
            val m1Tlv = Tlv8.decode(server.requests.first { it.path == "/pair-setup" }.body)
            assertFalse(m1Tlv.containsKey(Tlv8.FLAGS))
        }
    }

    @Test
    fun hkp4IsRetriedWithHkp3On470() {
        FakePairingServer(requireHkp3OnPairSetup = true).use { server ->
            rawIo(server).use { io ->
                val pairing = HapPairing(io, "PocoCast")
                assertTrue(pairing.beginPairSetup(transient = true))
                val setupCalls = server.requests.filter { it.path == "/pair-setup" }
                assertEquals(2, setupCalls.size)
                assertEquals("4", setupCalls[0].headers["x-apple-hkp"])
                assertEquals("3", setupCalls[1].headers["x-apple-hkp"])
                val result = pairing.completePairSetup(
                    HapPairing.TRANSIENT_PIN, clientId, clientSeed, transient = true
                )
                assertTrue("retry flow failed: $result", result is PairSetupResult.SessionReady)
            }
        }
    }

    @Test
    fun tvos27M5RejectionIsReportedWithErrorCode() {
        FakePairingServer(rejectM6WithUnknown = true).use { server ->
            rawIo(server).use { io ->
                val pairing = HapPairing(io, "PocoCast")
                assertTrue(pairing.beginPairSetup())
                val result = pairing.completePairSetup("1111", clientId, clientSeed)
                assertTrue(result is PairSetupResult.Failed)
                assertEquals(0x01, (result as PairSetupResult.Failed).errorCode)
            }
        }
    }

    @Test
    fun rejectsPairSetupWithCorruptAccessorySignature() {
        FakePairingServer(corruptPairSetupSignature = true).use { server ->
            rawIo(server).use { io ->
                val pairing = HapPairing(io, "PocoCast")
                assertTrue(pairing.beginPairSetup())
                val result = pairing.completePairSetup("1111", clientId, clientSeed)
                assertTrue(result is PairSetupResult.Failed)
                assertTrue((result as PairSetupResult.Failed).message.contains("signature", ignoreCase = true))
            }
        }
    }

    @Test
    fun pairVerifyRejectsCorruptAccessorySignature() {
        FakePairingServer(corruptVerifySignature = true).use { server ->
            val credentials = pairFull(server)
            val shared = rawIo(server).use { io -> HapPairing(io).pairVerify(credentials) }
            assertNull(shared)
            assertFalse(server.verifySucceeded)
        }
    }

    @Test
    fun pairVerifyRejectsWrongStoredAccessoryKey() {
        FakePairingServer().use { server ->
            val credentials = pairFull(server)
            val wrongKey = credentials.accessoryLtpk.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
            val shared = rawIo(server).use { io ->
                HapPairing(io).pairVerify(credentials.copy(accessoryLtpk = wrongKey))
            }
            assertNull(shared)
            assertFalse(server.verifySucceeded)
        }
    }

    @Test
    fun pairVerifyRejectsUnknownClientIdentity() {
        FakePairingServer().use { server ->
            val credentials = pairFull(server)
            val otherSeed = ByteArray(32) { 0x77 }
            val intruder = credentials.copy(
                clientId = "Intruder",
                clientLtsk = otherSeed,
                clientLtpk = HapCrypto.ed25519Public(otherSeed)
            )
            val shared = rawIo(server).use { io -> HapPairing(io).pairVerify(intruder) }
            assertNull(shared)
            assertFalse(server.verifySucceeded)
        }
    }

    @Test
    fun pairVerifyRejectsAccessoryIdMismatchWhenStored() {
        FakePairingServer().use { server ->
            val credentials = pairFull(server)
            val shared = rawIo(server).use { io ->
                HapPairing(io).pairVerify(credentials.copy(accessoryId = "SOME-OTHER-APPLE-TV"))
            }
            // The client rejects the identifier before sending M3.
            assertNull(shared)
            assertFalse(server.verifySucceeded)
        }
    }

    @Test
    fun pairPinStartReturnsMinusOneWhenUnreachable() {
        // A live server socket that accepts but never answers: the request times out.
        java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { idle ->
            val accepting = Thread {
                runCatching { idle.accept().use { Thread.sleep(1500) } }
            }.apply { isDaemon = true; start() }
            RawPairingIo("127.0.0.1", idle.localPort, timeoutMs = 300).use { connected ->
                assertEquals(-1, HapPairing(connected).pairPinStart())
            }
            runCatching { accepting.interrupt() }
        }
    }

    @Test
    fun beginBeforePairPinStartStillWorksOnFakeDevice() {
        FakePairingServer().use { server ->
            rawIo(server).use { io ->
                val pairing = HapPairing(io)
                // M1/M2 alone is enough for receivers that show the PIN on demand.
                assertTrue(pairing.beginPairSetup())
                val result = pairing.completePairSetup("1111", clientId, clientSeed, oneTime = true)
                assertTrue(result is PairSetupResult.SessionReady)
            }
        }
    }

    private fun rawIo(server: FakePairingServer): RawPairingIo =
        RawPairingIo("127.0.0.1", server.port)

    private fun pairFull(server: FakePairingServer): PairingCredentials {
        return rawIo(server).use { io ->
            val pairing = HapPairing(io, "PocoCast")
            assertTrue(pairing.pairPinStart() in 200..299)
            assertTrue(pairing.beginPairSetup())
            val result = pairing.completePairSetup("1111", clientId, clientSeed)
            assertTrue("pair-setup failed: $result", result is PairSetupResult.Paired)
            (result as PairSetupResult.Paired).credentials
        }
    }
}
