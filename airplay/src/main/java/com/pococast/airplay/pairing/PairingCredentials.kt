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

/**
 * Long-term identity exchanged by HAP pair-setup (M5/M6) and checked by
 * pair-verify.
 *
 * [clientLtsk] is the 32-byte Ed25519 seed we keep on the phone. [clientLtpk]
 * is derived from it and was handed to the receiver during pair-setup.
 * [accessoryLtpk] is the receiver's Ed25519 public key; pair-verify uses it to
 * check that the receiver is the same device we paired with. [accessoryId] may
 * be empty when a caller only persisted the LTPK (older PocoCast versions did
 * not store the receiver identifier); in that case the identifier presented by
 * the receiver is accepted as long as its signature checks out under
 * [accessoryLtpk].
 */
data class PairingCredentials(
    val clientId: String,
    val clientLtsk: ByteArray,
    val clientLtpk: ByteArray,
    val accessoryId: String = "",
    val accessoryLtpk: ByteArray = ByteArray(0)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PairingCredentials) return false
        return clientId == other.clientId &&
            clientLtsk.contentEquals(other.clientLtsk) &&
            clientLtpk.contentEquals(other.clientLtpk) &&
            accessoryId == other.accessoryId &&
            accessoryLtpk.contentEquals(other.accessoryLtpk)
    }

    override fun hashCode(): Int {
        var result = clientId.hashCode()
        result = 31 * result + clientLtsk.contentHashCode()
        result = 31 * result + clientLtpk.contentHashCode()
        result = 31 * result + accessoryId.hashCode()
        result = 31 * result + accessoryLtpk.contentHashCode()
        return result
    }
}

/**
 * Small HTTP surface used by [HapPairing]. `AirplayConnection` keeps one TCP
 * connection alive for the whole sequence, because the receiver binds pairing
 * state to that connection.
 */
interface PairingIo {
    fun post(path: String, body: ByteArray, headers: Map<String, String> = emptyMap()): com.pococast.airplay.transport.HttpResponse
    fun close()
}
