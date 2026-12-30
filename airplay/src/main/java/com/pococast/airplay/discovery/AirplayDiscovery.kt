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

package com.pococast.airplay.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.pococast.airplay.AirplayDevice
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Receives `_airplay._tcp` discovery updates. */
interface AirplayDiscoveryListener {
    fun onDeviceFound(device: AirplayDevice)
    fun onDeviceLost(device: AirplayDevice)
    fun onDiscoveryFailed(reason: String)
}

/**
 * Finds AirPlay receivers on the local network with Android's [NsdManager].
 *
 * `NsdManager.resolveService` allows only one resolve at a time; starting two
 * at once fails with `FAILURE_ALREADY_ACTIVE` and can make devices disappear
 * when a second TV shows up. Service-found events are therefore queued and a
 * single worker resolves them one by one, with a short retry when a resolve
 * fails.
 */
class AirplayDiscovery(context: Context) {

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile private var activeListener: NsdManager.DiscoveryListener? = null
    @Volatile private var userListener: AirplayDiscoveryListener? = null
    @Volatile private var restartWhenStopped = false

    private val resolveQueue = LinkedBlockingQueue<NsdServiceInfo>()
    private val queuedNames = ConcurrentHashMap.newKeySet<String>()
    private val resolvedByName = ConcurrentHashMap<String, AirplayDevice>()
    private val generation = AtomicInteger(0)
    @Volatile private var worker: Thread? = null

    /**
     * Starts discovery, or restarts it when already running. The restart waits
     * for `onDiscoveryStopped` before calling `discoverServices` again, because
     * calling discover while a stop is still pending loses devices on some
     * Android builds.
     */
    fun start(listener: AirplayDiscoveryListener) {
        userListener = listener
        acquireMulticastLock()
        val current = activeListener
        if (current != null) {
            restartWhenStopped = true
            runCatching { nsdManager.stopServiceDiscovery(current) }
                .onFailure { activeListener = null; beginDiscovery() }
            return
        }
        beginDiscovery()
    }

    fun stop() {
        restartWhenStopped = false
        activeListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        activeListener = null
        stopWorker()
        resolvedByName.clear()
        releaseMulticastLock()
    }

    private fun beginDiscovery() {
        startWorker()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                if (activeListener === this) activeListener = null
                restartWhenStopped = false
                userListener?.onDiscoveryFailed("could not start discovery (code $errorCode)")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "stop discovery failed: $errorCode")
            }

            override fun onDiscoveryStarted(serviceType: String) {
                Log.i(TAG, "looking for $serviceType")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                if (activeListener === this) activeListener = null
                if (restartWhenStopped) {
                    restartWhenStopped = false
                    beginDiscovery()
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (queuedNames.add(serviceInfo.serviceName)) resolveQueue.offer(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                queuedNames.remove(serviceInfo.serviceName)
                val known = resolvedByName.remove(serviceInfo.serviceName)
                val lost = known ?: AirplayDevice(
                    name = serviceInfo.serviceName,
                    host = "",
                    port = serviceInfo.port
                )
                userListener?.onDeviceLost(lost)
            }
        }
        activeListener = listener
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (error: Throwable) {
            activeListener = null
            userListener?.onDiscoveryFailed(error.message ?: "discovery could not start")
        }
    }

    private fun resolveOne(info: NsdServiceInfo, gen: Int) {
        var attempt = 0
        while (gen == generation.get() && attempt < RESOLVE_ATTEMPTS) {
            attempt++
            val done = CountDownLatch(1)
            var resolved = false
            try {
                nsdManager.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        Log.w(
                            TAG,
                            "resolve failed for ${serviceInfo.serviceName} (code $errorCode, try $attempt)"
                        )
                        done.countDown()
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        resolved = true
                        val device = toDevice(serviceInfo)
                        if (device != null) {
                            resolvedByName[serviceInfo.serviceName] = device
                            if (gen == generation.get()) userListener?.onDeviceFound(device)
                        }
                        done.countDown()
                    }
                })
            } catch (error: Throwable) {
                Log.w(TAG, "resolve threw: ${error.message}")
                done.countDown()
            }
            if (!done.await(RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "resolve timed out for ${info.serviceName}")
            }
            if (resolved) return
            if (gen == generation.get()) Thread.sleep(RESOLVE_RETRY_DELAY_MS)
        }
    }

    private fun toDevice(info: NsdServiceInfo): AirplayDevice? {
        val host = pickHost(info)?.hostAddress ?: return null
        val txt = AirplayTxt.parseTxtBytes(info.attributes)
        return AirplayDevice(
            name = info.serviceName,
            host = host,
            port = info.port,
            model = AirplayTxt.modelOf(txt),
            osVersion = AirplayTxt.osVersionOf(txt),
            deviceId = AirplayTxt.deviceIdOf(txt),
            featuresRaw = AirplayTxt.featuresOf(txt),
            txtRecords = txt
        )
    }

    /**
     * Prefers an IPv4 address, then a routable IPv6 address, and only then a
     * link-local IPv6 address — and a link-local address needs a scope id or
     * connecting to it fails with EINVAL.
     */
    private fun pickHost(info: NsdServiceInfo): InetAddress? {
        val candidates = ArrayList<InetAddress>()
        runCatching {
            val result = info.javaClass.getMethod("getHostAddresses").invoke(info)
            when (result) {
                is List<*> -> candidates.addAll(result.filterIsInstance<InetAddress>())
                is Array<*> -> candidates.addAll(result.filterIsInstance<InetAddress>())
                else -> Unit
            }
        }
        info.host?.let { if (candidates.none { existing -> existing == it }) candidates.add(it) }

        candidates.firstOrNull { it is Inet4Address }?.let { return it }
        candidates.firstOrNull { it is Inet6Address && !it.isLinkLocalAddress }?.let { return it }
        val fallback = candidates.firstOrNull() ?: return null
        if (fallback is Inet6Address && fallback.isLinkLocalAddress &&
            fallback.scopedInterface == null && fallback.scopeId == 0
        ) {
            attachScope(fallback)?.let { return it }
        }
        return fallback
    }

    /** Binds a link-local IPv6 address to an active interface so it has a scope. */
    private fun attachScope(address: Inet6Address): InetAddress? = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (nic in interfaces) {
            if (!nic.isUp || nic.isLoopback) continue
            val hasIpv6 = nic.inetAddresses.toList().any { it is Inet6Address }
            if (hasIpv6) return Inet6Address.getByAddress(null, address.address, nic)
        }
        null
    }.getOrNull()

    private fun startWorker() {
        val existing = worker
        if (existing != null && existing.isAlive) return
        val gen = generation.incrementAndGet()
        worker = Thread({
            try {
                while (gen == generation.get()) {
                    val info = resolveQueue.poll(1, TimeUnit.SECONDS) ?: continue
                    try {
                        resolveOne(info, gen)
                    } finally {
                        queuedNames.remove(info.serviceName)
                    }
                }
            } catch (_: InterruptedException) {
                // stop() interrupts the worker; leaving the loop is the point.
            }
        }, "pococast-airplay-resolve-$gen").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopWorker() {
        generation.incrementAndGet()
        worker?.interrupt()
        worker = null
        resolveQueue.clear()
        queuedNames.clear()
    }

    private fun acquireMulticastLock() {
        if (multicastLock != null) return
        multicastLock = wifiManager.createMulticastLock(TAG).apply {
            setReferenceCounted(true)
            acquire()
        }
    }

    private fun releaseMulticastLock() {
        multicastLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        multicastLock = null
    }

    companion object {
        private const val TAG = "PocoCastAirPlay"
        const val SERVICE_TYPE = "_airplay._tcp."
        private const val RESOLVE_ATTEMPTS = 3
        private const val RESOLVE_TIMEOUT_MS = 6_000L
        private const val RESOLVE_RETRY_DELAY_MS = 500L
    }
}
