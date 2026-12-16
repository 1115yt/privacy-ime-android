/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.CertificatePinner
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import timber.log.Timber
import java.net.InetAddress
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * WebSocket client supporting both `ws://` LAN peer connections and `wss://` relay connections
 * with optional SPKI SHA-256 certificate pinning (`tlsPinSha256`) for domain or raw-IP relays.
 */
class RelayWsClient(
    private val name: String,
    private val onConnected: () -> Unit,
    private val onDisconnected: () -> Unit,
    private val onBinaryFrame: (ByteArray) -> Unit
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()

    @Volatile
    private var active = false

    @Volatile
    private var isConnected = false

    private var targetUrl: String = ""
    private var tlsPinSha256: String = ""
    private var client: OkHttpClient? = null
    private var webSocket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var backoffIndex = 0

    val connected: Boolean
        get() = isConnected

    fun connect(url: String, pinSha256: String = "") {
        synchronized(stateLock) {
            disconnectInternal()
            if (url.isBlank()) return
            active = true
            targetUrl = url
            tlsPinSha256 = pinSha256.trim()
            backoffIndex = 0
            client = buildOkHttpClient(url, tlsPinSha256)
            if (client != null) {
                openSocketLocked()
            }
        }
    }

    fun disconnect() {
        synchronized(stateLock) {
            disconnectInternal()
        }
    }

    private fun disconnectInternal() {
        active = false
        isConnected = false
        reconnectJob?.cancel()
        reconnectJob = null
        scope.coroutineContext.cancelChildren()
        try {
            webSocket?.close(1000, "stopped")
        } catch (_: Exception) {
        }
        webSocket = null
        client?.let { c ->
            try {
                c.dispatcher.executorService.shutdown()
                c.connectionPool.evictAll()
            } catch (_: Exception) {
            }
        }
        client = null
    }

    fun sendBinary(bytes: ByteArray): Boolean {
        val ws = synchronized(stateLock) {
            if (!active || !isConnected) null else webSocket
        } ?: return false
        return try {
            ws.send(bytes.toByteString(0, bytes.size))
        } catch (e: Exception) {
            Timber.d(e, "[$name] sendBinary failed")
            false
        }
    }

    private fun openSocketLocked() {
        val okClient = client ?: return
        if (!active || targetUrl.isBlank()) return
        val req = Request.Builder().url(targetUrl).build()
        webSocket = okClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(stateLock) {
                    if (webSocket !== this@RelayWsClient.webSocket || !active) {
                        webSocket.close(1000, "stale")
                        return
                    }
                    isConnected = true
                    backoffIndex = 0
                }
                Timber.d("[$name] WebSocket connected")
                onConnected()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!active) return
                val arr = bytes.toByteArray()
                if (arr.size in SyncProtocol.MIN_FRAME_LEN..SyncProtocol.MAX_FRAME_LEN) {
                    onBinaryFrame(arr)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSocketDrop(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Timber.d("[$name] WebSocket failure: ${t.message}")
                handleSocketDrop(webSocket)
            }
        })
    }

    private fun handleSocketDrop(ws: WebSocket) {
        var shouldReconnect = false
        var wasConnected = false
        synchronized(stateLock) {
            if (ws !== webSocket) return
            wasConnected = isConnected
            isConnected = false
            webSocket = null
            shouldReconnect = active
        }
        if (wasConnected) {
            onDisconnected()
        }
        if (shouldReconnect) {
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        synchronized(stateLock) {
            if (!active || reconnectJob?.isActive == true) return
            val delayMs = BACKOFF_STEPS_MS[backoffIndex.coerceAtMost(BACKOFF_STEPS_MS.lastIndex)]
            if (backoffIndex < BACKOFF_STEPS_MS.lastIndex) backoffIndex++
            reconnectJob = scope.launch {
                delay(delayMs)
                if (!isActive || !active) return@launch
                synchronized(stateLock) {
                    if (active && webSocket == null) {
                        openSocketLocked()
                    }
                }
            }
        }
    }

    private fun buildOkHttpClient(url: String, rawPin: String): OkHttpClient? {
        val builder = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)

        val uri = runCatching { URI(url) }.getOrNull()
        val host = uri?.host.orEmpty()
        val isWss = uri?.scheme.equals("wss", ignoreCase = true)

        if (isWss && rawPin.isNotBlank() && host.isNotBlank()) {
            val normalizedPinB64 = normalizeSpkiPinBase64(rawPin)
            if (normalizedPinB64 == null) {
                Timber.w("[$name] Invalid tls_pin_sha256 (must decode to 32-byte SHA-256); refusing pinned WSS connection")
                return null
            }
            try {
                val pinner = CertificatePinner.Builder()
                    .add(host, "sha256/$normalizedPinB64")
                    .build()
                builder.certificatePinner(pinner)

                // Support raw-IP / private-CA relays when an explicit SPKI SHA-256 pin is configured
                val pinnedTm = PinnedSpkiTrustManager(normalizedPinB64)
                val sslCtx = SSLContext.getInstance("TLS")
                sslCtx.init(null, arrayOf(pinnedTm), null)
                builder.sslSocketFactory(sslCtx.socketFactory, pinnedTm)
                if (isIpAddress(host)) {
                    builder.hostnameVerifier(HostnameVerifier { _, _ -> true })
                }
            } catch (e: Exception) {
                Timber.w(e, "[$name] Failed to configure TLS certificate pinning")
                return null
            }
        }

        return builder.build()
    }

    private class PinnedSpkiTrustManager(
        private val expectedSpkiBase64: String
    ) : X509TrustManager {

        private val defaultTm: X509TrustManager? = runCatching {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        }.getOrNull()

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            defaultTm?.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (chain.isNullOrEmpty()) {
                throw CertificateException("Empty server certificate chain")
            }
            val matched = chain.any { cert ->
                val spkiHash = MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
                val b64 = Base64.getEncoder().encodeToString(spkiHash)
                MessageDigest.isEqual(
                    b64.toByteArray(Charsets.US_ASCII),
                    expectedSpkiBase64.toByteArray(Charsets.US_ASCII)
                )
            }
            if (!matched) {
                throw CertificateException("Server SPKI SHA-256 does not match configured tls_pin_sha256")
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            defaultTm?.acceptedIssuers ?: emptyArray()
    }

    companion object {
        private val BACKOFF_STEPS_MS = longArrayOf(500L, 1000L, 2000L, 5000L, 15000L, 30000L)

        fun normalizeSpkiPinBase64(raw: String): String? =
            SyncProtocol.normalizeSpkiPinBase64(raw)

        private fun isIpAddress(host: String): Boolean {
            return host.all { it in '0'..'9' || it == '.' } || ':' in host
        }
    }
}
