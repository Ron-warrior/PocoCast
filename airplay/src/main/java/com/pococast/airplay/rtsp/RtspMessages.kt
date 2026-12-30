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
import java.util.UUID

/**
 * Request bodies and command shapes for URL video playback on an Apple TV.
 *
 * tvOS 26 and newer expect the play-queue flow: a first SETUP creates the
 * session and publishes the event port, RECORD arms it, a second SETUP asks
 * for a remote-control stream (type 130), and four `/command` requests insert
 * the URL and start playback. Older receivers accept the legacy `/play`,
 * `/setProperty` and `/rate` requests; [com.pococast.airplay.session.AirplaySession]
 * falls back to those when the play-queue flow is refused.
 *
 * Field names and values follow what pyatv sends (MIT) and what was observed
 * against Apple TV on tvOS 26/27.
 */
object RtspMessages {

    const val USER_AGENT_COMMAND = "AirPlay/870.14.1"
    const val USER_AGENT_LEGACY = "AirPlay/550.10"
    const val BPLIST_CONTENT_TYPE = "application/x-apple-binary-plist"

    /** `clientTypeUUID` of the remote-control stream used by play-queue commands. */
    const val REMOTE_CONTROL_CLIENT_TYPE = "A6B27562-B43A-4F2D-B75F-82391E250194"

    /**
     * Body of the first RTSP SETUP: identifies the sender, announces the NTP
     * timing server port and carries the correlation UUID tvOS 26 requires.
     * Older receivers ignore `sessionCorrelationUUID`.
     */
    fun sessionSetupBody(
        deviceId: String,
        sessionUuid: String,
        correlationUuid: String,
        timingPort: Int,
        name: String = "PocoCast"
    ): Map<String, Any?> = linkedMapOf(
        "deviceID" to deviceId,
        "macAddress" to deviceId,
        "sessionUUID" to sessionUuid,
        "sessionCorrelationUUID" to correlationUuid,
        "isMultiSelectAirPlay" to true,
        "timingProtocol" to "NTP",
        "timingPort" to timingPort,
        "name" to name,
        "model" to "iPhone14,3",
        "osName" to "iPhone OS",
        "osVersion" to "16.5",
        "osBuildVersion" to "20F66",
        "sourceVersion" to "690.7.1",
        "senderSupportsRelay" to true,
        "statsCollectionEnabled" to false,
        "groupContainsGroupLeader" to false
    )

    /**
     * Body of the second SETUP, which asks the receiver for a type 130
     * remote-control stream. Its `streams[0].streamID` is echoed in the
     * `X-Apple-StreamID` header of every `/command` request.
     */
    fun remoteControlStreamSetupBody(
        deviceId: String,
        clientUuid: String = UUID.randomUUID().toString().uppercase()
    ): Map<String, Any?> = linkedMapOf(
        "streams" to listOf(
            linkedMapOf(
                "clientUUID" to clientUuid,
                "clientTypeUUID" to REMOTE_CONTROL_CLIENT_TYPE,
                "channelID" to "$deviceId-RCS-1",
                "controlType" to 1,
                "type" to 130
            )
        )
    )

    /** The four play-queue commands, in the order the receiver expects them. */
    fun playQueueCommands(
        url: String,
        startPositionSeconds: Double,
        itemUuid: String
    ): List<Map<String, Any?>> = listOf(
        linkedMapOf(
            "type" to "insertPlayQueueItem",
            "item" to linkedMapOf(
                "uuid" to itemUuid,
                "mediaType" to "file",
                "Content-Location" to url,
                "Start-Position-Seconds" to startPositionSeconds
            )
        ),
        linkedMapOf(
            "type" to "setProperty",
            "value" to true,
            "property" to "isInterestedInDateRange",
            "item" to linkedMapOf("uuid" to itemUuid)
        ),
        linkedMapOf(
            "type" to "setProperty",
            "value" to 1,
            "property" to "actionAtItemEnd"
        ),
        linkedMapOf(
            "type" to "setRate",
            "rate" to 1.0
        )
    )

    /**
     * Wraps one command in the double binary-plist envelope used by
     * `POST /command`: the outer plist has `params.data` holding the bytes of
     * the inner command plist.
     */
    fun commandEnvelope(command: Map<String, Any?>): ByteArray {
        val inner = BinaryPlist.encode(command)
        return BinaryPlist.encode(
            linkedMapOf<String, Any?>(
                "params" to linkedMapOf<String, Any?>("data" to inner)
            )
        )
    }

    /** Body of the legacy `POST /play` request. */
    fun legacyPlayBody(
        url: String,
        startPositionSeconds: Double = 0.0,
        itemUuid: String = UUID.randomUUID().toString()
    ): Map<String, Any?> = linkedMapOf(
        "Content-Location" to url,
        "Start-Position-Seconds" to startPositionSeconds,
        "SenderMACAddress" to "AA:BB:CC:DD:EE:FF",
        "model" to "iPhone14,3",
        "osBuildVersion" to "20F66",
        "clientBundleID" to "com.pococast",
        "clientProcName" to "PocoCast",
        "mediaType" to "file",
        "streamType" to 1,
        "rate" to 1.0,
        "uuid" to itemUuid,
        "volume" to 1.0,
        "mightSupportStorePastisKeyRequests" to true,
        "authMs" to 0,
        "bonjourMs" to 0,
        "connectMs" to 0,
        "infoMs" to 0,
        "postAuthMs" to 0,
        "secureConnectionMs" to 0,
        "playbackRestrictions" to 0,
        "referenceRestrictions" to 3
    )

    /** Extracts `eventPort` from the first SETUP response; zero when absent or unreadable. */
    fun parseEventPort(responseBody: ByteArray): Int {
        val map = decodeDict(responseBody) ?: return 0
        return (map["eventPort"] as? Number)?.toInt() ?: 0
    }

    /** Extracts `streams[0].streamID` from the second SETUP response, or null. */
    fun parseFirstStreamId(responseBody: ByteArray): Int? {
        val map = decodeDict(responseBody) ?: return null
        val streams = map["streams"] as? List<*> ?: return null
        val first = streams.firstOrNull() as? Map<*, *> ?: return null
        return (first["streamID"] as? Number)?.toInt()
    }

    private fun decodeDict(body: ByteArray): Map<*, *>? = runCatching {
        BinaryPlist.decode(body) as? Map<*, *>
    }.getOrNull()
}
