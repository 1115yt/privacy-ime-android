/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.quickphrase

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.quickphrase.QuickPhraseRecord
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.utils.DeviceUtil
import org.fcitx.fcitx5.android.utils.item
import splitties.dimensions.dp
import splitties.resources.styledColor
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.wrapContent
import splitties.views.setPaddingDp

abstract class QuickPhraseAdapter(
    private val theme: Theme,
    private val cornerRadius: Float
) : ListAdapter<QuickPhraseRecord, QuickPhraseAdapter.ViewHolder>(diffCallback) {

    companion object {
        private val diffCallback = object : DiffUtil.ItemCallback<QuickPhraseRecord>() {
            override fun areItemsTheSame(oldItem: QuickPhraseRecord, newItem: QuickPhraseRecord) =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: QuickPhraseRecord, newItem: QuickPhraseRecord) =
                oldItem == newItem
        }
    }

    private var popupMenu: PopupMenu? = null

    class ViewHolder(
        val root: LinearLayout,
        val phraseText: TextView,
        val codeBadge: TextView,
        val groupBadge: TextView
    ) : RecyclerView.ViewHolder(root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val ctx = parent.context
        lateinit var phraseText: TextView
        lateinit var codeBadge: TextView
        lateinit var groupBadge: TextView

        val root = ctx.verticalLayout {
            isClickable = true
            isFocusable = true
            setPaddingDp(12, 8, 12, 8)
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                val m = ctx.dp(4)
                setMargins(m, m / 2, m, m / 2)
            }
            foreground = RippleDrawable(
                ColorStateList.valueOf(theme.keyPressHighlightColor), null,
                GradientDrawable().apply {
                    this.cornerRadius = this@QuickPhraseAdapter.cornerRadius
                    setColor(Color.WHITE)
                }
            )
            background = GradientDrawable().apply {
                this.cornerRadius = this@QuickPhraseAdapter.cornerRadius
                setColor(theme.clipboardEntryColor)
            }

            phraseText = textView {
                textSize = 14f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(theme.keyTextColor)
            }
            add(phraseText, lParams(matchParent, wrapContent))

            val metaRow = horizontalLayout {
                gravity = Gravity.CENTER_VERTICAL
                codeBadge = textView {
                    textSize = 11f
                    setPaddingDp(6, 1, 6, 1)
                    setTextColor(theme.genericActiveForegroundColor)
                    background = GradientDrawable().apply {
                        this.cornerRadius = ctx.dp(4f)
                        setColor(theme.genericActiveBackgroundColor)
                    }
                }
                groupBadge = textView {
                    textSize = 11f
                    setTextColor(theme.altKeyTextColor)
                }
                add(codeBadge, lParams(wrapContent, wrapContent) {
                    marginEnd = ctx.dp(6)
                })
                add(groupBadge, lParams(wrapContent, wrapContent))
            }
            add(metaRow, lParams(matchParent, wrapContent) {
                topMargin = ctx.dp(4)
            })
        }

        return ViewHolder(root, phraseText, codeBadge, groupBadge)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = getItem(position) ?: return
        holder.phraseText.text = item.phrase
        if (item.code.isNotBlank()) {
            holder.codeBadge.visibility = View.VISIBLE
            holder.codeBadge.text = item.code
        } else {
            holder.codeBadge.visibility = View.GONE
        }
        holder.groupBadge.text = item.group

        holder.root.setOnClickListener {
            onCommit(item)
        }
        holder.root.setOnLongClickListener { view ->
            val ctx = view.context
            val popup = PopupMenu(ctx, view)
            val iconTint = ctx.styledColor(android.R.attr.colorControlNormal)
            popup.menu.item(R.string.edit, R.drawable.ic_baseline_edit_24, iconTint) {
                onEdit(item)
            }
            popup.menu.item(R.string.delete, R.drawable.ic_baseline_delete_24, iconTint) {
                onDelete(item)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !DeviceUtil.isSamsungOneUI && !DeviceUtil.isFlyme) {
                popup.setForceShowIcon(true)
            }
            popup.setOnDismissListener {
                if (it === popupMenu) popupMenu = null
            }
            popupMenu?.dismiss()
            popupMenu = popup
            popup.show()
            true
        }
    }

    fun onDetached() {
        popupMenu?.dismiss()
        popupMenu = null
    }

    abstract fun onCommit(record: QuickPhraseRecord)
    abstract fun onEdit(record: QuickPhraseRecord)
    abstract fun onDelete(record: QuickPhraseRecord)
}
