/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.coroutines.resume

class MdnsDiscovery(
    private val context: Context,
    private val onPeerDiscovered: (PeerEndpoint) -> Unit,
    private val onPeerLost: (serviceName: String) -> Unit
) {

    data class PeerEndpoint(
        val serviceName: String,
        val deviceId: String,
        val roomPrefix: String,
        val host: String,
        val port: Int
    ) {
        fun wsUrl(roomId: String, selfDeviceId: String): String {
            val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
            return "ws://$formattedHost:$port/ws?room=$roomId&dev=$selfDeviceId"
        }
    }

    private val appCtx = context.applicationContext ?: context
    private val nsdManager: NsdManager? =
        appCtx.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager: WifiManager? =
        appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resolveMutex = Mutex()
    private val stateLock = Any()

    @Volatile
    private var running = false

    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registeredServiceName: String = ""
    private var currentRoomPrefix: String = ""
    private var currentDeviceId: String = ""

    private val api34Callbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()
    private val mainOrIoExecutor = Executor { runnable -> scope.launch { runnable.run() } }

    fun start(port: Int, roomId: String, deviceId: String) {
        stop()
        val nsd = nsdManager ?: run {
            Timber.w("NsdManager unavailable")
            return
        }
        if (port <= 0 || roomId.length < 8 || deviceId.isBlank()) return

        synchronized(stateLock) {
            running = true
            currentRoomPrefix = roomId.take(8)
            currentDeviceId = deviceId
            registeredServiceName = "privclip-${deviceId.take(8)}"

            acquireMulticastLockLocked()
            registerServiceLocked(nsd, port, currentRoomPrefix, deviceId)
            discoverServicesLocked(nsd)
        }
    }

    fun stop() {
        val nsd = nsdManager
        synchronized(stateLock) {
            running = false
            scope.coroutineContext.cancelChildren()

            if (nsd != null) {
                discoveryListener?.let { listener ->
                    try {
                        nsd.stopServiceDiscovery(listener)
                    } catch (e: Exception) {
                        Timber.d(e, "stopServiceDiscovery ignored")
                    }
                }
                discoveryListener = null

                registrationListener?.let { listener ->
                    try {
                        nsd.unregisterService(listener)
                    } catch (e: Exception) {
                        Timber.d(e, "unregisterService ignored")
                    }
                }
                registrationListener = null

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    unregisterAllApi34CallbacksLocked(nsd)
                }
            }

            releaseMulticastLockLocked()
        }
    }

    private fun acquireMulticastLockLocked() {
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("privacy_ime_mdns")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to acquire MulticastLock")
        }
    }

    private fun releaseMulticastLockLocked() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (e: Exception) {
            Timber.d(e, "Failed to release MulticastLock")
        }
    }

    private fun registerServiceLocked(
        nsd: NsdManager,
        port: Int,
        roomPrefix: String,
        deviceId: String
    ) {
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = registeredServiceName
            serviceType = SyncProtocol.MDNS_SERVICE_TYPE
            setPort(port)
            setAttribute("v", "1")
            setAttribute("room", roomPrefix)
            setAttribute("dev", deviceId)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                registeredServiceName = info.serviceName
                Timber.d("mDNS registered service: ${info.serviceName} port=$port")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Timber.w("mDNS service registration failed: code=$errorCode")
            }

            override fun onServiceUnregistered(arg0: NsdServiceInfo) {
                Timber.d("mDNS service unregistered")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Timber.d("mDNS service unregistration failed: code=$errorCode")
            }
        }
        registrationListener = listener
        try {
            nsd.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Timber.w(e, "registerService failed")
        }
    }

    private fun discoverServicesLocked(nsd: NsdManager) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Timber.d("mDNS discovery started for $regType")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!running) return
                if (!service.serviceType.contains("_privclip._tcp")) return
                if (service.serviceName == registeredServiceName) return
                handleFoundService(nsd, service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    api34Callbacks.remove(service.serviceName)?.let { cb ->
                        try {
                            nsd.unregisterServiceInfoCallback(cb)
                        } catch (_: Exception) {
                        }
                    }
                }
                onPeerLost(service.serviceName)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Timber.d("mDNS discovery stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.w("mDNS startDiscovery failed: code=$errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.d("mDNS stopDiscovery failed: code=$errorCode")
            }
        }
        discoveryListener = listener
        try {
            nsd.discoverServices(SyncProtocol.MDNS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Timber.w(e, "discoverServices failed")
        }
    }

    private fun handleFoundService(nsd: NsdManager, service: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            registerApi34InfoCallback(nsd, service)
        } else {
            scope.launch {
                val resolved = resolveLegacySerialized(nsd, service) ?: return@launch
                processResolvedService(resolved)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerApi34InfoCallback(nsd: NsdManager, service: NsdServiceInfo) {
        val key = service.serviceName
        if (api34Callbacks.containsKey(key)) return
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                api34Callbacks.remove(key)
            }

            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                if (running) {
                    processResolvedService(serviceInfo)
                }
            }

            override fun onServiceLost() {
                onPeerLost(key)
            }

            override fun onServiceInfoCallbackUnregistered() {
                api34Callbacks.remove(key)
            }
        }
        api34Callbacks[key] = cb
        try {
            nsd.registerServiceInfoCallback(service, mainOrIoExecutor, cb)
        } catch (e: Exception) {
            api34Callbacks.remove(key)
            Timber.w(e, "registerServiceInfoCallback failed")
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterAllApi34CallbacksLocked(nsd: NsdManager) {
        val entries = api34Callbacks.entries.toList()
        api34Callbacks.clear()
        for ((_, cb) in entries) {
            try {
                nsd.unregisterServiceInfoCallback(cb)
            } catch (_: Exception) {
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveLegacySerialized(
        nsd: NsdManager,
        service: NsdServiceInfo
    ): NsdServiceInfo? = resolveMutex.withLock {
        if (!running) return null
        suspendCancellableCoroutine { cont ->
            try {
                nsd.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        Timber.d("mDNS resolveService failed: $errorCode")
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        if (cont.isActive) cont.resume(serviceInfo)
                    }
                })
            } catch (e: Exception) {
                Timber.w(e, "resolveService threw")
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun processResolvedService(info: NsdServiceInfo) {
        if (!running) return
        val attrs = info.attributes ?: return
        val version = attrs["v"]?.toString(Charsets.UTF_8)?.trim()
        val roomPrefix = attrs["room"]?.toString(Charsets.UTF_8)?.trim()
        val devId = attrs["dev"]?.toString(Charsets.UTF_8)?.trim()
        if (version != "1" || roomPrefix != currentRoomPrefix || devId.isNullOrBlank() || devId == currentDeviceId) {
            return
        }
        val port = info.port
        if (port <= 0) return

        val hostAddr: InetAddress? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val addrs = info.hostAddresses
            addrs.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?: addrs.firstOrNull { !it.isLoopbackAddress }
        } else {
            @Suppress("DEPRECATION")
            info.host
        }
        val hostStr = hostAddr?.hostAddress ?: return
        onPeerDiscovered(
            PeerEndpoint(
                serviceName = info.serviceName,
                deviceId = devId,
                roomPrefix = roomPrefix,
                host = hostStr,
                port = port
            )
        )
    }
}
