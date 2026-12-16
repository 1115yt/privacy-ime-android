/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import androidx.annotation.Keep
import androidx.core.view.allViews
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.core.KeyState
import org.fcitx.fcitx5.android.core.KeyStates
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.popup.PopupAction
import splitties.views.imageResource

@SuppressLint("ViewConstructor")
class TextKeyboard(
    context: Context,
    theme: Theme
) : BaseKeyboard(
    context,
    theme,
    if (ThemeManager.isWeChatOneToOneActive(theme)) WeChatLayout else Layout,
    wechatRowSpecs = if (ThemeManager.isWeChatOneToOneActive(theme)) WeChatLayoutSpec.Rows else null
) {

    enum class CapsState { None, Once, Lock }

    companion object {
        const val Name = "Text"

        val Layout: List<List<KeyDef>> = listOf(
            listOf(
                AlphabetKey("Q", "1"),
                AlphabetKey("W", "2"),
                AlphabetKey("E", "3"),
                AlphabetKey("R", "4"),
                AlphabetKey("T", "5"),
                AlphabetKey("Y", "6"),
                AlphabetKey("U", "7"),
                AlphabetKey("I", "8"),
                AlphabetKey("O", "9"),
                AlphabetKey("P", "0")
            ),
            listOf(
                AlphabetKey("A", "@"),
                AlphabetKey("S", "*"),
                AlphabetKey("D", "+"),
                AlphabetKey("F", "-"),
                AlphabetKey("G", "="),
                AlphabetKey("H", "/"),
                AlphabetKey("J", "#"),
                AlphabetKey("K", "("),
                AlphabetKey("L", ")")
            ),
            listOf(
                CapsKey(),
                AlphabetKey("Z", "'"),
                AlphabetKey("X", ":"),
                AlphabetKey("C", "\""),
                AlphabetKey("V", "?"),
                AlphabetKey("B", "!"),
                AlphabetKey("N", "~"),
                AlphabetKey("M", "\\"),
                BackspaceKey()
            ),
            listOf(
                LayoutSwitchKey("?123", ""),
                CommaKey(0.1f, KeyDef.Appearance.Variant.Alternative),
                LanguageKey(),
                SpaceKey(),
                SymbolKey(".", 0.1f, KeyDef.Appearance.Variant.Alternative),
                ReturnKey()
            )
        )

        val WeChatLayout: List<List<KeyDef>> = listOf(
            WeChatLayoutSpec.Row1SubLabels.map { (ch, sub) ->
                WeChatAlphabetKey(ch, sub, 0.087f)
            },
            WeChatLayoutSpec.Row2SubLabels.map { (ch, sub) ->
                WeChatAlphabetKey(ch, sub, 0.087f)
            },
            listOf(WeChatCapsKey(0.122f)) +
                WeChatLayoutSpec.Row3SubLabels.map { (ch, sub) ->
                    WeChatAlphabetKey(ch, sub, 0.087f)
                } +
                listOf(WeChatBackspaceKey(0.122f)),
            listOf(
                WeChatLayoutSwitchKey("123", "", 0.136f),
                WeChatEmojiKey(0.089f),
                WeChatDotKey(0.084f),
                WeChatSpaceKey(0.311f),
                WeChatLangKey(0.098f),
                WeChatReturnKey(0.204f)
            )
        )
    }

    val caps: ImageKeyView by lazy { findViewById(R.id.button_caps) }
    val backspace: ImageKeyView by lazy { findViewById(R.id.button_backspace) }
    val quickphrase: ImageKeyView by lazy { findViewById(R.id.button_quickphrase) }
    val lang: KeyView by lazy { findViewById(R.id.button_lang) }
    val space: KeyView by lazy { findViewById(R.id.button_space) }
    val `return`: KeyView by lazy { findViewById(R.id.button_return) }

    private val showLangSwitchKey = AppPrefs.getInstance().keyboard.showLangSwitchKey

    @Keep
    private val showLangSwitchKeyListener = ManagedPreference.OnChangeListener<Boolean> { _, v ->
        updateLangSwitchKey(v)
    }

    private val keepLettersUppercase by AppPrefs.getInstance().keyboard.keepLettersUppercase

    init {
        updateLangSwitchKey(showLangSwitchKey.getValue())
        showLangSwitchKey.registerOnChangeListener(showLangSwitchKeyListener)
    }

    private val textKeys: List<TextKeyView> by lazy {
        allViews.filterIsInstance(TextKeyView::class.java).toList()
    }

    private var capsState: CapsState = CapsState.None

    private fun transformAlphabet(c: String): String {
        return when (capsState) {
            CapsState.None -> c.lowercase()
            else -> c.uppercase()
        }
    }

    private var punctuationMapping: Map<String, String> = mapOf()
    private fun transformPunctuation(p: String) = punctuationMapping.getOrDefault(p, p)

    override fun onAction(action: KeyAction, source: KeyActionListener.Source) {
        var transformed = action
        when (action) {
            is KeyAction.FcitxKeyAction -> {
                if (!WeChatLayoutSpec.isAsciiPrintable(action.act)) {
                    transformed = KeyAction.CommitAction(action.act)
                } else when (source) {
                    KeyActionListener.Source.Keyboard -> {
                        when (capsState) {
                            CapsState.None -> {
                                transformed = action.copy(act = action.act.lowercase())
                            }
                            CapsState.Once -> {
                                transformed = action.copy(
                                    act = action.act.uppercase(),
                                    states = KeyStates(KeyState.Virtual, KeyState.Shift)
                                )
                                switchCapsState()
                            }
                            CapsState.Lock -> {
                                transformed = action.copy(
                                    act = action.act.uppercase(),
                                    states = KeyStates(KeyState.Virtual, KeyState.CapsLock)
                                )
                            }
                        }
                    }
                    KeyActionListener.Source.Popup -> {
                        if (capsState == CapsState.Once) {
                            switchCapsState()
                        }
                    }
                }
            }
            is KeyAction.CapsAction -> switchCapsState(action.lock)
            else -> {}
        }
        super.onAction(transformed, source)
    }

    override fun onAttach() {
        capsState = CapsState.None
        updateCapsButtonIcon()
        updateAlphabetKeys()
    }

    override fun onReturnDrawableUpdate(returnDrawable: Int) {
        when (val r = `return`) {
            is ImageKeyView -> r.img.imageResource = returnDrawable
            is TextKeyView -> {
                val labelRes = when (returnDrawable) {
                    R.drawable.ic_baseline_arrow_forward_24 -> R.string.wechat_return_go
                    R.drawable.ic_baseline_search_24 -> R.string.wechat_return_search
                    R.drawable.ic_baseline_send_24 -> R.string.wechat_return_send
                    R.drawable.ic_baseline_done_24 -> R.string.wechat_return_done
                    R.drawable.ic_baseline_keyboard_tab_24 -> R.string.wechat_return_next
                    R.drawable.ic_baseline_keyboard_tab_reverse_24 -> R.string.wechat_return_prev
                    else -> R.string.wechat_return_newline
                }
                r.mainText.text = context.getString(labelRes)
            }
        }
    }

    override fun onPunctuationUpdate(mapping: Map<String, String>) {
        punctuationMapping = mapping
        updatePunctuationKeys()
    }

    override fun onInputMethodUpdate(ime: InputMethodEntry) {
        if (isWeChatOneToOne) {
            val isChinese = ime.uniqueName != "keyboard-us" &&
                (ime.languageCode.isEmpty() || ime.languageCode.startsWith("zh"))
            (lang as? TextKeyView)?.updateWeChatLangState(isChinese)
        } else {
            (space as? TextKeyView)?.mainText?.text = buildString {
                append(ime.displayName)
                ime.subMode.run { label.ifEmpty { name.ifEmpty { null } } }?.let { append(" ($it)") }
            }
        }
        if (capsState != CapsState.None) {
            switchCapsState()
        }
    }

    private fun transformPopupPreview(c: String): String {
        if (c.length != 1) return c
        if (c[0].isLetter()) return transformAlphabet(c)
        return transformPunctuation(c)
    }

    override fun onPopupAction(action: PopupAction) {
        val newAction = when (action) {
            is PopupAction.PreviewAction -> action.copy(content = transformPopupPreview(action.content))
            is PopupAction.PreviewUpdateAction -> action.copy(content = transformPopupPreview(action.content))
            is PopupAction.ShowKeyboardAction -> {
                when (action.keyboard) {
                    is KeyDef.Popup.Keyboard.Preset -> {
                        val label = action.keyboard.label
                        if (label.length == 1 && label[0].isLetter())
                            action.copy(
                                keyboard = action.keyboard.copy(label = transformAlphabet(label))
                            )
                        else action
                    }
                    is KeyDef.Popup.Keyboard.Explicit -> action
                }
            }
            else -> action
        }
        super.onPopupAction(newAction)
    }

    private fun switchCapsState(lock: Boolean = false) {
        capsState =
            if (lock) {
                when (capsState) {
                    CapsState.Lock -> CapsState.None
                    else -> CapsState.Lock
                }
            } else {
                when (capsState) {
                    CapsState.None -> CapsState.Once
                    else -> CapsState.None
                }
            }
        updateCapsButtonIcon()
        updateAlphabetKeys()
    }

    private fun updateCapsButtonIcon() {
        caps.img.apply {
            imageResource = when (capsState) {
                CapsState.None -> R.drawable.ic_capslock_none
                CapsState.Once -> R.drawable.ic_capslock_once
                CapsState.Lock -> R.drawable.ic_capslock_lock
            }
        }
    }

    private fun updateLangSwitchKey(visible: Boolean) {
        lang.visibility = if (isWeChatOneToOne || visible) View.VISIBLE else View.GONE
    }

    private fun updateAlphabetKeys() {
        textKeys.forEach {
            if (it.def !is KeyDef.Appearance.AltText) return@forEach
            it.mainText.text = it.def.displayText.let { str ->
                if (str.length != 1 || !str[0].isLetter()) return@forEach
                if (keepLettersUppercase) str.uppercase() else transformAlphabet(str)
            }
        }
    }

    private fun updatePunctuationKeys() {
        textKeys.forEach {
            if (it is AltTextKeyView) {
                if (!isWeChatOneToOne) {
                    it.def as KeyDef.Appearance.AltText
                    it.altText.text = transformPunctuation(it.def.altText)
                }
            } else {
                val def = it.def as? KeyDef.Appearance.Text ?: return@forEach
                if (def.viewId == R.id.button_lang || def.viewId == R.id.button_return) return@forEach
                it.mainText.text = def.displayText.let { str ->
                    if (str.isEmpty() || str[0].run { isLetter() || isWhitespace() }) return@forEach
                    transformPunctuation(str)
                }
            }
        }
    }

}