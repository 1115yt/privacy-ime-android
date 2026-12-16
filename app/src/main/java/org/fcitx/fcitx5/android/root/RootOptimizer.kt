/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.root

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.sms.SmsNotificationListenerService
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Sequential `su -c` permission optimizer and status checker for Root environments.
 *
 * Grants:
 * 1) Background clipboard read (`READ_CLIPBOARD`)
 * 2) Android 15+ sensitive notifications (`RECEIVE_SENSITIVE_NOTIFICATIONS`)
 * 3) Notification listener binding (`SmsNotificationListenerService`)
 * 4) Doze battery whitelist (`dumpsys deviceidle whitelist`)
 */
object RootOptimizer {

    private const val DEFAULT_TIMEOUT_MS = 8_000L

    data class RootStep(
        val id: String,
        val title: String,
        val command: String
    )

    data class StepResult(
        val step: RootStep,
        val success: Boolean,
        val exitCode: Int,
        val output: String,
        val error: String,
        val timedOut: Boolean = false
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
        val detail: String
    ) {
        val allGranted: Boolean
            get() = readClipboardAllowed &&
                sensitiveNotificationsAllowed &&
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
        listenerClassName: String = SmsNotificationListenerService::class.java.name
    ): List<RootStep> {
        val component = "$packageName/$listenerClassName"
        return listOf(
            RootStep(
                id = "read_clipboard",
                title = "READ_CLIPBOARD",
                command = "cmd appops set $packageName READ_CLIPBOARD allow"
            ),
            RootStep(
                id = "receive_sensitive_notifications",
                title = "RECEIVE_SENSITIVE_NOTIFICATIONS",
                command = "cmd appops set $packageName RECEIVE_SENSITIVE_NOTIFICATIONS allow"
            ),
            RootStep(
                id = "allow_listener",
                title = "NotificationListener",
                command = "cmd notification allow_listener $component"
            ),
            RootStep(
                id = "doze_whitelist",
                title = "Doze Whitelist",
                command = "dumpsys deviceidle whitelist +$packageName"
            )
        )
    }

    fun buildStatusCommands(packageName: String): Map<String, String> = mapOf(
        "read_clipboard" to "cmd appops get $packageName READ_CLIPBOARD",
        "receive_sensitive_notifications" to "cmd appops get $packageName RECEIVE_SENSITIVE_NOTIFICATIONS",
        "enabled_listeners" to "settings get secure enabled_notification_listeners",
        "doze_whitelist" to "dumpsys deviceidle whitelist"
    )

    suspend fun optimize(
        context: Context,
        runner: CommandRunner = defaultRunner,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): OptimizationResult = withContext(Dispatchers.IO) {
        optimizeSync(
            packageName = context.packageName,
            listenerClassName = SmsNotificationListenerService::class.java.name,
            runner = runner,
            timeoutMs = timeoutMs
        )
    }

    fun optimizeSync(
        packageName: String,
        listenerClassName: String = SmsNotificationListenerService::class.java.name,
        runner: CommandRunner = defaultRunner,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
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

        val steps = buildGrantCommands(packageName, listenerClassName)
        val results = ArrayList<StepResult>(steps.size)
        for (step in steps) {
            val res = runner.runSu(step.command, timeoutMs)
            val ok = !res.timedOut && !res.suMissing && res.exitCode == 0
            results.add(
                StepResult(
                    step = step,
                    success = ok,
                    exitCode = res.exitCode,
                    output = res.stdout.trim(),
                    error = res.stderr.trim(),
                    timedOut = res.timedOut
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
            if (failed.any { it.step.id == "receive_sensitive_notifications" }) {
                append(" Android 14 及以下无 RECEIVE_SENSITIVE_NOTIFICATIONS 权限可忽略该项；")
            }
            if (failed.any { it.step.id == "allow_listener" }) {
                append(" 请前往「系统设置 -> 通知使用权」手动开启 Privacy IME SMS OTP Reader；")
            }
            if (failed.any { it.step.id == "read_clipboard" || it.step.id == "doze_whitelist" }) {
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
            timeoutMs = timeoutMs
        )
    }

    fun checkStatusSync(
        packageName: String,
        listenerClassName: String = SmsNotificationListenerService::class.java.name,
        runner: CommandRunner = defaultRunner,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): RootStatus {
        val suCheck = runner.runSu("id", timeoutMs)
        val suOk = !suCheck.suMissing && !suCheck.timedOut && suCheck.exitCode == 0 && suCheck.stdout.contains("uid=0")
        if (!suOk) {
            return RootStatus(
                suAvailable = false,
                readClipboardAllowed = false,
                sensitiveNotificationsAllowed = false,
                notificationListenerEnabled = false,
                dozeWhitelisted = false,
                detail = "Root 不可用或未授权（请检查 Magisk / KernelSU / APatch）。"
            )
        }

        val cmds = buildStatusCommands(packageName)
        val clipRes = runner.runSu(cmds.getValue("read_clipboard"), timeoutMs)
        val sensRes = runner.runSu(cmds.getValue("receive_sensitive_notifications"), timeoutMs)
        val listenerRes = runner.runSu(cmds.getValue("enabled_listeners"), timeoutMs)
        val dozeRes = runner.runSu(cmds.getValue("doze_whitelist"), timeoutMs)

        val clipAllowed = clipRes.exitCode == 0 && clipRes.stdout.contains("allow", ignoreCase = true)
        val sensAllowed = sensRes.exitCode == 0 && sensRes.stdout.contains("allow", ignoreCase = true)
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
            appendLine("RECEIVE_SENSITIVE_NOTIFICATIONS: ${if (sensAllowed) "allow" else "未放行/低版本不适用"}")
            appendLine("NotificationListener: ${if (listenerAllowed) "已启用" else "未启用"}")
            append("Doze 白名单: ${if (dozeAllowed) "已加入" else "未加入"}")
        }

        return RootStatus(
            suAvailable = true,
            readClipboardAllowed = clipAllowed,
            sensitiveNotificationsAllowed = sensAllowed,
            notificationListenerEnabled = listenerAllowed,
            dozeWhitelisted = dozeAllowed,
            detail = detail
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

    private fun findSuBinary(): String? {
        val candidates = arrayOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/debug_ramdisk/su",
            "/su/bin/su"
        )
        return candidates.firstOrNull { File(it).canExecute() }
    }
}
