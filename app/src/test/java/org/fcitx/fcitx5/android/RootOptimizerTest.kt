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
import org.junit.Assert.assertTrue
import org.junit.Test

class RootOptimizerTest {

    @Test
    fun buildsExactCommandsForReleaseAndDebugPackages() {
        val listener = SmsNotificationListenerService::class.java.name
        val releaseCmds = RootOptimizer.buildGrantCommands("org.fcitx.fcitx5.android", listener)
        assertEquals(4, releaseCmds.size)
        assertEquals("cmd appops set org.fcitx.fcitx5.android READ_CLIPBOARD allow", releaseCmds[0].command)
        assertEquals("cmd appops set org.fcitx.fcitx5.android RECEIVE_SENSITIVE_NOTIFICATIONS allow", releaseCmds[1].command)
        assertEquals(
            "cmd notification allow_listener org.fcitx.fcitx5.android/org.fcitx.fcitx5.android.sms.SmsNotificationListenerService",
            releaseCmds[2].command
        )
        assertEquals("dumpsys deviceidle whitelist +org.fcitx.fcitx5.android", releaseCmds[3].command)

        val debugCmds = RootOptimizer.buildGrantCommands("org.fcitx.fcitx5.android.debug", listener)
        assertEquals("cmd appops set org.fcitx.fcitx5.android.debug READ_CLIPBOARD allow", debugCmds[0].command)
        assertEquals(
            "cmd notification allow_listener org.fcitx.fcitx5.android.debug/org.fcitx.fcitx5.android.sms.SmsNotificationListenerService",
            debugCmds[2].command
        )
        assertEquals("dumpsys deviceidle whitelist +org.fcitx.fcitx5.android.debug", debugCmds[3].command)
    }

    @Test
    fun optimizeAndStatusCheckHandleSuccessFailureAndSuMissing() {
        val pkg = "org.fcitx.fcitx5.android.debug"
        val listener = SmsNotificationListenerService::class.java.name

        // 1. Success path
        val successResult = RootOptimizer.optimizeSync(
            packageName = pkg,
            listenerClassName = listener,
            runner = { cmd, _ ->
                if (cmd == "id") RootOptimizer.ExecResult(0, "uid=0(root) gid=0(root)", "")
                else RootOptimizer.ExecResult(0, "", "")
            }
        )
        assertTrue(successResult.success)
        assertTrue(successResult.suAvailable)
        assertEquals(4, successResult.steps.size)

        // 2. su missing -> clear cause & remediation
        val noSu = RootOptimizer.optimizeSync(
            packageName = pkg,
            listenerClassName = listener,
            runner = { _, _ ->
                RootOptimizer.ExecResult(-1, "", "su: not found", suMissing = true)
            }
        )
        assertFalse(noSu.success)
        assertFalse(noSu.suAvailable)
        assertNotNull(noSu.cause)
        assertNotNull(noSu.remediation)

        // 3. Partial command failure -> cause & remediation populated
        val partialFail = RootOptimizer.optimizeSync(
            packageName = pkg,
            listenerClassName = listener,
            runner = { cmd, _ ->
                when {
                    cmd == "id" -> RootOptimizer.ExecResult(0, "uid=0(root)", "")
                    cmd.contains("RECEIVE_SENSITIVE_NOTIFICATIONS") ->
                        RootOptimizer.ExecResult(1, "", "Unknown operation RECEIVE_SENSITIVE_NOTIFICATIONS")
                    else -> RootOptimizer.ExecResult(0, "", "")
                }
            }
        )
        assertFalse(partialFail.success)
        assertTrue(partialFail.suAvailable)
        assertTrue(partialFail.cause!!.contains("RECEIVE_SENSITIVE_NOTIFICATIONS"))
        assertTrue(partialFail.remediation!!.isNotBlank())

        // 4. Status query parsing
        val status = RootOptimizer.checkStatusSync(
            packageName = pkg,
            listenerClassName = listener,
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
        assertTrue(status.allGranted)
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
