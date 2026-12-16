/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.lexicon.LexiconSyncManager
import org.fcitx.fcitx5.android.data.quickphrase.QuickPhraseRecord
import org.fcitx.fcitx5.android.data.quickphrase.QuickPhraseRepository
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates dual-mode E2EE sync (`LAN_DIRECT` over mDNS + LAN WebSocket > `WSS_RELAY`),
 * enforces the strict `enableSync == false` kill-switch (0 bytes outbound traffic),
 * and handles two-stage image chunking/reassembly + Heartbeat/Ack failover.
 */
object SyncTransportManager {

    enum class LinkMode {
        OFFLINE,
        LAN_DIRECT,
        WSS_RELAY
    }

    private const val HEARTBEAT_INTERVAL_MS = 5_000L
    private const val HEARTBEAT_FAILOVER_MS = 10_000L // 2 missed intervals
    private const val DIAG_LOG_MAX_BYTES = 256 * 1024L
    private const val DIAG_LOG_KEEP_BYTES = 128 * 1024L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()

    @Volatile
    var linkMode: LinkMode = LinkMode.OFFLINE
        private set

    @Volatile
    private var isRunning = false

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var derivedKeys: SyncCrypto.DerivedKeys? = null

    @Volatile
    private var selfDeviceId: String = ""

    @Volatile
    private var relayUrlConfig: String = ""

    @Volatile
    private var tlsPinConfig: String = ""

    @Volatile
    private var lastLanActivityMs: Long = 0L

    private val heartbeatSeq = AtomicLong(0L)
    private val imageReassembler = SyncProtocol.ImageReassembler()
    private val discoveredPeers = ConcurrentHashMap<String, MdnsDiscovery.PeerEndpoint>()

    private var mdnsDiscovery: MdnsDiscovery? = null
    private var lanWsServer: LanWsServer? = null
    private var lanPeerClient: RelayWsClient? = null
    private var relayClient: RelayWsClient? = null
    private var heartbeatJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun start(
        context: Context,
        passphrase: String,
        kdfMode: String,
        relayUrl: String,
        tlsPinSha256: String,
        deviceId: String
    ) {
        val ctx = context.applicationContext ?: context
        if (passphrase.isBlank()) {
            logDiag("Sync skipped: passphrase not configured")
            stopAll()
            return
        }
        stopAll()

        synchronized(stateLock) {
            appContext = ctx
            selfDeviceId = deviceId
            relayUrlConfig = relayUrl.trim()
            tlsPinConfig = tlsPinSha256.trim()
            isRunning = true
            linkMode = LinkMode.OFFLINE
        }

        scope.launch {
            val keys = try {
                SyncCrypto.deriveKeys(passphrase, kdfMode)
            } catch (e: Exception) {
                logDiag("KDF key derivation failed: ${e.message}")
                stopAll()
                return@launch
            }
            if (!isRunning) return@launch

            synchronized(stateLock) {
                if (!isRunning) return@launch
                derivedKeys = keys
                startTransportComponentsLocked(ctx, keys)
            }
        }
    }

    fun stopAll() {
        synchronized(stateLock) {
            isRunning = false
            linkMode = LinkMode.OFFLINE
            derivedKeys = null
            lastLanActivityMs = 0L
            discoveredPeers.clear()
            imageReassembler.clear()

            heartbeatJob?.cancel()
            heartbeatJob = null

            unregisterNetworkCallbackLocked()

            lanPeerClient?.disconnect()
            lanPeerClient = null

            relayClient?.disconnect()
            relayClient = null

            mdnsDiscovery?.stop()
            mdnsDiscovery = null

            lanWsServer?.stop()
            lanWsServer = null

            scope.coroutineContext.cancelChildren()
        }
        logDiag("Sync stopped (kill-switch / cleanup complete)")
    }

    private fun startTransportComponentsLocked(ctx: Context, keys: SyncCrypto.DerivedKeys) {
        val server = LanWsServer(
            onBinaryFrame = { _, frameBytes -> handleIncomingFrame(frameBytes) },
            onPeerConnected = { peerDev ->
                lastLanActivityMs = System.currentTimeMillis()
                logDiag("LAN inbound peer connected: ${peerDev.take(8)}")
                sendHeartbeat()
            },
            onPeerDisconnected = { peerDev ->
                logDiag("LAN inbound peer disconnected: ${peerDev.take(8)}")
                evaluateLinkState()
            }
        )
        val port = try {
            server.start(keys.roomId, selfDeviceId)
        } catch (e: Exception) {
            logDiag("LanWsServer bind failed: ${e.message}")
            0
        }
        lanWsServer = server

        lanPeerClient = RelayWsClient(
            name = "LAN_CLIENT",
            onConnected = {
                lastLanActivityMs = System.currentTimeMillis()
                logDiag("LAN outbound client connected")
                sendHeartbeat()
            },
            onDisconnected = {
                logDiag("LAN outbound client disconnected")
                evaluateLinkState()
            },
            onBinaryFrame = { frameBytes -> handleIncomingFrame(frameBytes) }
        )

        relayClient = RelayWsClient(
            name = "WSS_RELAY",
            onConnected = {
                logDiag("WSS relay connected")
                evaluateLinkState()
            },
            onDisconnected = {
                logDiag("WSS relay disconnected")
                evaluateLinkState()
            },
            onBinaryFrame = { frameBytes -> handleIncomingFrame(frameBytes) }
        )

        val mdns = MdnsDiscovery(
            context = ctx,
            onPeerDiscovered = { peer ->
                discoveredPeers[peer.serviceName] = peer
                if (isRunning && lanPeerClient?.connected != true && lanWsServer?.hasConnectedClients != true) {
                    val wsUrl = peer.wsUrl(keys.roomId, selfDeviceId)
                    lanPeerClient?.connect(wsUrl)
                }
            },
            onPeerLost = { serviceName ->
                discoveredPeers.remove(serviceName)
                if (discoveredPeers.isEmpty() && lanWsServer?.hasConnectedClients != true) {
                    lanPeerClient?.disconnect()
                    evaluateLinkState()
                }
            }
        )
        mdnsDiscovery = mdns
        if (port > 0) {
            mdns.start(port, keys.roomId, selfDeviceId)
        }

        registerNetworkCallbackLocked(ctx)
        ensureRelayIfNeeded()

        heartbeatJob = scope.launch {
            while (isActive && isRunning) {
                delay(HEARTBEAT_INTERVAL_MS)
                if (!isRunning) break
                if (isLanTransportReady()) {
                    val elapsed = System.currentTimeMillis() - lastLanActivityMs
                    if (lastLanActivityMs > 0L && elapsed >= HEARTBEAT_FAILOVER_MS) {
                        logDiag("LAN heartbeat timeout (${elapsed}ms), failing over to WSS_RELAY")
                        lanPeerClient?.disconnect()
                        lanWsServer?.disconnectAllClients()
                        lastLanActivityMs = 0L
                        evaluateLinkState()
                    } else {
                        sendHeartbeat()
                    }
                } else {
                    ensureRelayIfNeeded()
                }
            }
        }
        logDiag("Sync started (room=${keys.roomId.take(8)}..., kdf=${keys.kdfMode})")
    }

    private fun registerNetworkCallbackLocked(ctx: Context) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (isRunning) {
                    evaluateLinkState()
                }
            }

            override fun onLost(network: Network) {
                if (isRunning) {
                    val hasWifi = hasActiveWifi(cm)
                    if (!hasWifi) {
                        lanPeerClient?.disconnect()
                        lanWsServer?.disconnectAllClients()
                        lastLanActivityMs = 0L
                    }
                    evaluateLinkState()
                }
            }
        }
        networkCallback = cb
        try {
            cm.registerNetworkCallback(req, cb)
        } catch (e: Exception) {
            Timber.w(e, "registerNetworkCallback failed")
        }
    }

    private fun unregisterNetworkCallbackLocked() {
        val ctx = appContext ?: return
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun hasActiveWifi(cm: ConnectivityManager): Boolean {
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun isLanTransportReady(): Boolean {
        return (lanWsServer?.hasConnectedClients == true) || (lanPeerClient?.connected == true)
    }

    private fun evaluateLinkState() {
        if (!isRunning) {
            linkMode = LinkMode.OFFLINE
            return
        }
        if (isLanTransportReady() && linkMode == LinkMode.LAN_DIRECT) {
            return
        }
        if (relayClient?.connected == true) {
            linkMode = LinkMode.WSS_RELAY
        } else {
            linkMode = LinkMode.OFFLINE
            ensureRelayIfNeeded()
        }
    }

    private fun promoteToLan() {
        if (!isRunning) return
        if (linkMode != LinkMode.LAN_DIRECT) {
            linkMode = LinkMode.LAN_DIRECT
            logDiag("Promoted link to LAN_DIRECT; closing redundant relay stream")
            relayClient?.disconnect()
        }
    }

    private fun ensureRelayIfNeeded() {
        if (!isRunning || linkMode == LinkMode.LAN_DIRECT) return
        val keys = derivedKeys ?: return
        val rawBase = relayUrlConfig
        if (rawBase.isBlank()) return
        val rClient = relayClient ?: return
        if (rClient.connected) return

        val sep = if ('?' in rawBase) '&' else '?'
        val fullUrl = "$rawBase${sep}room=${keys.roomId}&dev=$selfDeviceId"
        rClient.connect(fullUrl, tlsPinConfig)
    }

    fun broadcastText(text: String, timestampMs: Long = System.currentTimeMillis()) {
        if (!isRunning || text.isBlank()) return
        sendSealed(SyncProtocol.MsgType.TEXT, timestampMs, text.toByteArray(Charsets.UTF_8))
    }

    fun broadcastImage(
        fullSha256: ByteArray,
        width: Int,
        height: Int,
        mime: String,
        webpThumbBytes: ByteArray,
        fullBytes: ByteArray,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        if (!isRunning) return
        scope.launch {
            try {
                val thumbPayload = SyncProtocol.encodeImageThumb(
                    SyncProtocol.ImageThumbPayload(
                        fullSha256 = fullSha256,
                        width = width,
                        height = height,
                        totalFullBytes = fullBytes.size,
                        mime = mime,
                        webpBytes = webpThumbBytes
                    )
                )
                sendSealedSync(SyncProtocol.MsgType.IMAGE_THUMB, timestampMs, thumbPayload)

                val chunks = SyncProtocol.encodeImageFullChunks(fullSha256, mime, fullBytes)
                for (chunk in chunks) {
                    if (!isRunning) break
                    sendSealedSync(SyncProtocol.MsgType.IMAGE_FULL, timestampMs, chunk)
                }
            } catch (e: Exception) {
                logDiag("broadcastImage failed: ${e.message}")
            }
        }
    }

    fun broadcastPin(contentSha256: String, pinned: Boolean, updatedMs: Long) {
        if (!isRunning || contentSha256.isBlank()) return
        val json = SyncProtocol.json.encodeToString(
            SyncProtocol.ClipboardPinPayload.serializer(),
            SyncProtocol.ClipboardPinPayload(contentSha256, pinned, updatedMs)
        )
        sendSealed(SyncProtocol.MsgType.CLIPBOARD_PIN, updatedMs, json.toByteArray(Charsets.UTF_8))
    }

    fun broadcastDelete(contentSha256: String, updatedMs: Long) {
        if (!isRunning || contentSha256.isBlank()) return
        val json = SyncProtocol.json.encodeToString(
            SyncProtocol.ClipboardDeletePayload.serializer(),
            SyncProtocol.ClipboardDeletePayload(contentSha256, updatedMs)
        )
        sendSealed(SyncProtocol.MsgType.CLIPBOARD_DELETE, updatedMs, json.toByteArray(Charsets.UTF_8))
    }

    fun broadcastQuickPhraseSync(records: List<QuickPhraseRecord>) {
        if (!isRunning) return
        val now = System.currentTimeMillis()
        val payload = SyncProtocol.QuickPhraseSyncPayload(
            version = 1,
            sentMs = now,
            entries = records.map { it.toDto() }
        )
        val json = SyncProtocol.json.encodeToString(SyncProtocol.QuickPhraseSyncPayload.serializer(), payload)
        sendSealed(SyncProtocol.MsgType.QUICK_PHRASE_SYNC, now, json.toByteArray(Charsets.UTF_8))
    }

    fun broadcastLexiconDelta(payload: SyncProtocol.LexiconDeltaPayload) {
        if (!isRunning || payload.entries.isEmpty()) return
        val json = SyncProtocol.json.encodeToString(SyncProtocol.LexiconDeltaPayload.serializer(), payload)
        sendSealed(SyncProtocol.MsgType.LEXICON_DELTA, payload.sentMs, json.toByteArray(Charsets.UTF_8))
    }

    private fun sendHeartbeat() {
        val now = System.currentTimeMillis()
        val payload = SyncProtocol.HeartbeatPayload(
            deviceId = selfDeviceId,
            seq = heartbeatSeq.incrementAndGet(),
            ts = now
        )
        val json = SyncProtocol.json.encodeToString(SyncProtocol.HeartbeatPayload.serializer(), payload)
        sendSealed(SyncProtocol.MsgType.HEARTBEAT, now, json.toByteArray(Charsets.UTF_8))
    }

    private fun sendAck(refShaHex: String, msgType: SyncProtocol.MsgType) {
        val now = System.currentTimeMillis()
        val payload = SyncProtocol.AckPayload(
            refSha256 = refShaHex,
            type = msgType.code.toInt() and 0xFF,
            ts = now
        )
        val json = SyncProtocol.json.encodeToString(SyncProtocol.AckPayload.serializer(), payload)
        sendSealed(SyncProtocol.MsgType.ACK, now, json.toByteArray(Charsets.UTF_8))
    }

    private fun sendSealed(type: SyncProtocol.MsgType, timestampMs: Long, plaintext: ByteArray) {
        if (!isRunning) return
        scope.launch {
            sendSealedSync(type, timestampMs, plaintext)
        }
    }

    private fun sendSealedSync(type: SyncProtocol.MsgType, timestampMs: Long, plaintext: ByteArray) {
        val keys = derivedKeys ?: return
        if (!isRunning) return
        val frame = try {
            SyncCrypto.sealFrame(keys.encKey, type, timestampMs, plaintext)
        } catch (e: Exception) {
            logDiag("sealFrame failed: ${e.message}")
            return
        }

        // Send over active link only (LAN_DIRECT > WSS_RELAY) to avoid duplicate delivery
        var delivered = false
        if (isLanTransportReady()) {
            if (lanWsServer?.broadcastBinary(frame) == true) delivered = true
            if (lanPeerClient?.sendBinary(frame) == true) delivered = true
        }
        if (!delivered) {
            val rClient = relayClient
            if (rClient != null && rClient.connected) {
                delivered = rClient.sendBinary(frame)
            } else {
                ensureRelayIfNeeded()
            }
        }
        if (!delivered && type != SyncProtocol.MsgType.HEARTBEAT) {
            logDiag("Frame ${type.name} queued/dropped: no connected transport")
        }
    }

    private fun handleIncomingFrame(rawBytes: ByteArray) {
        val keys = derivedKeys ?: return
        if (!isRunning) return
        val frame = try {
            SyncCrypto.openFrame(keys.encKey, rawBytes)
        } catch (e: Exception) {
            logDiag("Rejected invalid frame: ${e.javaClass.simpleName}")
            return
        }

        val shaHex = SyncCrypto.toHexLower(frame.plaintextSha256)
        scope.launch {
            try {
                when (frame.type) {
                    SyncProtocol.MsgType.TEXT -> {
                        val text = String(frame.plaintext, Charsets.UTF_8)
                        ClipboardManager.onRemoteText(text, shaHex, frame.timestampMs)
                        sendAck(shaHex, SyncProtocol.MsgType.TEXT)
                    }
                    SyncProtocol.MsgType.IMAGE_THUMB -> {
                        val thumb = SyncProtocol.decodeImageThumb(frame.plaintext)
                        val fullHashHex = SyncCrypto.toHexLower(thumb.fullSha256)
                        ClipboardManager.onRemoteImageThumb(
                            fullShaHex = fullHashHex,
                            width = thumb.width,
                            height = thumb.height,
                            webpBytes = thumb.webpBytes,
                            timestampMs = frame.timestampMs
                        )
                    }
                    SyncProtocol.MsgType.IMAGE_FULL -> {
                        val chunk = SyncProtocol.decodeImageFullChunk(frame.plaintext)
                        val reassembled = imageReassembler.addChunk(chunk)
                        if (reassembled != null) {
                            ClipboardManager.onRemoteImageFull(
                                fullShaHex = reassembled.fullSha256Hex,
                                mime = reassembled.mime,
                                fullBytes = reassembled.fullBytes,
                                timestampMs = frame.timestampMs
                            )
                            sendAck(reassembled.fullSha256Hex, SyncProtocol.MsgType.IMAGE_FULL)
                        }
                    }
                    SyncProtocol.MsgType.QUICK_PHRASE_SYNC -> {
                        val ctx = appContext ?: return@launch
                        val payload = SyncProtocol.json.decodeFromString(
                            SyncProtocol.QuickPhraseSyncPayload.serializer(),
                            String(frame.plaintext, Charsets.UTF_8)
                        )
                        val fcitx = withTimeoutOrNull(1000L) {
                            FcitxDaemon.getFirstConnectionOrNull()?.runCatching {
                                runOnReady { this }
                            }?.getOrNull()
                        }
                        QuickPhraseRepository.applyRemoteSync(ctx, payload, fcitx)
                        sendAck(shaHex, SyncProtocol.MsgType.QUICK_PHRASE_SYNC)
                    }
                    SyncProtocol.MsgType.LEXICON_DELTA -> {
                        val ctx = appContext ?: return@launch
                        val payload = SyncProtocol.json.decodeFromString(
                            SyncProtocol.LexiconDeltaPayload.serializer(),
                            String(frame.plaintext, Charsets.UTF_8)
                        )
                        if (payload.senderDev == selfDeviceId) return@launch
                        val fcitx = withTimeoutOrNull(1000L) {
                            FcitxDaemon.getFirstConnectionOrNull()?.runCatching {
                                runOnReady { this }
                            }?.getOrNull()
                        }
                        LexiconSyncManager.applyRemoteDelta(ctx, selfDeviceId, payload, fcitx)
                        sendAck(shaHex, SyncProtocol.MsgType.LEXICON_DELTA)
                    }
                    SyncProtocol.MsgType.CLIPBOARD_PIN -> {
                        val payload = SyncProtocol.json.decodeFromString(
                            SyncProtocol.ClipboardPinPayload.serializer(),
                            String(frame.plaintext, Charsets.UTF_8)
                        )
                        ClipboardManager.onRemotePin(
                            payload.contentSha256,
                            payload.pinned,
                            payload.updatedMs
                        )
                    }
                    SyncProtocol.MsgType.CLIPBOARD_DELETE -> {
                        val payload = SyncProtocol.json.decodeFromString(
                            SyncProtocol.ClipboardDeletePayload.serializer(),
                            String(frame.plaintext, Charsets.UTF_8)
                        )
                        ClipboardManager.onRemoteDelete(payload.contentSha256)
                    }
                    SyncProtocol.MsgType.HEARTBEAT -> {
                        lastLanActivityMs = System.currentTimeMillis()
                        if (isLanTransportReady()) {
                            promoteToLan()
                        }
                        sendAck(shaHex, SyncProtocol.MsgType.HEARTBEAT)
                    }
                    SyncProtocol.MsgType.ACK -> {
                        lastLanActivityMs = System.currentTimeMillis()
                        if (isLanTransportReady()) {
                            promoteToLan()
                        }
                    }
                }
            } catch (e: Exception) {
                logDiag("Dispatch error (${frame.type.name}): ${e.message}")
            }
        }
    }

    private fun logDiag(msg: String) {
        Timber.d("[Sync] $msg")
        val ctx = appContext ?: return
        try {
            val file = File(ctx.cacheDir, "sync_diag.log")
            if (file.exists() && file.length() > DIAG_LOG_MAX_BYTES) {
                val bytes = file.readBytes()
                val offset = (bytes.size - DIAG_LOG_KEEP_BYTES.toInt()).coerceAtLeast(0)
                file.writeBytes(bytes.copyOfRange(offset, bytes.size))
            }
            file.appendText("${System.currentTimeMillis()} $msg\n")
        } catch (_: Exception) {
        }
    }
}
