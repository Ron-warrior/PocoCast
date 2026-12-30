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

import com.pococast.airplay.crypto.HapCrypto
import com.pococast.airplay.fake.FakeAirplayDevice
import com.pococast.airplay.pairing.HapPairing
import com.pococast.airplay.pairing.PairSetupResult
import com.pococast.airplay.pairing.PairingCredentials
import com.pococast.airplay.transport.AirplayConnection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class AirplaySessionTest {

    @Test
    fun pairVerifyConnectAndPlayQueue() {
        FakeAirplayDevice().use { device ->
            val credentials = pair(device)
            assertTrue(device.clientNames.isNotEmpty())
            assertTrue(device.clientNames.all { it == "PocoCast" })

            val events = CopyOnWriteArrayList<Pair<String, ByteArray>>()
            val lost = AtomicInteger(0)
            val session = AirplaySession(
                host = "127.0.0.1",
                port = device.port,
                clientName = "PocoCast",
                feedbackIntervalMs = 40,
                postPlayRateRepeatMs = 0
            )
            session.onEvent = { first, body -> events.add(first to body.copyOf()) }
            session.onConnectionLost = { lost.incrementAndGet() }

            try {
                assertTrue("session should connect: ${session.lastError}", session.connect(credentials))
                assertTrue(session.isConnected)
                assertTrue(device.requests.any { it.startsWith("SETUP rtsp://") })
                assertTrue(device.pairVerifySucceeded)

                // Timing server was announced and answers a 32-byte request.
                assertTrue(device.timingPort > 0)
                assertEquals(device.timingPort, session.timingPort)
                val timingReply = device.probeTiming()
                assertNotNull("timing server should reply", timingReply)
                assertEquals(32, timingReply!!.size)
                assertEquals(0xD3, timingReply[1].toInt() and 0xFF)
                assertTrue(
                    "reftime must echo the client's transmit timestamp",
                    timingReply.copyOfRange(8, 16).any { it != 0.toByte() }
                )

                // Play-queue flow: SETUP #2 and four /command requests.
                val url = "http://192.168.1.50:8080/video.mp4"
                assertTrue("play should succeed: ${session.lastError}", session.play(url, 0.0))
                assertTrue(session.isPlayQueueActive)
                assertNull("tvOS 26 play-queue path has no playback-info", session.playbackInfo())

                val commands = device.commands.toList()
                assertEquals(
                    listOf("insertPlayQueueItem", "setProperty", "setProperty", "setRate"),
                    commands.map { it["type"] }
                )
                val item = commands[0]["item"] as Map<*, *>
                assertEquals("file", item["mediaType"])
                assertEquals(url, item["Content-Location"])
                assertEquals(0.0, (item["Start-Position-Seconds"] as Number).toDouble(), 1e-9)
                val uuid = item["uuid"] as String
                assertTrue(uuid.isNotEmpty())

                assertEquals("isInterestedInDateRange", commands[1]["property"])
                assertEquals(true, commands[1]["value"])
                assertEquals(uuid, (commands[1]["item"] as Map<*, *>)["uuid"])

                assertEquals("actionAtItemEnd", commands[2]["property"])
                assertEquals(1, (commands[2]["value"] as Number).toInt())

                assertEquals(1.0, (commands[3]["rate"] as Number).toDouble(), 1e-9)

                // Event channel: receiver pushes a request, phone answers 200.
                val eventBody = byteArrayOf(0x0A, 0x0B, 0x0C)
                val eventResponse = device.pushEvent("POST /command RTSP/1.0", eventBody)
                assertNotNull("event channel should answer", eventResponse)
                assertEquals(200, eventResponse!!.statusCode)
                assertEquals("100", eventResponse.header("cseq"))
                assertEquals("0", eventResponse.header("audio-latency"))
                assertTrue(
                    "onEvent should receive the pushed body",
                    waitUntil(2_000) { events.size == 1 }
                )
                assertEquals("POST /command RTSP/1.0", events[0].first)
                assertArrayEquals(eventBody, events[0].second)

                // Feedback keepalive runs every 40 ms in this test.
                assertTrue(
                    "feedback keepalive should reach the receiver",
                    waitUntil(2_000) { device.feedbackCount >= 2 }
                )
                assertTrue(session.feedbackCount >= 1)
                assertEquals(0, lost.get())

                assertTrue("stop should succeed", session.stop())
                assertTrue(device.requests.contains("POST /stop"))
            } finally {
                session.close()
            }
            assertFalse(session.isConnected)
        }
    }

    @Test
    fun playQueueCommandFailureFallsBackToLegacy() {
        FakeAirplayDevice(failPlayQueueCommand = true).use { device ->
            val credentials = pair(device)
            val session = AirplaySession(
                host = "127.0.0.1",
                port = device.port,
                feedbackIntervalMs = 5_000,
                postPlayRateRepeatMs = 0
            )
            try {
                assertTrue(session.connect(credentials))
                val url = "http://127.0.0.1:9999/movie.mp4"
                assertTrue("legacy fallback should succeed: ${session.lastError}", session.play(url, 12.5))
                assertFalse(session.isPlayQueueActive)

                // The first play-queue command was tried and refused.
                assertTrue(device.commands.isNotEmpty())
                assertEquals("insertPlayQueueItem", device.commands[0]["type"])

                assertEquals(url, device.playUrl)
                val playBody = device.lastPlayBody
                assertNotNull(playBody)
                assertEquals(url, playBody!!["Content-Location"])
                assertEquals(12.5, (playBody["Start-Position-Seconds"] as Number).toDouble(), 1e-9)
                assertTrue(device.requests.contains("POST /play"))

                val properties = device.setPropertyBodies.toList()
                val dateRange = properties.firstOrNull { it.first.contains("isInterestedInDateRange") }
                assertNotNull("isInterestedInDateRange should be set", dateRange)
                assertEquals(true, dateRange!!.second["value"])
                val itemEnd = properties.firstOrNull { it.first.contains("actionAtItemEnd") }
                assertNotNull("actionAtItemEnd should be set", itemEnd)
                assertEquals(0, (itemEnd!!.second["value"] as Number).toInt())

                assertTrue(device.rateQueries.contains("/rate?value=1.000000"))

                val info = session.playbackInfo()
                assertNotNull("legacy playback-info should decode", info)
                assertEquals(12.5, info!!.first, 1e-9)
                assertEquals(100.0, info.second, 1e-9)

                assertTrue(session.rate(0))
                assertTrue(device.rateQueries.contains("/rate?value=0.000000"))

                assertTrue(session.scrub(33.5))
                assertTrue(device.requests.contains("POST /scrub?position=33.5"))
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun playQueueSetupFailureFallsBackToLegacy() {
        FakeAirplayDevice(failPlayQueueSetup = true).use { device ->
            val credentials = pair(device)
            val session = AirplaySession(
                host = "127.0.0.1",
                port = device.port,
                feedbackIntervalMs = 5_000,
                postPlayRateRepeatMs = 0
            )
            try {
                assertTrue(session.connect(credentials))
                val url = "http://192.168.1.60/clip.mp4"
                assertTrue("legacy fallback should succeed: ${session.lastError}", session.play(url, 0.0))
                assertFalse(session.isPlayQueueActive)
                assertTrue("no /command request should be sent after a failed SETUP #2", device.commands.isEmpty())
                assertEquals(url, device.playUrl)
                assertTrue(device.requests.contains("POST /play"))
                assertTrue(device.rateQueries.contains("/rate?value=1.000000"))
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun wrongCredentialsFailPairVerify() {
        FakeAirplayDevice().use { device ->
            val credentials = pair(device)
            val badSeed = ByteArray(32) { 0x5A }
            val bad = PairingCredentials(
                clientId = credentials.clientId,
                clientLtsk = badSeed,
                clientLtpk = HapCrypto.ed25519Public(badSeed),
                accessoryId = credentials.accessoryId,
                accessoryLtpk = credentials.accessoryLtpk
            )
            val session = AirplaySession(
                host = "127.0.0.1",
                port = device.port,
                feedbackIntervalMs = 5_000,
                postPlayRateRepeatMs = 0
            )
            try {
                assertFalse(session.connect(bad))
                assertFalse(session.isConnected)
                assertTrue(session.lastError.isNotEmpty())
                assertFalse(device.pairVerifySucceeded)
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun pairVerifyWorksWithStoredLtpkAndNoAccessoryId() {
        FakeAirplayDevice().use { device ->
            val credentials = pair(device).copy(accessoryId = "")
            val session = AirplaySession(
                host = "127.0.0.1",
                port = device.port,
                feedbackIntervalMs = 5_000,
                postPlayRateRepeatMs = 0
            )
            try {
                assertTrue("verify with stored LTPK only: ${session.lastError}", session.connect(credentials))
                assertTrue(session.isConnected)
                assertTrue(device.pairVerifySucceeded)
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun transientPairSetupUpgradesSameConnection() {
        FakeAirplayDevice().use { device ->
            val conn = AirplayConnection.connect("127.0.0.1", device.port)
            val pairing = HapPairing(conn, "PocoCast")
            assertTrue(pairing.beginPairSetup(transient = true))
            val result = pairing.completePairSetup(
                pin = "3939",
                clientId = "PocoCast-Android",
                clientLtsk = seed(),
                transient = true
            )
            assertTrue("expected SessionReady but was $result", result is PairSetupResult.SessionReady)
            val shared = (result as PairSetupResult.SessionReady).sharedSecret

            val session = AirplaySession(
                host = "127.0.0.1",
                port = device.port,
                feedbackIntervalMs = 5_000,
                postPlayRateRepeatMs = 0
            )
            try {
                assertTrue("connectPaired should succeed: ${session.lastError}", session.connectPaired(conn, shared))
                assertTrue(session.isConnected)
                assertFalse("transient pairing does not run pair-verify", device.pairVerifySucceeded)
                assertFalse(device.requests.any { it.startsWith("POST /pair-verify") })
                assertTrue(session.play("http://192.168.1.70/transient.mp4", 0.0))
                assertTrue(session.isPlayQueueActive)
                assertEquals(4, device.commands.size)
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun oneTimePairSetupUpgradesSameConnection() {
        FakeAirplayDevice().use { device ->
            device.oneTimePairing = true
            val conn = AirplayConnection.connect("127.0.0.1", device.port)
            val pairing = HapPairing(conn, "PocoCast")
            assertEquals(200, pairing.pairPinStart())
            assertTrue(pairing.beginPairSetup())
            val result = pairing.completePairSetup(
                pin = device.pin.toString(),
                clientId = "PocoCast-Android",
                clientLtsk = seed(),
                oneTime = true
            )
            assertTrue("expected SessionReady but was $result", result is PairSetupResult.SessionReady)
            val shared = (result as PairSetupResult.SessionReady).sharedSecret
            assertNull("one-time pairing never sends M5 identity", device.pairedClientId)

            val session = AirplaySession(
                host = "127.0.0.1",
                port = device.port,
                feedbackIntervalMs = 5_000,
                postPlayRateRepeatMs = 0
            )
            try {
                assertTrue("connectPaired should succeed: ${session.lastError}", session.connectPaired(conn, shared))
                assertTrue(session.isConnected)
                assertFalse(device.requests.any { it.startsWith("POST /pair-verify") })
                assertTrue(session.play("http://192.168.1.71/onetime.mp4", 0.0))
                assertTrue(session.isPlayQueueActive)
                assertEquals(4, device.commands.size)
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun feedbackFailureReportsConnectionLostOnce() {
        FakeAirplayDevice().use { device ->
            val credentials = pair(device)
            val lost = AtomicInteger(0)
            val session = AirplaySession(
                host = "127.0.0.1",
                port = device.port,
                feedbackIntervalMs = 30,
                postPlayRateRepeatMs = 0
            )
            session.onConnectionLost = { lost.incrementAndGet() }
            try {
                assertTrue(session.connect(credentials))
                assertTrue(
                    "first feedback should arrive",
                    waitUntil(2_000) { device.feedbackCount >= 1 }
                )
                device.dropControlConnections()
                assertTrue(
                    "two failed feedback rounds should report connection lost",
                    waitUntil(3_000) { lost.get() == 1 }
                )
                assertEquals(1, lost.get())
            } finally {
                session.close()
            }
        }
    }

    private fun seed(): ByteArray = ByteArray(32) { ((it * 7 + 3) and 0xFF).toByte() }

    private fun pair(device: FakeAirplayDevice): PairingCredentials {
        val conn = AirplayConnection.connect("127.0.0.1", device.port)
        try {
            val pairing = HapPairing(conn, "PocoCast")
            assertEquals(200, pairing.pairPinStart())
            assertTrue(pairing.beginPairSetup())
            val result = pairing.completePairSetup(
                pin = device.pin.toString(),
                clientId = "PocoCast-Android",
                clientLtsk = seed()
            )
            assertTrue("expected Paired but was $result", result is PairSetupResult.Paired)
            return (result as PairSetupResult.Paired).credentials
        } finally {
            conn.close()
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                return condition()
            }
        }
        return condition()
    }
}
