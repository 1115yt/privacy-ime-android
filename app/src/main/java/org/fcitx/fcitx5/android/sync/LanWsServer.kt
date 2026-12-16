/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Lightweight RFC 6455 LAN WebSocket listener on an ephemeral TCP port (`0`).
 * Verifies `/ws?room=<32-hex>&dev=<uuid>` on handshake using constant-time room_id check
 * and enforces a dedicated single-writer channel per client socket.
 */
class LanWsServer(
    private val onBinaryFrame: (peerDevId: String, frameBytes: ByteArray) -> Unit,
    private val onPeerConnected: (peerDevId: String) -> Unit = {},
    private val onPeerDisconnected: (peerDevId: String) -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = CopyOnWriteArrayList<ClientSession>()
    private val lock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var expectedRoomId: String = ""

    @Volatile
    private var selfDeviceId: String = ""

    val localPort: Int
        get() = serverSocket?.localPort ?: 0

    val hasConnectedClients: Boolean
        get() = sessions.isNotEmpty()

    fun start(roomId: String, deviceId: String): Int = synchronized(lock) {
        stop()
        expectedRoomId = roomId
        selfDeviceId = deviceId
        val srv = ServerSocket()
        srv.reuseAddress = true
        srv.bind(InetSocketAddress(0))
        serverSocket = srv
        val port = srv.localPort
        scope.launch {
            acceptLoop(srv)
        }
        Timber.d("LanWsServer listening on port $port")
        port
    }

    fun stop() {
        synchronized(lock) {
            try {
                serverSocket?.close()
            } catch (_: Exception) {
            }
            serverSocket = null
            scope.coroutineContext.cancelChildren()
            for (s in sessions) {
                s.close()
            }
            sessions.clear()
        }
    }

    fun broadcastBinary(data: ByteArray): Boolean {
        if (sessions.isEmpty()) return false
        var sent = false
        for (s in sessions) {
            if (s.sendBinary(data)) {
                sent = true
            }
        }
        return sent
    }

    fun disconnectAllClients() {
        val snapshot = sessions.toList()
        sessions.clear()
        for (s in snapshot) {
            s.close()
        }
    }

    private fun acceptLoop(srv: ServerSocket) {
        while (!srv.isClosed) {
            val socket = try {
                srv.accept()
            } catch (_: Exception) {
                break
            }
            scope.launch {
                handleClient(socket)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var session: ClientSession? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val headers = readHttpRequestHeaders(input) ?: run {
                socket.close()
                return
            }
            val requestLine = headers.first
            val headerMap = headers.second

            val parts = requestLine.split(' ')
            if (parts.size < 2 || parts[0] != "GET") {
                sendHttpError(output, "400 Bad Request")
                socket.close()
                return
            }
            val uri = URI(parts[1])
            if (uri.path != "/ws") {
                sendHttpError(output, "404 Not Found")
                socket.close()
                return
            }
            val queryParams = parseQuery(uri.rawQuery.orEmpty())
            val room = queryParams["room"].orEmpty()
            val dev = queryParams["dev"].orEmpty()
            val roomMatches = room.length == expectedRoomId.length &&
                MessageDigest.isEqual(
                    room.toByteArray(Charsets.UTF_8),
                    expectedRoomId.toByteArray(Charsets.UTF_8)
                )
            if (!roomMatches || dev.isBlank() || dev == selfDeviceId) {
                sendHttpError(output, "403 Forbidden")
                socket.close()
                return
            }

            val wsKey = headerMap["sec-websocket-key"]
            if (wsKey.isNullOrBlank()) {
                sendHttpError(output, "400 Bad Request")
                socket.close()
                return
            }

            val acceptHash = MessageDigest.getInstance("SHA-1")
                .digest((wsKey.trim() + WS_GUID).toByteArray(Charsets.UTF_8))
            val acceptKey = Base64.getEncoder().encodeToString(acceptHash)
            val response = buildString {
                append("HTTP/1.1 101 Switching Protocols\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Accept: ").append(acceptKey).append("\r\n\r\n")
            }
            output.write(response.toByteArray(Charsets.US_ASCII))
            output.flush()

            // Remove read timeout after handshake; ping/heartbeat handles liveness
            socket.soTimeout = 0

            // Evict stale session from same deviceId
            sessions.filter { it.peerDevId == dev }.forEach { old ->
                sessions.remove(old)
                old.close()
            }

            val newSession = ClientSession(dev, socket, output)
            session = newSession
            sessions.add(newSession)
            newSession.startWriter(scope)
            onPeerConnected(dev)

            readWsFrames(input, newSession)
        } catch (e: Exception) {
            Timber.d(e, "LanWsServer client session ended")
        } finally {
            session?.let {
                sessions.remove(it)
                it.close()
                onPeerDisconnected(it.peerDevId)
            } ?: try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun readWsFrames(input: InputStream, session: ClientSession) {
        val fragBuffer = ByteArrayOutputStream()
        var inContinuation = false
        while (!session.isClosed) {
            val b0 = input.read()
            if (b0 < 0) break
            val b1 = input.read()
            if (b1 < 0) break

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var payloadLen = (b1 and 0x7F).toLong()

            if (payloadLen == 126L) {
                val lenBytes = readExact(input, 2)
                payloadLen = (((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)).toLong()
            } else if (payloadLen == 127L) {
                val lenBytes = readExact(input, 8)
                payloadLen = 0L
                for (i in 0 until 8) {
                    payloadLen = (payloadLen shl 8) or (lenBytes[i].toInt() and 0xFF).toLong()
                }
            }

            if (payloadLen < 0 || payloadLen > SyncProtocol.MAX_FRAME_LEN) {
                session.sendControl(0x08, ByteArray(0))
                break
            }

            val maskKey = if (masked) readExact(input, 4) else null
            val payload = readExact(input, payloadLen.toInt())
            if (maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                }
            }

            when (opcode) {
                0x08 -> { // Close
                    session.sendControl(0x08, ByteArray(0))
                    break
                }
                0x09 -> { // Ping -> Pong
                    session.sendControl(0x0A, payload)
                }
                0x0A -> { // Pong
                }
                0x02 -> { // Binary
                    if (fin) {
                        onBinaryFrame(session.peerDevId, payload)
                    } else {
                        fragBuffer.reset()
                        fragBuffer.write(payload)
                        inContinuation = true
                    }
                }
                0x00 -> { // Continuation
                    if (inContinuation) {
                        if (fragBuffer.size() + payload.size > SyncProtocol.MAX_FRAME_LEN) {
                            fragBuffer.reset()
                            inContinuation = false
                            break
                        }
                        fragBuffer.write(payload)
                        if (fin) {
                            val assembled = fragBuffer.toByteArray()
                            fragBuffer.reset()
                            inContinuation = false
                            onBinaryFrame(session.peerDevId, assembled)
                        }
                    }
                }
            }
        }
    }

    private fun readHttpRequestHeaders(input: InputStream): Pair<String, Map<String, String>>? {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val c = input.read()
            if (c < 0) return null
            sb.append(c.toChar())
            if (sb.endsWith("\r\n\r\n")) break
        }
        val lines = sb.toString().split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val map = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                map[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
            }
        }
        return lines[0] to map
    }

    private fun sendHttpError(output: OutputStream, status: String) {
        try {
            output.write("HTTP/1.1 $status\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        } catch (_: Exception) {
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) pair.substring(0, idx) to pair.substring(idx + 1) else null
        }.toMap()
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n < 0) throw EOFException("Unexpected EOF reading WebSocket frame")
            off += n
        }
        return buf
    }

    private class ClientSession(
        val peerDevId: String,
        private val socket: Socket,
        private val output: OutputStream
    ) {
        private data class OutFrame(val opcode: Int, val payload: ByteArray)

        private val outbound = Channel<OutFrame>(capacity = 64)

        @Volatile
        var isClosed = false
            private set

        fun startWriter(scope: CoroutineScope) {
            scope.launch {
                try {
                    for (frame in outbound) {
                        if (isClosed) break
                        writeServerFrame(frame.opcode, frame.payload)
                    }
                } catch (_: Exception) {
                    close()
                }
            }
        }

        fun sendBinary(data: ByteArray): Boolean {
            if (isClosed) return false
            return outbound.trySend(OutFrame(0x02, data)).isSuccess
        }

        fun sendControl(opcode: Int, data: ByteArray) {
            if (isClosed) return
            outbound.trySend(OutFrame(opcode, data))
        }

        private fun writeServerFrame(opcode: Int, payload: ByteArray) {
            val header = ByteArrayOutputStream(10)
            header.write(0x80 or (opcode and 0x0F))
            val len = payload.size
            when {
                len <= 125 -> header.write(len)
                len <= 65535 -> {
                    header.write(126)
                    header.write((len ushr 8) and 0xFF)
                    header.write(len and 0xFF)
                }
                else -> {
                    header.write(127)
                    val len64 = len.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((len64 ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            output.write(header.toByteArray())
            if (payload.isNotEmpty()) {
                output.write(payload)
            }
            output.flush()
        }

        fun close() {
            if (isClosed) return
            isClosed = true
            outbound.close()
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }
}
