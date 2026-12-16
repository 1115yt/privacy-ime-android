/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.quickphrase

import android.app.AlertDialog
import android.content.ClipData
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.data.quickphrase.QuickPhraseRecord
import org.fcitx.fcitx5.android.data.quickphrase.QuickPhraseRepository
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.wm.InputWindow
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.utils.clipboardManager
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import splitties.views.setPaddingDp

class QuickPhraseWindow : InputWindow.ExtendedInputWindow<QuickPhraseWindow>() {

    private val service: FcitxInputMethodService by manager.inputMethodService()
    private val fcitx: FcitxConnection by manager.fcitx()
    private val windowManager: InputWindowManager by manager.must()
    private val theme by manager.theme()

    private val entryRadius by ThemeManager.prefs.clipboardEntryRadius

    private var selectedGroup: String? = null
    private var currentQuery: String = ""

    private val adapter: QuickPhraseAdapter by lazy {
        object : QuickPhraseAdapter(theme, context.dp(entryRadius.toFloat())) {
            override fun onCommit(record: QuickPhraseRecord) {
                service.commitText(record.phrase)
                windowManager.attachWindow(KeyboardWindow)
            }

            override fun onEdit(record: QuickPhraseRecord) {
                showAddOrEditDialog(record)
            }

            override fun onDelete(record: QuickPhraseRecord) {
                service.lifecycleScope.launch {
                    val fcitxApi = withTimeoutOrNull(2000L) {
                        runCatching { fcitx.runOnReady { this } }.getOrNull()
                    }
                    QuickPhraseRepository.delete(context, record.id, fcitxApi)
                    reloadList()
                }
            }
        }
    }

    private val ui by lazy {
        QuickPhraseUi(context, theme).apply {
            recyclerView.adapter = this@QuickPhraseWindow.adapter
            onGroupSelected = { group ->
                selectedGroup = group
                reloadList()
            }
            onQueryChanged = { query ->
                currentQuery = query
                reloadList()
            }
            addButton.setOnClickListener {
                showAddOrEditDialog(null)
            }
            importButton.setOnClickListener {
                showImportJsonDialog()
            }
            exportButton.setOnClickListener {
                exportJsonToClipboard()
            }
        }
    }

    override val title: String by lazy {
        context.getString(R.string.quickphrase)
    }

    override fun onCreateView(): View = ui.root

    override fun onCreateBarExtension(): View = ui.extension

    override fun onAttached() {
        QuickPhraseRepository.init(context)
        reloadList()
    }

    override fun onDetached() {
        adapter.onDetached()
    }

    private fun reloadList() {
        service.lifecycleScope.launch {
            val (groups, items) = withContext(Dispatchers.IO) {
                QuickPhraseRepository.listGroups(context) to
                    QuickPhraseRepository.listActive(context, selectedGroup, currentQuery)
            }
            if (selectedGroup != null && selectedGroup !in groups) {
                selectedGroup = null
            }
            ui.updateGroups(groups, selectedGroup)
            adapter.submitList(items)
            ui.setEmptyState(items.isEmpty())
        }
    }

    private fun showAddOrEditDialog(existing: QuickPhraseRecord?) {
        val groupInput = EditText(context).apply {
            hint = context.getString(R.string.quickphrase_group)
            isSingleLine = true
            setText(existing?.group ?: selectedGroup ?: context.getString(R.string.quickphrase_group_default))
        }
        val codeInput = EditText(context).apply {
            hint = context.getString(R.string.quickphrase_code_hint)
            isSingleLine = true
            setText(existing?.code ?: "")
        }
        val phraseInput = EditText(context).apply {
            hint = context.getString(R.string.quickphrase_phrase_hint)
            minLines = 2
            maxLines = 5
            setText(existing?.phrase ?: "")
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingDp(16, 8, 16, 8)
            addView(groupInput)
            addView(codeInput)
            addView(phraseInput)
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(if (existing == null) R.string.add else R.string.edit)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val phrase = phraseInput.text.toString()
                if (phrase.isBlank()) return@setPositiveButton
                val group = groupInput.text.toString().trim().ifEmpty { "默认" }
                val code = codeInput.text.toString().trim()
                service.lifecycleScope.launch {
                    val fcitxApi = withTimeoutOrNull(2000L) {
                        runCatching { fcitx.runOnReady { this } }.getOrNull()
                    }
                    QuickPhraseRepository.upsert(
                        context = context,
                        group = group,
                        code = code,
                        phrase = phrase,
                        id = existing?.id,
                        fcitx = fcitxApi
                    )
                    reloadList()
                }
            }
            .create()
        service.showDialog(dialog)
    }

    private fun exportJsonToClipboard() {
        service.lifecycleScope.launch {
            val raw = withContext(Dispatchers.IO) {
                QuickPhraseRepository.exportJson(context, includeDeleted = false)
            }
            try {
                context.clipboardManager.setPrimaryClip(
                    ClipData.newPlainText("quickphrases", raw)
                )
                Toast.makeText(context, R.string.quickphrase_exported_clipboard, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
    }

    private fun showImportJsonDialog() {
        val clipText = try {
            context.clipboardManager.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
        val jsonInput = EditText(context).apply {
            hint = "{\"version\":1,\"entries\":[...]}"
            minLines = 4
            maxLines = 8
            if (clipText.trimStart().startsWith("{")) {
                setText(clipText)
            }
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingDp(16, 8, 16, 8)
            addView(jsonInput)
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.quickphrase_import_json)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.import_) { _, _ ->
                val raw = jsonInput.text.toString()
                service.lifecycleScope.launch {
                    try {
                        val fcitxApi = withTimeoutOrNull(2000L) {
                        runCatching { fcitx.runOnReady { this } }.getOrNull()
                    }
                        val count = withContext(Dispatchers.IO) {
                            QuickPhraseRepository.importJson(context, raw, fcitxApi)
                        }
                        Toast.makeText(
                            context,
                            context.getString(R.string.quickphrase_imported_count, count),
                            Toast.LENGTH_SHORT
                        ).show()
                        reloadList()
                    } catch (_: Exception) {
                        Toast.makeText(context, R.string.quickphrase_invalid_json, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .create()
        service.showDialog(dialog)
    }
}
