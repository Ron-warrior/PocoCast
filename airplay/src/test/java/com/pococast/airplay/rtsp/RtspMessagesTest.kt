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

package com.pococast.airplay.rtsp

import com.pococast.airplay.plist.BinaryPlist
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtspMessagesTest {

    private fun number(value: Any?): Number = value as Number

    @Test
    fun constantsMatchObservedProtocol() {
        assertEquals("AirPlay/870.14.1", RtspMessages.USER_AGENT_COMMAND)
        assertEquals("AirPlay/550.10", RtspMessages.USER_AGENT_LEGACY)
        assertEquals("application/x-apple-binary-plist", RtspMessages.BPLIST_CONTENT_TYPE)
        assertEquals("A6B27562-B43A-4F2D-B75F-82391E250194", RtspMessages.REMOTE_CONTROL_CLIENT_TYPE)
    }

    @Test
    fun sessionSetupBodyHasExpectedFields() {
        val body = RtspMessages.sessionSetupBody(
            deviceId = "AA:BB:CC:DD:EE:FF",
            sessionUuid = "SESSION-UUID",
            correlationUuid = "CORRELATION-UUID",
            timingPort = 54321
        )
        assertEquals("AA:BB:CC:DD:EE:FF", body["deviceID"])
        assertEquals("AA:BB:CC:DD:EE:FF", body["macAddress"])
        assertEquals("SESSION-UUID", body["sessionUUID"])
        assertEquals("CORRELATION-UUID", body["sessionCorrelationUUID"])
        assertEquals(true, body["isMultiSelectAirPlay"])
        assertEquals("NTP", body["timingProtocol"])
        assertEquals(54321, body["timingPort"])
        assertEquals("PocoCast", body["name"])
        assertEquals("iPhone14,3", body["model"])
        assertEquals("iPhone OS", body["osName"])
        assertEquals("16.5", body["osVersion"])
        assertEquals("20F66", body["osBuildVersion"])
        assertEquals("690.7.1", body["sourceVersion"])
        assertEquals(true, body["senderSupportsRelay"])
        assertEquals(false, body["statsCollectionEnabled"])
        assertEquals(false, body["groupContainsGroupLeader"])

        val decoded = BinaryPlist.decode(BinaryPlist.encode(body)) as Map<*, *>
        assertEquals("AA:BB:CC:DD:EE:FF", decoded["deviceID"])
        assertEquals(54321, number(decoded["timingPort"]).toInt())
        assertEquals("NTP", decoded["timingProtocol"])
        assertEquals(true, decoded["isMultiSelectAirPlay"])
        assertEquals("Custom Name", RtspMessages.sessionSetupBody("d", "s", "c", 1, "Custom Name")["name"])
    }

    @Test
    fun remoteControlStreamSetupBodyAsksForType130Stream() {
        val body = RtspMessages.remoteControlStreamSetupBody(
            "AA:BB:CC:DD:EE:FF",
            clientUuid = "11111111-2222-3333-4444-555555555555"
        )
        val streams = body["streams"] as List<*>
        assertEquals(1, streams.size)
        val stream = streams[0] as Map<*, *>
        assertEquals("11111111-2222-3333-4444-555555555555", stream["clientUUID"])
        assertEquals(RtspMessages.REMOTE_CONTROL_CLIENT_TYPE, stream["clientTypeUUID"])
        assertEquals("AA:BB:CC:DD:EE:FF-RCS-1", stream["channelID"])
        assertEquals(1, stream["controlType"])
        assertEquals(130, stream["type"])

        val decoded = BinaryPlist.decode(BinaryPlist.encode(body)) as Map<*, *>
        val decodedStream = (decoded["streams"] as List<*>)[0] as Map<*, *>
        assertEquals(130, number(decodedStream["type"]).toInt())
        assertEquals(1, number(decodedStream["controlType"]).toInt())
        assertEquals("AA:BB:CC:DD:EE:FF-RCS-1", decodedStream["channelID"])

        val generated = RtspMessages.remoteControlStreamSetupBody("dev")
        val uuid = ((generated["streams"] as List<*>)[0] as Map<*, *>)["clientUUID"] as String
        assertTrue(uuid.isNotBlank())
    }

    @Test
    fun playQueueCommandsHaveTheFourStepsInOrder() {
        val commands = RtspMessages.playQueueCommands(
            "http://192.168.1.50:8080/media/abc.mp4",
            12.5,
            "ITEM-UUID"
        )
        assertEquals(4, commands.size)
        assertEquals("insertPlayQueueItem", commands[0]["type"])
        val item = commands[0]["item"] as Map<*, *>
        assertEquals("ITEM-UUID", item["uuid"])
        assertEquals("file", item["mediaType"])
        assertEquals("http://192.168.1.50:8080/media/abc.mp4", item["Content-Location"])
        assertEquals(12.5, item["Start-Position-Seconds"])

        assertEquals("setProperty", commands[1]["type"])
        assertEquals(true, commands[1]["value"])
        assertEquals("isInterestedInDateRange", commands[1]["property"])
        assertEquals("ITEM-UUID", (commands[1]["item"] as Map<*, *>)["uuid"])

        assertEquals("setProperty", commands[2]["type"])
        assertEquals(1, commands[2]["value"])
        assertEquals("actionAtItemEnd", commands[2]["property"])

        assertEquals("setRate", commands[3]["type"])
        assertEquals(1.0, commands[3]["rate"])

        val decoded = BinaryPlist.decode(BinaryPlist.encode(commands)) as List<*>
        assertEquals(4, decoded.size)
        val decodedFirst = decoded[0] as Map<*, *>
        assertEquals("insertPlayQueueItem", decodedFirst["type"])
        assertEquals(
            "http://192.168.1.50:8080/media/abc.mp4",
            (decodedFirst["item"] as Map<*, *>)["Content-Location"]
        )
    }

    @Test
    fun commandEnvelopeWrapsInnerPlistInParamsData() {
        val command = RtspMessages.playQueueCommands("http://tv.local/v.mp4", 0.0, "U1")[0]
        val envelope = RtspMessages.commandEnvelope(command)
        val outer = BinaryPlist.decode(envelope) as Map<*, *>
        val params = outer["params"] as Map<*, *>
        val data = params["data"] as ByteArray
        val inner = BinaryPlist.decode(data) as Map<*, *>
        assertEquals("insertPlayQueueItem", inner["type"])
        assertEquals("http://tv.local/v.mp4", (inner["item"] as Map<*, *>)["Content-Location"])
        assertEquals("U1", (inner["item"] as Map<*, *>)["uuid"])
    }

    @Test
    fun legacyPlayBodyCarriesPyatvFieldSet() {
        val body = RtspMessages.legacyPlayBody(
            "http://192.168.1.50:8080/media/abc.mp4",
            3.25,
            "LEGACY-UUID"
        )
        assertEquals("http://192.168.1.50:8080/media/abc.mp4", body["Content-Location"])
        assertEquals(3.25, body["Start-Position-Seconds"])
        assertEquals("AA:BB:CC:DD:EE:FF", body["SenderMACAddress"])
        assertEquals("iPhone14,3", body["model"])
        assertEquals("20F66", body["osBuildVersion"])
        assertEquals("com.pococast", body["clientBundleID"])
        assertEquals("PocoCast", body["clientProcName"])
        assertEquals("file", body["mediaType"])
        assertEquals(1, body["streamType"])
        assertEquals(1.0, body["rate"])
        assertEquals("LEGACY-UUID", body["uuid"])
        assertEquals(1.0, body["volume"])
        assertEquals(true, body["mightSupportStorePastisKeyRequests"])
        assertEquals(0, body["authMs"])
        assertEquals(0, body["playbackRestrictions"])
        assertEquals(3, body["referenceRestrictions"])

        val decoded = BinaryPlist.decode(BinaryPlist.encode(body)) as Map<*, *>
        assertEquals("LEGACY-UUID", decoded["uuid"])
        assertEquals("http://192.168.1.50:8080/media/abc.mp4", decoded["Content-Location"])
        assertArrayEquals(ByteArray(0), ByteArray(0))
    }

    @Test
    fun parsesEventPortFromSetupResponse() {
        val body = BinaryPlist.encode(linkedMapOf("eventPort" to 6001, "other" to "x"))
        assertEquals(6001, RtspMessages.parseEventPort(body))
        assertEquals(0, RtspMessages.parseEventPort(BinaryPlist.encode(emptyMap<String, Any?>())))
        assertEquals(0, RtspMessages.parseEventPort(ByteArray(0)))
        assertEquals(0, RtspMessages.parseEventPort("not a plist".toByteArray()))
    }

    @Test
    fun parsesFirstStreamIdFromSecondSetupResponse() {
        val body = BinaryPlist.encode(
            linkedMapOf(
                "streams" to listOf(
                    linkedMapOf("streamID" to 42, "dataPort" to 7000),
                    linkedMapOf("streamID" to 43)
                )
            )
        )
        assertEquals(42, RtspMessages.parseFirstStreamId(body))
        assertNull(RtspMessages.parseFirstStreamId(BinaryPlist.encode(emptyMap<String, Any?>())))
        assertNull(
            RtspMessages.parseFirstStreamId(
                BinaryPlist.encode(linkedMapOf("streams" to emptyList<Any?>()))
            )
        )
        assertNull(RtspMessages.parseFirstStreamId("garbage".toByteArray()))
        assertNotNull(RtspMessages.parseFirstStreamId(BinaryPlist.encode(linkedMapOf("streams" to listOf(linkedMapOf("streamID" to 0))))))
    }
}
