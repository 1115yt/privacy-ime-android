/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.input.bar.ui.idle

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.utils.rippleDrawable
import splitties.dimensions.dp
import splitties.views.dsl.constraintlayout.centerInParent
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalMargin
import splitties.views.dsl.core.wrapContent
import splitties.views.setPaddingDp

class OtpSuggestionUi(override val ctx: Context, private val theme: Theme) : Ui {

    val text = textView {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(theme.genericActiveForegroundColor)
        setPaddingDp(12, 0, 12, 0)
    }

    private val pillBackground = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = ctx.dp(16f)
        setColor(theme.genericActiveBackgroundColor)
    }

    val suggestionView = CustomGestureView(ctx).apply {
        background = pillBackground
        foreground = rippleDrawable(theme.keyPressHighlightColor)
        add(text, lParams(wrapContent, wrapContent) {
            gravity = android.view.Gravity.CENTER
        })
    }

    override val root = constraintLayout {
        add(suggestionView, lParams(wrapContent, matchConstraints) {
            centerInParent()
            verticalMargin = dp(4)
        })
    }

    fun setCode(code: String) {
        text.text = "[验证码: $code]"
    }
}
