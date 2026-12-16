/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.root.RootClipboardDaemon
import org.fcitx.fcitx5.android.root.RootOptimizer
import org.fcitx.fcitx5.android.sms.SmsNotificationListenerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RootOptimizerTest {

    @Test
    fun findsSuBinaryInMagisk30SystemExtAndPath() {
        val systemExtPath = "/system_ext/bin/su"
        val foundSystemExt = RootOptimizer.findSuBinary(
            pathEnv = "/system/bin",
            canExecute = { f -> f.path.replace('\\', '/') == systemExtPath }
        )
        assertEquals(systemExtPath, foundSystemExt?.replace('\\', '/'))

        val customPathSu = "/custom/root/bin/su"
        val foundFromPath = RootOptimizer.findSuBinary(
            pathEnv = "/nope${File.pathSeparator}/custom/root/bin",
            canExecute = { f -> f.path.replace('\\', '/') == customPathSu }
        )
        assertEquals(customPathSu, foundFromPath?.replace('\\', '/'))

        val none = RootOptimizer.findSuBinary(
            pathEnv = "/bin",
            canExecute = { false }
        )
        assertNull(none)
    }

    @Test
    fun buildsExactCommandsForReleaseAndDebugAcrossApi31AndApi35() {
        val listener = SmsNotificationListenerService::class.java.name

        // API 35 (Android 15): includes RECEIVE_SENSITIVE_NOTIFICATIONS, --uid READ_CLIPBOARD, and MIUI 10008 before allow_listener
        val api35Cmds = RootOptimizer.buildGrantCommands("org.fcitx.fcitx5.android", listener, sdkInt = 35)
        assertEquals(
            listOf(
                "cmd appops set org.fcitx.fcitx5.android READ_CLIPBOARD allow",
                "cmd appops set --uid org.fcitx.fcitx5.android READ_CLIPBOARD allow",
                "cmd appops set org.fcitx.fcitx5.android RECEIVE_SENSITIVE_NOTIFICATIONS allow",
                "cmd appops set org.fcitx.fcitx5.android 10008 allow",
                "cmd notification allow_listener org.fcitx.fcitx5.android/org.fcitx.fcitx5.android.sms.SmsNotificationListenerService",
                "dumpsys deviceidle whitelist +org.fcitx.fcitx5.android"
            ),
            api35Cmds.map { it.command }
        )

        // API 31 (Android 12): omits RECEIVE_SENSITIVE_NOTIFICATIONS, keeps --uid READ_CLIPBOARD + MIUI 10008 (no --uid!)
        val debugApi31Cmds = RootOptimizer.buildGrantCommands("org.fcitx.fcitx5.android.debug", listener, sdkInt = 31)
        assertEquals(
            listOf(
                "cmd appops set org.fcitx.fcitx5.android.debug READ_CLIPBOARD allow",
                "cmd appops set --uid org.fcitx.fcitx5.android.debug READ_CLIPBOARD allow",
                "cmd appops set org.fcitx.fcitx5.android.debug 10008 allow",
                "cmd notification allow_listener org.fcitx.fcitx5.android.debug/org.fcitx.fcitx5.android.sms.SmsNotificationListenerService",
                "dumpsys deviceidle whitelist +org.fcitx.fcitx5.android.debug"
            ),
            debugApi31Cmds.map { it.command }
        )
        assertFalse(debugApi31Cmds.any { it.command.contains("--uid") && it.command.contains("10008") })
    }

    @Test
    fun optimizeHandlesApi31MiuiAndNonMiuiPlusApi35AndSuMissing() {
        val pkg = "org.fcitx.fcitx5.android.debug"
        val listener = SmsNotificationListenerService::class.java.name

        // 1. Android 12 (API 31) non-MIUI where `10008` returns exit 1 -> still succeeds, marks 10008 & API<35 skipped
        val executedApi31 = mutableListOf<String>()
        val api31Result = RootOptimizer.optimizeSync(
            packageName = pkg,
            listenerClassName = listener,
            sdkInt = 31,
            runner = { cmd, _ ->
                executedApi31.add(cmd)
                when {
                    cmd == "id" -> RootOptimizer.ExecResult(0, "uid=0(root) gid=0(root)", "")
                    cmd.contains("10008") -> RootOptimizer.ExecResult(1, "", "Unknown operation string: 10008")
                    else -> RootOptimizer.ExecResult(0, "", "")
                }
            }
        )
        assertTrue(api31Result.success)
        assertTrue(api31Result.suAvailable)
        assertFalse(executedApi31.any { it.contains("RECEIVE_SENSITIVE_NOTIFICATIONS") })
        assertTrue(api31Result.steps.first { it.step.id == "miui_autostart" }.skipped)
        assertTrue(api31Result.steps.first { it.step.id == "receive_sensitive_notifications" }.skipped)

        // 2. Android 12 (API 31) MIUI where `10008` succeeds before `allow_listener`
        val api31Miui = RootOptimizer.optimizeSync(
            packageName = pkg,
            listenerClassName = listener,
            sdkInt = 31,
            runner = { cmd, _ ->
                if (cmd == "id") RootOptimizer.ExecResult(0, "uid=0(root)", "")
                else RootOptimizer.ExecResult(0, "", "")
            }
        )
        assertTrue(api31Miui.success)
        assertFalse(api31Miui.steps.first { it.step.id == "miui_autostart" }.skipped)

        // 3. Android 15 (API 35) where RECEIVE_SENSITIVE_NOTIFICATIONS fails -> fails with cause + remediation
        val api35Fail = RootOptimizer.optimizeSync(
            packageName = pkg,
            listenerClassName = listener,
            sdkInt = 35,
            runner = { cmd, _ ->
                when {
                    cmd == "id" -> RootOptimizer.ExecResult(0, "uid=0(root)", "")
                    cmd.contains("RECEIVE_SENSITIVE_NOTIFICATIONS") ->
                        RootOptimizer.ExecResult(1, "", "SecurityException")
                    else -> RootOptimizer.ExecResult(0, "", "")
                }
            }
        )
        assertFalse(api35Fail.success)
        assertTrue(api35Fail.cause!!.contains("RECEIVE_SENSITIVE_NOTIFICATIONS"))

        // 4. su missing -> clear cause & remediation
        val noSu = RootOptimizer.optimizeSync(
            packageName = pkg,
            listenerClassName = listener,
            sdkInt = 31,
            runner = { _, _ ->
                RootOptimizer.ExecResult(-1, "", "su: not found", suMissing = true)
            }
        )
        assertFalse(noSu.success)
        assertFalse(noSu.suAvailable)
        assertNotNull(noSu.cause)
        assertNotNull(noSu.remediation)

        // 5. Status check on API 31 doesn't require RECEIVE_SENSITIVE_NOTIFICATIONS
        val status31 = RootOptimizer.checkStatusSync(
            packageName = pkg,
            listenerClassName = listener,
            sdkInt = 31,
            runner = { cmd, _ ->
                when {
                    cmd == "id" -> RootOptimizer.ExecResult(0, "uid=0(root)", "")
                    cmd.contains("READ_CLIPBOARD") -> RootOptimizer.ExecResult(0, "READ_CLIPBOARD: allow", "")
                    cmd.contains("enabled_notification_listeners") ->
                        RootOptimizer.ExecResult(0, "$pkg/$listener", "")
                    cmd.contains("deviceidle whitelist") ->
                        RootOptimizer.ExecResult(0, "system,com.android.shell,10123\nuser,$pkg,10234\n", "")
                    else -> RootOptimizer.ExecResult(1, "", "")
                }
            }
        )
        assertTrue(status31.allGranted)
        assertFalse(status31.sensitiveNotificationsRequired)

        // 6. Status check on API 35 requires RECEIVE_SENSITIVE_NOTIFICATIONS
        val status35 = RootOptimizer.checkStatusSync(
            packageName = pkg,
            listenerClassName = listener,
            sdkInt = 35,
            runner = { cmd, _ ->
                when {
                    cmd == "id" -> RootOptimizer.ExecResult(0, "uid=0(root)", "")
                    cmd.contains("READ_CLIPBOARD") -> RootOptimizer.ExecResult(0, "READ_CLIPBOARD: allow", "")
                    cmd.contains("RECEIVE_SENSITIVE_NOTIFICATIONS") ->
                        RootOptimizer.ExecResult(0, "RECEIVE_SENSITIVE_NOTIFICATIONS: allow", "")
                    cmd.contains("enabled_notification_listeners") ->
                        RootOptimizer.ExecResult(0, "$pkg/$listener", "")
                    cmd.contains("deviceidle whitelist") ->
                        RootOptimizer.ExecResult(0, "system,com.android.shell,10123\nuser,$pkg,10234\n", "")
                    else -> RootOptimizer.ExecResult(1, "", "")
                }
            }
        )
        assertTrue(status35.allGranted)
        assertTrue(status35.sensitiveNotificationsRequired)
    }

    @Test
    fun localSocketPeerValidationAllowsOnlyAppUidAndRoot() {
        val appUid = 10245
        assertTrue(RootClipboardDaemon.isAllowedPeerUid(appUid, appUid))
        assertTrue(RootClipboardDaemon.isAllowedPeerUid(0, appUid))
        assertFalse(RootClipboardDaemon.isAllowedPeerUid(10999, appUid))
        assertFalse(RootClipboardDaemon.isAllowedPeerUid(2000, appUid))
        assertFalse(RootClipboardDaemon.isAllowedPeerUid(-1, appUid))
    }
}
