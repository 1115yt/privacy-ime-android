/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.EditText
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.lexicon.LexiconSyncManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.quickphrase.QuickPhraseRepository
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.root.RootClipboardDaemon
import org.fcitx.fcitx5.android.root.RootOptimizer
import org.fcitx.fcitx5.android.sync.SyncService
import org.fcitx.fcitx5.android.sync.SyncTransportManager
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.MainViewModel
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.iso8601UTCDateTime
import org.fcitx.fcitx5.android.utils.toast
import org.fcitx.fcitx5.android.voice.SherpaOnnxEngine
import org.fcitx.fcitx5.android.voice.VoiceAudioCodec

class PrivacySyncSettingsFragment : PaddingPreferenceFragment() {

    private val viewModel: MainViewModel by activityViewModels()

    private lateinit var micPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var importQuickPhraseLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var exportQuickPhraseLauncher: ActivityResultLauncher<String>

    private var micPref: Preference? = null
    private var modelPref: Preference? = null
    private var rootStatusPref: Preference? = null
    private var syncStatusPref: Preference? = null
    private var passphrasePref: Preference? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        micPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            refreshDynamicSummaries()
            if (granted) {
                requireContext().toast("已授予麦克风录音权限")
            } else {
                requireContext().toast("未授予麦克风权限，无法使用语音转文字")
            }
        }
        importQuickPhraseLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = requireContext()
            lifecycleScope.launch {
                try {
                    val raw = withContext(Dispatchers.IO) {
                        ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                            ?: error("无法读取所选文件")
                    }
                    val fcitxApi = withTimeoutOrNull(1500L) {
                        runCatching { viewModel.fcitx.runOnReady { this } }.getOrNull()
                    }
                    val count = withContext(Dispatchers.IO) {
                        QuickPhraseRepository.importJson(ctx, raw, fcitxApi)
                    }
                    ctx.toast(getString(R.string.quickphrase_imported_count, count))
                } catch (e: Exception) {
                    ctx.toast(e.message ?: getString(R.string.quickphrase_invalid_json))
                }
            }
        }
        exportQuickPhraseLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = requireContext()
            lifecycleScope.launch {
                try {
                    val json = withContext(Dispatchers.IO) {
                        QuickPhraseRepository.exportJson(ctx, includeDeleted = false)
                    }
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                            it.write(json)
                        } ?: error("无法写入目标文件")
                    }
                    ctx.toast(R.string.done)
                } catch (e: Exception) {
                    ctx.toast(e.message ?: "导出失败")
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDynamicSummaries()
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = requireContext()
        val prefs = AppPrefs.getInstance()
        val syncPrefs = prefs.sync
        val voicePrefs = prefs.voice
        val rootPrefs = prefs.root
        val themePrefs = ThemeManager.prefs

        SyncService.init(ctx)
        RootClipboardDaemon.init(ctx)

        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            addCategory(R.string.sync) {
                lateinit var relayUrlPref: EditTextPreference
                lateinit var tlsPinPref: EditTextPreference
                lateinit var kdfPref: ListPreference

                val enableSwitch = SwitchPreferenceCompat(ctx).apply {
                    key = syncPrefs.enableSync.key
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.enable_sync)
                    setSummary(R.string.enable_sync_summary)
                    setDefaultValue(false)
                    isChecked = syncPrefs.enableSync.getValue()
                    setOnPreferenceChangeListener { _, newValue ->
                        val enabled = newValue as Boolean
                        syncPrefs.enableSync.setValue(enabled)
                        relayUrlPref.isEnabled = enabled
                        tlsPinPref.isEnabled = enabled
                        kdfPref.isEnabled = enabled
                        SyncService.evaluateState()
                        syncStatusPref?.summary = formatSyncStatus()
                        true
                    }
                }
                addPreference(enableSwitch)

                syncStatusPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.sync_status_title)
                    summary = formatSyncStatus()
                    setOnPreferenceClickListener {
                        SyncService.evaluateState()
                        summary = formatSyncStatus()
                        true
                    }
                }
                addPreference(syncStatusPref!!)

                relayUrlPref = EditTextPreference(ctx).apply {
                    key = syncPrefs.relayUrl.key
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.sync_relay_url)
                    setDialogTitle(R.string.sync_relay_url)
                    text = syncPrefs.relayUrl.getValue()
                    isEnabled = syncPrefs.enableSync.getValue()
                    summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                    setOnBindEditTextListener { editText ->
                        editText.isSingleLine = true
                        editText.hint = "wss://your-relay.example.com/ws"
                        editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    }
                    setOnPreferenceChangeListener { _, newValue ->
                        syncPrefs.relayUrl.setValue((newValue as String).trim())
                        SyncService.evaluateState()
                        true
                    }
                }
                addPreference(relayUrlPref)

                tlsPinPref = EditTextPreference(ctx).apply {
                    key = syncPrefs.tlsPinSha256.key
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.sync_tls_pin)
                    setDialogTitle(R.string.sync_tls_pin)
                    text = syncPrefs.tlsPinSha256.getValue()
                    isEnabled = syncPrefs.enableSync.getValue()
                    summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                    setOnBindEditTextListener { editText ->
                        editText.isSingleLine = true
                        editText.hint = "64-char hex or sha256/base64"
                    }
                    setOnPreferenceChangeListener { _, newValue ->
                        val rawPin = (newValue as String).trim()
                        if (!isValidTlsPinSha256(rawPin)) {
                            ctx.toast("TLS SPKI Pin 格式无效：请留空、输入 64 位十六进制 SHA-256，或 44 位 Base64（可选 sha256/ 前缀）")
                            false
                        } else {
                            syncPrefs.tlsPinSha256.setValue(rawPin)
                            SyncService.evaluateState()
                            true
                        }
                    }
                }
                addPreference(tlsPinPref)

                kdfPref = ListPreference(ctx).apply {
                    key = syncPrefs.kdfMode.key
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.sync_kdf_mode)
                    setDialogTitle(R.string.sync_kdf_mode)
                    entries = AppPrefs.KdfMode.entries.map { getString(it.stringRes) }.toTypedArray()
                    entryValues = AppPrefs.KdfMode.entries.map { it.name }.toTypedArray()
                    value = syncPrefs.kdfMode.getValue().name
                    isEnabled = syncPrefs.enableSync.getValue()
                    summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                    setOnPreferenceChangeListener { _, newValue ->
                        val mode = runCatching { AppPrefs.KdfMode.valueOf(newValue as String) }
                            .getOrDefault(AppPrefs.KdfMode.Argon2id)
                        syncPrefs.kdfMode.setValue(mode)
                        SyncService.evaluateState()
                        true
                    }
                }
                addPreference(kdfPref)

                passphrasePref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.sync_passphrase)
                    summary = formatPassphraseSummary()
                    setOnPreferenceClickListener {
                        showPassphraseDialog()
                        true
                    }
                }
                addPreference(passphrasePref!!)

                addPreference(R.string.sync_now) {
                    if (!syncPrefs.enableSync.getValue()) {
                        ctx.toast("请先开启「启用同步」开关")
                    } else {
                        lifecycleScope.launch {
                            val fcitxApi = withTimeoutOrNull(1500L) {
                                runCatching { viewModel.fcitx.runOnReady { this } }.getOrNull()
                            }
                            SyncService.syncNow(fcitxApi)
                            ctx.toast("已触发同步")
                        }
                    }
                }
            }

            addCategory(R.string.root_category) {
                addPreference(R.string.root_one_click_optimize, R.string.root_one_click_optimize_summary) {
                    runRootOptimize()
                }
                rootStatusPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.root_status_check)
                    summary = "点击检查 Root 授权与系统权限状态"
                    setOnPreferenceClickListener {
                        refreshRootStatus(showDialog = true)
                        true
                    }
                }
                addPreference(rootStatusPref!!)

                val rootDaemonSwitch = SwitchPreferenceCompat(ctx).apply {
                    key = rootPrefs.rootClipboardDaemon.key
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.root_clipboard_daemon)
                    setSummary(R.string.root_clipboard_daemon_summary)
                    isChecked = rootPrefs.rootClipboardDaemon.getValue()
                    setOnPreferenceChangeListener { _, newValue ->
                        val enabled = newValue as Boolean
                        rootPrefs.rootClipboardDaemon.setValue(enabled)
                        if (enabled) RootClipboardDaemon.start() else RootClipboardDaemon.stop()
                        true
                    }
                }
                addPreference(rootDaemonSwitch)

                addPreference("打开系统「通知使用权」设置", "可手动检查或开启「${getString(R.string.sms_otp_listener_label)}」") {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }.onFailure {
                        ctx.toast("无法打开系统通知使用权页面")
                    }
                }
            }

            addCategory(R.string.voice_category) {
                modelPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.voice_model_status)
                    summary = formatModelStatus()
                    setOnPreferenceClickListener {
                        val status = SherpaOnnxEngine.inspectModelStatus(ctx)
                        val msg = when (status) {
                            is SherpaOnnxEngine.ModelStatus.Ready ->
                                "已就绪 (${status.kind.name})\n模型: ${status.modelFile.absolutePath}\n词表: ${status.tokensFile.absolutePath}"
                            is SherpaOnnxEngine.ModelStatus.Missing ->
                                "${status.message}\n\n支持 SenseVoice 或 Paraformer 的 int8 ONNX 模型文件（model.int8.onnx + tokens.txt）。"
                        }
                        AlertDialog.Builder(ctx)
                            .setTitle(R.string.voice_model_status)
                            .setMessage(msg)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                        true
                    }
                }
                addPreference(modelPref!!)

                micPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.voice_mic_permission)
                    summary = formatMicPermission()
                    setOnPreferenceClickListener {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        true
                    }
                }
                addPreference(micPref!!)

                lateinit var privateUrlPref: EditTextPreference
                val usePrivateSwitch = SwitchPreferenceCompat(ctx).apply {
                    key = voicePrefs.usePrivateAsr.key
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.voice_use_private_asr)
                    setSummary(R.string.voice_use_private_asr_summary)
                    isChecked = voicePrefs.usePrivateAsr.getValue()
                    setOnPreferenceChangeListener { _, newValue ->
                        val enabled = newValue as Boolean
                        voicePrefs.usePrivateAsr.setValue(enabled)
                        privateUrlPref.isEnabled = enabled
                        true
                    }
                }
                addPreference(usePrivateSwitch)

                privateUrlPref = EditTextPreference(ctx).apply {
                    key = voicePrefs.privateAsrUrl.key
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.voice_private_asr_url)
                    setDialogTitle(R.string.voice_private_asr_url)
                    text = voicePrefs.privateAsrUrl.getValue()
                    isEnabled = voicePrefs.usePrivateAsr.getValue()
                    summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                    setOnBindEditTextListener { editText ->
                        editText.isSingleLine = true
                        editText.hint = "https://asr.example.com/transcribe"
                        editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    }
                    setOnPreferenceChangeListener { _, newValue ->
                        val url = (newValue as String).trim()
                        if (url.isNotEmpty() && !VoiceAudioCodec.isValidPrivateHttpsUrl(url)) {
                            ctx.toast(R.string.voice_private_url_invalid)
                            false
                        } else {
                            voicePrefs.privateAsrUrl.setValue(url)
                            true
                        }
                    }
                }
                addPreference(privateUrlPref)
            }

            addCategory(R.string.tools_lexicon_quickphrase) {
                addPreference(R.string.quickphrase_backup_import) {
                    importQuickPhraseLauncher.launch(arrayOf("application/json", "*/*"))
                }
                addPreference(R.string.quickphrase_backup_export) {
                    exportQuickPhraseLauncher.launch(
                        "privacy_ime_quickphrases_${iso8601UTCDateTime(System.currentTimeMillis())}.json"
                    )
                }
                addPreference(R.string.lexicon_manual_sync) {
                    lifecycleScope.launch {
                        val deviceId = syncPrefs.getOrCreateDeviceId(ctx)
                        val fcitxApi = withTimeoutOrNull(1500L) {
                            runCatching { viewModel.fcitx.runOnReady { this } }.getOrNull()
                        }
                        val delta = withContext(Dispatchers.IO) {
                            LexiconSyncManager.exportLocalDelta(ctx, deviceId, fcitxApi)
                        }
                        if (syncPrefs.enableSync.getValue()) {
                            SyncTransportManager.broadcastLexiconDelta(delta)
                            ctx.toast("已导出并同步 ${delta.entries.size} 条个人词库")
                        } else {
                            ctx.toast("已本地导出 ${delta.entries.size} 条个人词库（同步开关已关闭，未发送网络请求）")
                        }
                    }
                }
                val debugOverlaySwitch = SwitchPreferenceCompat(ctx).apply {
                    key = themePrefs.wechatDebugOverlay.key
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.wechat_debug_overlay)
                    isChecked = themePrefs.wechatDebugOverlay.getValue()
                    setOnPreferenceChangeListener { _, newValue ->
                        themePrefs.wechatDebugOverlay.setValue(newValue as Boolean)
                        true
                    }
                }
                addPreference(debugOverlaySwitch)
            }
        }
        refreshDynamicSummaries()
    }

    override fun onStop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            AppPrefs.getInstance().syncToDeviceEncryptedStorage()
        }
        super.onStop()
    }

    private fun refreshDynamicSummaries() {
        micPref?.summary = formatMicPermission()
        modelPref?.summary = formatModelStatus()
        syncStatusPref?.summary = formatSyncStatus()
        passphrasePref?.summary = formatPassphraseSummary()
    }

    private fun formatSyncStatus(): String {
        val enabled = AppPrefs.getInstance().sync.enableSync.getValue()
        return if (!enabled) {
            "已关闭（0 字节外网流量）"
        } else {
            "已开启 — 当前链路: ${SyncTransportManager.linkMode.name}"
        }
    }

    private fun formatPassphraseSummary(): String {
        val ctx = context ?: return ""
        val hasPass = AppPrefs.getInstance().sync.getPassphrase(ctx).isNotBlank()
        return getString(if (hasPass) R.string.sync_passphrase_set else R.string.sync_passphrase_unset)
    }

    private fun formatMicPermission(): String {
        val ctx = context ?: return ""
        val granted = ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        return if (granted) "已授权" else "未授权（点击授予录音权限）"
    }

    private fun formatModelStatus(): String {
        val ctx = context ?: return ""
        return when (val status = SherpaOnnxEngine.inspectModelStatus(ctx)) {
            is SherpaOnnxEngine.ModelStatus.Ready ->
                "已就绪 (${status.kind.name}) — ${status.modelFile.name}"
            is SherpaOnnxEngine.ModelStatus.Missing ->
                "未检测到模型 — 目标目录: ${status.expectedRootDir.absolutePath}"
        }
    }

    private fun showPassphraseDialog() {
        val ctx = requireContext()
        val syncPrefs = AppPrefs.getInstance().sync
        val input = EditText(ctx).apply {
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(syncPrefs.getPassphrase(ctx))
            hint = "与 Windows 伴侣一致的端到端加密口令"
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.sync_passphrase)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val value = input.text.toString()
                syncPrefs.setPassphrase(ctx, value)
                passphrasePref?.summary = formatPassphraseSummary()
                SyncService.evaluateState()
            }
            .show()
    }

    private fun runRootOptimize() {
        val ctx = requireContext()
        rootStatusPref?.summary = "正在执行 Root 授权..."
        lifecycleScope.launch {
            val result = RootOptimizer.optimize(ctx)
            val msg = if (result.success) {
                buildString {
                    appendLine("所有 Root 权限优化已成功应用：")
                    result.steps.forEach { step ->
                        val state = if (step.skipped) step.output.ifBlank { "已跳过" } else "成功"
                        appendLine("• ${step.step.title}: $state")
                    }
                }
            } else {
                buildString {
                    appendLine("原因：${result.cause ?: "未知错误"}")
                    appendLine()
                    appendLine("修复建议：${result.remediation ?: "请检查 Root 授权后重试"}")
                    if (result.steps.isNotEmpty()) {
                        appendLine()
                        result.steps.forEach { step ->
                            val state = when {
                                step.skipped -> step.output.ifBlank { "已跳过" }
                                step.success -> "成功"
                                else -> "失败 (exit=${step.exitCode})"
                            }
                            appendLine("• ${step.step.title}: $state")
                        }
                    }
                }
            }
            refreshRootStatus(showDialog = false)
            AlertDialog.Builder(ctx)
                .setTitle(if (result.success) "Root 优化完成" else "Root 优化未完全成功")
                .setMessage(msg)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun refreshRootStatus(showDialog: Boolean) {
        val ctx = context ?: return
        lifecycleScope.launch {
            val status = RootOptimizer.checkStatus(ctx)
            val sensLabel = when {
                !status.sensitiveNotificationsRequired -> "N/A"
                status.sensitiveNotificationsAllowed -> "✓"
                else -> "✗"
            }
            rootStatusPref?.summary = if (status.suAvailable) {
                "SU 已授权 | 剪贴板:${if (status.readClipboardAllowed) "✓" else "✗"} " +
                    "敏感通知:$sensLabel " +
                    "通知监听:${if (status.notificationListenerEnabled) "✓" else "✗"} " +
                    "Doze:${if (status.dozeWhitelisted) "✓" else "✗"}"
            } else {
                status.detail
            }
            if (showDialog) {
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.root_status_check)
                    .setMessage(status.detail)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    companion object {
        internal fun isValidTlsPinSha256(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return true
            val body = trimmed.removePrefix("sha256/").removePrefix("SHA256/")
            if (body.length == 64 && body.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                return true
            }
            if (body.length == 44 && body.none { it.isWhitespace() }) {
                val decoded = try {
                    android.util.Base64.decode(body, android.util.Base64.DEFAULT)
                } catch (_: IllegalArgumentException) {
                    return false
                }
                return decoded.size == 32
            }
            return false
        }
    }
}
