/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.clipboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.View
import android.widget.ImageView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.wrapContent
import splitties.views.imageDrawable
import splitties.views.setPaddingDp

class ClipboardEntryUi(override val ctx: Context, private val theme: Theme, radius: Float) : Ui {

    val textView = textView {
        minLines = 1
        maxLines = 4
        textSize = 14f
        setPaddingDp(8, 4, 8, 4)
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(theme.keyTextColor)
    }

    val imageView = imageView {
        scaleType = ImageView.ScaleType.CENTER_CROP
        adjustViewBounds = true
        maxHeight = dp(120)
        visibility = View.GONE
    }

    val badgeView = textView {
        textSize = 10f
        setPaddingDp(6, 2, 6, 2)
        setTextColor(theme.altKeyTextColor)
        visibility = View.GONE
    }

    val pin = imageView {
        imageDrawable = drawable(R.drawable.ic_baseline_push_pin_24)!!.apply {
            setTint(theme.altKeyTextColor)
            alpha = (0.3f * 255).toInt()
        }
    }

    val layout = constraintLayout {
        add(imageView, lParams(matchParent, wrapContent) {
            topOfParent()
            startOfParent()
            endOfParent()
        })
        add(badgeView, lParams(wrapContent, wrapContent) {
            below(imageView)
            startOfParent(dp(2))
            bottomOfParent(dp(2))
        })
        add(textView, lParams(matchParent, wrapContent) {
            centerVertically()
        })
        add(pin, lParams(dp(12), dp(12)) {
            bottomOfParent(dp(2))
            endOfParent(dp(2))
        })
    }

    override val root = CustomGestureView(ctx).apply {
        isClickable = true
        minimumHeight = dp(30)
        foreground = RippleDrawable(
            ColorStateList.valueOf(theme.keyPressHighlightColor), null,
            GradientDrawable().apply {
                cornerRadius = radius
                setColor(Color.WHITE)
            }
        )
        background = GradientDrawable().apply {
            cornerRadius = radius
            setColor(theme.clipboardEntryColor)
        }
        add(layout, lParams(matchParent, matchParent))
    }

    fun setEntry(text: String, pinned: Boolean) {
        imageView.setImageDrawable(null)
        imageView.visibility = View.GONE
        badgeView.visibility = View.GONE
        textView.visibility = View.VISIBLE
        textView.text = text
        pin.visibility = if (pinned) View.VISIBLE else View.GONE
    }

    fun setImageEntry(entry: ClipboardEntry) {
        textView.visibility = View.GONE
        imageView.visibility = View.VISIBLE
        badgeView.visibility = View.VISIBLE
        val path = entry.thumbPath ?: entry.imagePath
        val bmp = path?.let {
            try {
                BitmapFactory.decodeFile(it)
            } catch (_: Exception) {
                null
            }
        }
        if (bmp != null) {
            imageView.setImageBitmap(bmp)
        } else {
            imageView.setImageResource(R.drawable.ic_clipboard)
        }
        badgeView.text = if (entry.status == ClipboardEntry.STATUS_IMAGE_PENDING) {
            ctx.getString(R.string.clipboard_image_pending)
        } else if (entry.width > 0 && entry.height > 0) {
            "${entry.width}×${entry.height}"
        } else {
            ctx.getString(R.string.clipboard_image_label)
        }
        pin.visibility = if (entry.pinned) View.VISIBLE else View.GONE
    }
}
