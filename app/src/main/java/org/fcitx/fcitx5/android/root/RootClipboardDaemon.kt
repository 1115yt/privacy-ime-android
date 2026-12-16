/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.root

import android.content.ClipData
import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Looper
import android.os.Process
import android.util.Base64
import androidx.annotation.Keep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import timber.log.Timber
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.lang.reflect.Proxy
import java.security.MessageDigest

/**
 * Optional lightweight root clipboard watcher for ROMs that suppress
 * `OnPrimaryClipChangedListener` when the screen is off or IME is hidden.
 *
 * Opens a [LocalServerSocket] and strictly verifies `peerCredentials.uid == Process.myUid() || peerCredentials.uid == 0`
 * before accepting any clipboard frames from the UID-0 `app_process` helper.
 */
object RootClipboardDaemon {

    private const val DIAG_LOG_MAX_BYTES = 256 * 1024L
    private const val DIAG_LOG_KEEP_BYTES = 128 * 1024L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var initialized = false

    @Volatile
    private var running = false

    private var appCtx: Context? = null
    private var serverSocket: LocalServerSocket? = null
    private var acceptJob: Job? = null
    private var helperProcess: java.lang.Process? = null

    @Keep
    private val prefListener = ManagedPreference.OnChangeListener<Boolean> { _, enabled ->
        if (enabled) start() else stop()
    }

    fun isAllowedPeerUid(peerUid: Int, appUid: Int = Process.myUid()): Boolean {
        return peerUid == appUid || peerUid == 0
    }

    fun socketNameForPackage(packageName: String): String =
        "privacy_ime_clip_$packageName"

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            appCtx = context.applicationContext ?: context
            initialized = true
        }
        val pref = AppPrefs.getInstance().root.rootClipboardDaemon
        pref.registerOnChangeListener(prefListener)
        if (pref.getValue()) {
            start()
        }
    }

    fun start() {
        val ctx = appCtx ?: return
        synchronized(this) {
            if (running) return
            running = true
        }
        val socketName = socketNameForPackage(ctx.packageName)
        acceptJob = scope.launch {
            try {
                val server = LocalServerSocket(socketName)
                serverSocket = server
                logDiag(ctx, "LocalServerSocket started: $socketName")
                launchHelperProcess(ctx, socketName)

                while (isActive && running) {
                    val client = try {
                        server.accept()
                    } catch (e: Exception) {
                        if (running) logDiag(ctx, "accept error: ${e.message}")
                        break
                    }
                    val peerUid = try {
                        client.peerCredentials.uid
                    } catch (e: Exception) {
                        -1
                    }
                    if (!isAllowedPeerUid(peerUid)) {
                        logDiag(ctx, "Rejected untrusted socket peer uid=$peerUid")
                        runCatching { client.close() }
                        continue
                    }
                    launch { handleClient(ctx, client) }
                }
            } catch (e: Exception) {
                logDiag(ctx, "RootClipboardDaemon failed: ${e.message}")
            } finally {
                stop()
            }
        }
    }

    fun stop() {
        val ctx = appCtx
        synchronized(this) {
            if (!running && serverSocket == null && helperProcess == null) return
            running = false
        }
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        runCatching { helperProcess?.destroyForcibly() }
        helperProcess = null
        if (ctx != null) {
            logDiag(ctx, "RootClipboardDaemon stopped")
        }
    }

    private fun launchHelperProcess(ctx: Context, socketName: String) {
        val apkPath = ctx.applicationInfo.sourceDir
        val mainClass = RootClipboardHelper::class.java.name
        val cmd = "CLASSPATH=$apkPath /system/bin/app_process /system/bin $mainClass $socketName"
        val suBinary = RootOptimizer.findSuBinary() ?: "su"
        try {
            helperProcess = ProcessBuilder(suBinary, "-c", cmd).start()
        } catch (e: Exception) {
            logDiag(ctx, "Failed to launch RootClipboardHelper via $suBinary: ${e.message}")
        }
    }

    private suspend fun handleClient(ctx: Context, client: LocalSocket) {
        try {
            BufferedReader(InputStreamReader(client.inputStream, Charsets.UTF_8)).use { reader ->
                while (running) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("TEXT:")) continue
                    val b64 = line.removePrefix("TEXT:")
                    val decoded = try {
                        String(Base64.decode(b64, Base64.NO_WRAP), Charsets.UTF_8)
                    } catch (_: Exception) {
                        continue
                    }
                    if (decoded.isNotBlank()) {
                        ClipboardManager.onRootClipboardText(decoded)
                    }
                }
            }
        } catch (e: Exception) {
            if (running) logDiag(ctx, "Client stream ended: ${e.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun logDiag(ctx: Context, msg: String) {
        Timber.d("[RootClip] $msg")
        try {
            val file = File(ctx.cacheDir, "root_diag.log")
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

/**
 * UID-0 helper executed via `app_process` under `su`.
 * Registers a system clipboard listener via `IClipboard` binder reflection when available
 * (event-driven, zero polling) and falls back to `cmd clipboard` change checks only if binder hook is blocked.
 */
object RootClipboardHelper {

    @Volatile
    private var lastSentSha: String = ""

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) return
        val socketName = args[0]

        val socket = LocalSocket()
        try {
            socket.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
        } catch (_: Exception) {
            return
        }

        val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))

        fun pushText(text: String?) {
            if (text.isNullOrBlank()) return
            val bytes = text.toByteArray(Charsets.UTF_8)
            val sha = sha256Hex(bytes)
            if (sha == lastSentSha) return
            lastSentSha = sha
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            synchronized(writer) {
                writer.write("TEXT:$b64\n")
                writer.flush()
            }
        }

        val registeredBinderListener = try {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "clipboard") as? android.os.IBinder
            if (binder != null) {
                val stubClass = Class.forName("android.content.IClipboard\$Stub")
                val asInterface = stubClass.getMethod("asInterface", android.os.IBinder::class.java)
                val clipboardService = asInterface.invoke(null, binder)
                if (clipboardService != null) {
                    val listenerInterface = Class.forName("android.content.IOnPrimaryClipChangedListener")
                    val proxy = Proxy.newProxyInstance(
                        listenerInterface.classLoader,
                        arrayOf(listenerInterface)
                    ) { _, method, _ ->
                        if (method.name == "dispatchPrimaryClipChanged") {
                            runCatching {
                                val clip = readPrimaryClipReflection(clipboardService)
                                val text = clip?.getItemAt(0)?.text?.toString()
                                pushText(text)
                            }
                        }
                        null
                    }
                    registerClipListenerReflection(clipboardService, listenerInterface, proxy)
                } else {
                    false
                }
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }

        if (registeredBinderListener) {
            try {
                Looper.loop()
            } catch (_: Throwable) {
            }
        } else {
            // Fallback for Android versions/ROMs blocking hidden IClipboard signatures
            try {
                while (true) {
                    val text = readClipboardViaCmd()
                    pushText(text)
                    Thread.sleep(1500L)
                }
            } catch (_: Throwable) {
            }
        }
        runCatching { socket.close() }
    }

    private fun readPrimaryClipReflection(service: Any): ClipData? {
        val methods = service.javaClass.methods.filter { it.name == "getPrimaryClip" }
        for (m in methods) {
            val args = when (m.parameterTypes.size) {
                1 -> arrayOf<Any?>("com.android.shell")
                2 -> arrayOf<Any?>("com.android.shell", 0)
                3 -> {
                    val p1 = m.parameterTypes[1]
                    if (p1 == String::class.java) arrayOf<Any?>("com.android.shell", null, 0)
                    else arrayOf<Any?>("com.android.shell", 0, 0)
                }
                else -> continue
            }
            val res = runCatching { m.invoke(service, *args) as? ClipData }.getOrNull()
            if (res != null) return res
        }
        return null
    }

    private fun registerClipListenerReflection(
        service: Any,
        listenerClass: Class<*>,
        listenerProxy: Any
    ): Boolean {
        val methods = service.javaClass.methods.filter { it.name == "addPrimaryClipChangedListener" }
        for (m in methods) {
            val args = when (m.parameterTypes.size) {
                2 -> arrayOf<Any?>(listenerProxy, "com.android.shell")
                3 -> arrayOf<Any?>(listenerProxy, "com.android.shell", 0)
                4 -> arrayOf<Any?>(listenerProxy, "com.android.shell", null, 0)
                else -> continue
            }
            val ok = runCatching {
                m.invoke(service, *args)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun readClipboardViaCmd(): String? {
        val p = ProcessBuilder("cmd", "clipboard", "get").start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        if (p.exitValue() != 0) return null
        return out.trimEnd('\r', '\n').takeIf { it.isNotBlank() }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return buildString(digest.size * 2) {
            for (b in digest) {
                append(((b.toInt() ushr 4) and 0xF).toString(16))
                append((b.toInt() and 0xF).toString(16))
            }
        }
    }
}
