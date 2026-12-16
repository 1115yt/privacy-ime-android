/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.bar.ui.idle

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import com.google.android.flexbox.AlignItems
import com.google.android.flexbox.FlexboxLayout
import com.google.android.flexbox.JustifyContent
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.bar.ui.ToolButton
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.WeChatLayoutSpec
import org.fcitx.fcitx5.android.utils.borderlessRippleDrawable
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter

class ButtonsBarUi(override val ctx: Context, private val theme: Theme) : Ui {

    private val isWeChatMode = ThemeManager.isWeChatOneToOneActive(theme)

    override val root = view(::FlexboxLayout) {
        alignItems = AlignItems.CENTER
        justifyContent = if (isWeChatMode) JustifyContent.FLEX_END else JustifyContent.SPACE_AROUND
    }

    private fun weChatCircleDrawable(@ColorInt fillColor: Int): LayerDrawable {
        val shadow = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x18000000)
        }
        val face = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
        }
        val shadowOffset = ctx.dp(1)
        return LayerDrawable(arrayOf(shadow, face)).apply {
            setLayerInset(0, 0, shadowOffset, 0, 0)
            setLayerInset(1, 0, 0, 0, shadowOffset)
        }
    }

    private fun styleWeChatToolButton(button: ToolButton) {
        val size = ctx.dp(36)
        button.background = weChatCircleDrawable(WeChatLayoutSpec.COLOR_KEY_WHITE)
        button.foreground = borderlessRippleDrawable(theme.keyPressHighlightColor, ctx.dp(18))
        root.addView(
            button,
            FlexboxLayout.LayoutParams(size, size).apply {
                marginEnd = ctx.dp(10)
            }
        )
    }

    private fun toolButton(@DrawableRes icon: Int, visibleInWeChat: Boolean = false) =
        ToolButton(ctx, icon, theme).also {
            if (isWeChatMode) {
                if (visibleInWeChat) {
                    styleWeChatToolButton(it)
                } else {
                    it.visibility = View.GONE
                }
            } else {
                val size = ctx.dp(40)
                root.addView(it, FlexboxLayout.LayoutParams(size, size))
            }
        }

    val tradTextView = TextView(ctx).apply {
        isClickable = false
        isFocusable = false
        text = ctx.getString(R.string.wechat_trad_label)
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        setTextColor(WeChatLayoutSpec.COLOR_TEXT_MAIN)
        gravity = Gravity.CENTER
    }

    val tradButton = CustomGestureView(ctx).apply {
        contentDescription = ctx.getString(R.string.wechat_trad_toggle)
        if (isWeChatMode) {
            val size = ctx.dp(36)
            background = weChatCircleDrawable(WeChatLayoutSpec.COLOR_KEY_WHITE)
            foreground = borderlessRippleDrawable(theme.keyPressHighlightColor, ctx.dp(18))
            add(tradTextView, FrameLayout.LayoutParams(wrapContent, wrapContent, gravityCenter))
            root.addView(
                this,
                FlexboxLayout.LayoutParams(size, size).apply {
                    marginEnd = ctx.dp(10)
                }
            )
        } else {
            visibility = View.GONE
        }
    }

    val quickPhraseButton = toolButton(R.drawable.ic_wechat_quickphrase, visibleInWeChat = true).apply {
        contentDescription = ctx.getString(R.string.wechat_quickphrase)
    }

    val undoButton = toolButton(R.drawable.ic_baseline_undo_24).apply {
        contentDescription = ctx.getString(R.string.undo)
    }

    val redoButton = toolButton(R.drawable.ic_baseline_redo_24).apply {
        contentDescription = ctx.getString(R.string.redo)
    }

    val cursorMoveButton = toolButton(R.drawable.ic_cursor_move).apply {
        contentDescription = ctx.getString(R.string.text_editing)
    }

    val clipboardButton = toolButton(
        if (isWeChatMode) R.drawable.ic_wechat_clipboard else R.drawable.ic_clipboard,
        visibleInWeChat = true
    ).apply {
        contentDescription = ctx.getString(R.string.clipboard)
    }

    val moreButton = toolButton(R.drawable.ic_baseline_more_horiz_24).apply {
        contentDescription = ctx.getString(R.string.status_area)
    }

    fun updateTradButton(tradActive: Boolean, enabled: Boolean) {
        if (!isWeChatMode) return
        tradButton.isEnabled = enabled
        tradButton.alpha = if (enabled) 1f else 0.42f
        if (tradActive && enabled) {
            tradButton.background = weChatCircleDrawable(WeChatLayoutSpec.COLOR_ACCENT_GREEN)
            tradTextView.setTextColor(WeChatLayoutSpec.COLOR_TEXT_ACCENT)
        } else {
            tradButton.background = weChatCircleDrawable(WeChatLayoutSpec.COLOR_KEY_WHITE)
            tradTextView.setTextColor(WeChatLayoutSpec.COLOR_TEXT_MAIN)
        }
    }

}
