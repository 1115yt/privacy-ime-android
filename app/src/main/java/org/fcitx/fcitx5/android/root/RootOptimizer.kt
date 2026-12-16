/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.root

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.sms.SmsNotificationListenerService
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Sequential `su -c` permission optimizer and status checker for Root environments.
 *
 * Grants:
 * 1) Background clipboard read (`READ_CLIPBOARD`, both package and `--uid` modes for MIUI)
 * 2) Android 15+ (API 35+) sensitive notifications (`RECEIVE_SENSITIVE_NOTIFICATIONS`)
 * 3) MIUI AutoStart op `10008` (best-effort, package mode only — never `--uid`)
 * 4) Notification listener binding (`SmsNotificationListenerService`)
 * 5) Doze battery whitelist (`dumpsys deviceidle whitelist`)
 */
object RootOptimizer {

    private const val DEFAULT_TIMEOUT_MS = 8_000L
    private const val API_ANDROID_15 = 35
    private const val API_ANDROID_10 = 29

    private val KNOWN_SU_PATHS = listOf(
        "/system_ext/bin/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/product/bin/su",
        "/vendor/bin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/su/bin/su",
        "/data/adb/magisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su"
    )

    data class RootStep(
        val id: String,
        val title: String,
        val command: String,
        val required: Boolean = true
    )

    data class StepResult(
        val step: RootStep,
        val success: Boolean,
        val exitCode: Int,
        val output: String,
        val error: String,
        val timedOut: Boolean = false,
        val skipped: Boolean = false
    )

    data class OptimizationResult(
        val success: Boolean,
        val suAvailable: Boolean,
        val steps: List<StepResult>,
        val cause: String?,
        val remediation: String?
    )

    data class RootStatus(
        val suAvailable: Boolean,
        val readClipboardAllowed: Boolean,
        val sensitiveNotificationsAllowed: Boolean,
        val notificationListenerEnabled: Boolean,
        val dozeWhitelisted: Boolean,
        val detail: String,
        val sensitiveNotificationsRequired: Boolean = Build.VERSION.SDK_INT >= API_ANDROID_15
    ) {
        val allGranted: Boolean
            get() = readClipboardAllowed &&
                (!sensitiveNotificationsRequired || sensitiveNotificationsAllowed) &&
                notificationListenerEnabled &&
                dozeWhitelisted
    }

    fun interface CommandRunner {
        fun runSu(command: String, timeoutMs: Long): ExecResult
    }

    data class ExecResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean = false,
        val suMissing: Boolean = false
    )

    private val defaultRunner = CommandRunner { command, timeoutMs ->
        runSuCommand(command, timeoutMs)
    }

    fun buildGrantCommands(
        packageName: String,
        listenerClassName: String = SmsNotificationListenerService::class.java.name,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): List<RootStep> {
        val component = "$packageName/$listenerClassName"
        return buildList {
            add(
                RootStep(
                    id = "read_clipboard",
                    title = "READ_CLIPBOARD",
                    command = "cmd appops set $packageName READ_CLIPBOARD allow",
                    required = true
                )
            )
            add(
                RootStep(
                    id = "read_clipboard_uid",
                    title = "READ_CLIPBOARD (--uid)",
                    command = "cmd appops set --uid $packageName READ_CLIPBOARD allow",
                    required = sdkInt >= API_ANDROID_10
                )
            )
            if (sdkInt >= API_ANDROID_15) {
                add(
                    RootStep(
                        id = "receive_sensitive_notifications",
                        title = "RECEIVE_SENSITIVE_NOTIFICATIONS",
                        command = "cmd appops set $packageName RECEIVE_SENSITIVE_NOTIFICATIONS allow",
                        required = true
                    )
                )
            }
            // Must run WITHOUT --uid (MIUI throws NPE on `--uid 10008`) and before allow_listener.
            add(
                RootStep(
                    id = "miui_autostart",
                    title = "MIUI AutoStart (10008)",
                    command = "cmd appops set $packageName 10008 allow",
                    required = false
                )
            )
            add(
                RootStep(
                    id = "allow_listener",
                    title = "NotificationListener",
                    command = "cmd notification allow_listener $component",
                    required = true
                )
            )
            add(
                RootStep(
                    id = "doze_whitelist",
                    title = "Doze Whitelist",
                    command = "dumpsys deviceidle whitelist +$packageName",
                    required = true
                )
            )
        }
    }

    fun buildStatusCommands(
        packageName: String,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Map<String, String> = buildMap {
        put("read_clipboard", "cmd appops get $packageName READ_CLIPBOARD")
        if (sdkInt >= API_ANDROID_15) {
            put("receive_sensitive_notifications", "cmd appops get $packageName RECEIVE_SENSITIVE_NOTIFICATIONS")
        }
        put("enabled_listeners", "settings get secure enabled_notification_listeners")
        put("doze_whitelist", "dumpsys deviceidle whitelist")
    }

    suspend fun optimize(
        context: Context,
        runner: CommandRunner = defaultRunner,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): OptimizationResult = withContext(Dispatchers.IO) {
        optimizeSync(
            packageName = context.packageName,
            listenerClassName = SmsNotificationListenerService::class.java.name,
            runner = runner,
            timeoutMs = timeoutMs,
            sdkInt = Build.VERSION.SDK_INT
        )
    }

    fun optimizeSync(
        packageName: String,
        listenerClassName: String = SmsNotificationListenerService::class.java.name,
        runner: CommandRunner = defaultRunner,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): OptimizationResult {
        val suCheck = runner.runSu("id", timeoutMs)
        if (suCheck.suMissing) {
            return OptimizationResult(
                success = false,
                suAvailable = false,
                steps = emptyList(),
                cause = "未检测到 su 二进制文件（设备未 Root 或 Root 环境不可用）。",
                remediation = "请确认设备已刷入 Magisk / KernelSU / APatch；若无需 Root，可在系统设置中手动授予通知读取权限并关闭省电限制。"
            )
        }
        if (suCheck.timedOut || suCheck.exitCode != 0 || !suCheck.stdout.contains("uid=0")) {
            val detail = suCheck.stderr.ifBlank { suCheck.stdout }.trim()
            return OptimizationResult(
                success = false,
                suAvailable = false,
                steps = emptyList(),
                cause = "Root 授权被拒绝或执行超时${if (detail.isNotEmpty()) "（$detail）" else ""}。",
                remediation = "请在 Magisk / KernelSU / APatch 管理器中允许本输入法获取超级用户权限后重试。"
            )
        }

        val steps = buildGrantCommands(packageName, listenerClassName, sdkInt)
        val results = ArrayList<StepResult>(steps.size + 1)
        for (step in steps) {
            val res = runner.runSu(step.command, timeoutMs)
            val cmdOk = !res.timedOut && !res.suMissing && res.exitCode == 0
            val skipped = !cmdOk && !step.required
            results.add(
                StepResult(
                    step = step,
                    success = cmdOk || skipped,
                    exitCode = res.exitCode,
                    output = if (skipped) "N/A (非 MIUI 或系统不支持)" else res.stdout.trim(),
                    error = res.stderr.trim(),
                    timedOut = res.timedOut,
                    skipped = skipped
                )
            )
        }

        if (sdkInt < API_ANDROID_15) {
            results.add(
                StepResult(
                    step = RootStep(
                        id = "receive_sensitive_notifications",
                        title = "RECEIVE_SENSITIVE_NOTIFICATIONS",
                        command = "",
                        required = false
                    ),
                    success = true,
                    exitCode = 0,
                    output = "N/A (Android < 15 无需该权限)",
                    error = "",
                    timedOut = false,
                    skipped = true
                )
            )
        }

        val failed = results.filter { !it.success }
        if (failed.isEmpty()) {
            return OptimizationResult(
                success = true,
                suAvailable = true,
                steps = results,
                cause = null,
                remediation = null
            )
        }

        val failedNames = failed.joinToString(", ") { "${it.step.title}(exit=${it.exitCode})" }
        val remediationHint = buildString {
            append("部分系统命令执行失败：$failedNames。")
            if (failed.any { it.step.id == "allow_listener" }) {
                append(" 请前往「系统设置 -> 通知使用权」手动开启 Privacy IME SMS OTP Reader；")
            }
            if (failed.any {
                    it.step.id == "read_clipboard" ||
                        it.step.id == "read_clipboard_uid" ||
                        it.step.id == "doze_whitelist"
                }
            ) {
                append(" 请确认 Root 权限未受 SELinux/ROM 限制，并在电池设置中将本应用设为无限制。")
            }
        }
        return OptimizationResult(
            success = false,
            suAvailable = true,
            steps = results,
            cause = failed.joinToString("; ") {
                "${it.step.title}: ${it.error.ifBlank { it.output.ifBlank { "exit=${it.exitCode}" } }}"
            },
            remediation = remediationHint
        )
    }

    suspend fun checkStatus(
        context: Context,
        runner: CommandRunner = defaultRunner,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): RootStatus = withContext(Dispatchers.IO) {
        checkStatusSync(
            packageName = context.packageName,
            listenerClassName = SmsNotificationListenerService::class.java.name,
            runner = runner,
            timeoutMs = timeoutMs,
            sdkInt = Build.VERSION.SDK_INT
        )
    }

    fun checkStatusSync(
        packageName: String,
        listenerClassName: String = SmsNotificationListenerService::class.java.name,
        runner: CommandRunner = defaultRunner,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): RootStatus {
        val suCheck = runner.runSu("id", timeoutMs)
        val suOk = !suCheck.suMissing && !suCheck.timedOut && suCheck.exitCode == 0 && suCheck.stdout.contains("uid=0")
        val sensitiveRequired = sdkInt >= API_ANDROID_15
        if (!suOk) {
            return RootStatus(
                suAvailable = false,
                readClipboardAllowed = false,
                sensitiveNotificationsAllowed = false,
                notificationListenerEnabled = false,
                dozeWhitelisted = false,
                detail = "Root 不可用或未授权（请检查 Magisk / KernelSU / APatch）。",
                sensitiveNotificationsRequired = sensitiveRequired
            )
        }

        val cmds = buildStatusCommands(packageName, sdkInt)
        val clipRes = runner.runSu(cmds.getValue("read_clipboard"), timeoutMs)
        val sensCmd = cmds["receive_sensitive_notifications"]
        val sensRes = sensCmd?.let { runner.runSu(it, timeoutMs) }
        val listenerRes = runner.runSu(cmds.getValue("enabled_listeners"), timeoutMs)
        val dozeRes = runner.runSu(cmds.getValue("doze_whitelist"), timeoutMs)

        val clipAllowed = clipRes.exitCode == 0 && clipRes.stdout.contains("allow", ignoreCase = true)
        val sensAllowed = if (sensitiveRequired) {
            sensRes != null && sensRes.exitCode == 0 && sensRes.stdout.contains("allow", ignoreCase = true)
        } else {
            true
        }
        val expectedComponent = "$packageName/$listenerClassName"
        val shortComponent = "$packageName/.${listenerClassName.removePrefix("$packageName.")}"
        val listenersOut = listenerRes.stdout
        val listenerAllowed = listenerRes.exitCode == 0 &&
            (listenersOut.contains(expectedComponent) || listenersOut.contains(shortComponent))
        val dozeAllowed = dozeRes.exitCode == 0 && dozeRes.stdout.lines().any { line ->
            line.trim() == packageName || line.contains(",$packageName,")
        }

        val detail = buildString {
            appendLine("SU: 已授权 (uid=0)")
            appendLine("READ_CLIPBOARD: ${if (clipAllowed) "allow" else "未放行"}")
            appendLine(
                "RECEIVE_SENSITIVE_NOTIFICATIONS: ${
                    when {
                        !sensitiveRequired -> "不适用 (API < 35)"
                        sensAllowed -> "allow"
                        else -> "未放行"
                    }
                }"
            )
            appendLine("NotificationListener: ${if (listenerAllowed) "已启用" else "未启用"}")
            append("Doze 白名单: ${if (dozeAllowed) "已加入" else "未加入"}")
        }

        return RootStatus(
            suAvailable = true,
            readClipboardAllowed = clipAllowed,
            sensitiveNotificationsAllowed = sensAllowed,
            notificationListenerEnabled = listenerAllowed,
            dozeWhitelisted = dozeAllowed,
            detail = detail,
            sensitiveNotificationsRequired = sensitiveRequired
        )
    }

    private fun runSuCommand(command: String, timeoutMs: Long): ExecResult {
        val suBinary = findSuBinary() ?: "su"
        val process = try {
            ProcessBuilder(suBinary, "-c", command).start()
        } catch (e: Exception) {
            val missing = e.message?.contains("No such file", ignoreCase = true) == true ||
                e.message?.contains("ENOENT", ignoreCase = true) == true ||
                findSuBinary() == null
            return ExecResult(
                exitCode = -1,
                stdout = "",
                stderr = e.message ?: "Failed to start su",
                suMissing = missing
            )
        }

        val stdoutBuf = StringBuilder()
        val stderrBuf = StringBuilder()
        val outThread = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { r ->
                    stdoutBuf.append(r.readText())
                }
            }
        }.apply { start() }
        val errThread = Thread {
            runCatching {
                process.errorStream.bufferedReader().use { r ->
                    stderrBuf.append(r.readText())
                }
            }
        }.apply { start() }

        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }

        if (!finished) {
            process.destroyForcibly()
            outThread.join(300)
            errThread.join(300)
            return ExecResult(
                exitCode = -1,
                stdout = stdoutBuf.toString(),
                stderr = "Command timed out after ${timeoutMs}ms",
                timedOut = true
            )
        }

        outThread.join(500)
        errThread.join(500)
        return ExecResult(
            exitCode = process.exitValue(),
            stdout = stdoutBuf.toString(),
            stderr = stderrBuf.toString()
        )
    }

    fun findSuBinary(
        extraCandidates: List<String> = emptyList(),
        pathEnv: String? = System.getenv("PATH"),
        canExecute: (File) -> Boolean = { it.exists() && it.canExecute() }
    ): String? {
        val candidates = LinkedHashSet<String>(KNOWN_SU_PATHS.size + extraCandidates.size + 8)
        candidates.addAll(extraCandidates)
        candidates.addAll(KNOWN_SU_PATHS)
        if (!pathEnv.isNullOrBlank()) {
            for (dir in pathEnv.split(File.pathSeparatorChar)) {
                val trimmed = dir.trim()
                if (trimmed.isNotEmpty()) {
                    candidates.add(File(trimmed, "su").path)
                }
            }
        }
        return candidates.firstOrNull { canExecute(File(it)) }
    }
}
