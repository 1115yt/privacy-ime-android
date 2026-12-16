/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.quickphrase

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.bar.ui.ToolButton
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.wrapContent
import splitties.views.dsl.recyclerview.recyclerView
import splitties.views.setPaddingDp

class QuickPhraseUi(override val ctx: Context, private val theme: Theme) : Ui {

    var onGroupSelected: ((String?) -> Unit)? = null
    var onQueryChanged: ((String) -> Unit)? = null

    private var selectedGroup: String? = null

    val searchInput = EditText(ctx).apply {
        hint = ctx.getString(R.string.quickphrase_search_hint)
        textSize = 13f
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        setTextColor(theme.keyTextColor)
        setHintTextColor(theme.altKeyTextColor)
        setPaddingDp(10, 4, 10, 4)
        background = GradientDrawable().apply {
            cornerRadius = ctx.dp(6f)
            setColor(theme.clipboardEntryColor)
        }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                onQueryChanged?.invoke(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private val groupTabsRow = horizontalLayout {
        gravity = Gravity.CENTER_VERTICAL
        setPaddingDp(6, 2, 6, 4)
    }

    private val groupScrollView = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        addView(groupTabsRow)
    }

    val recyclerView = recyclerView {
        layoutManager = LinearLayoutManager(ctx)
    }

    val emptyView = textView {
        text = ctx.getString(R.string.quickphrase_empty)
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(theme.altKeyTextColor)
        visibility = View.GONE
    }

    private val keyBorder by ThemeManager.prefs.keyBorder

    override val root = constraintLayout {
        if (!keyBorder) {
            backgroundColor = theme.barColor
        }
        add(searchInput, lParams(matchParent, dp(32)) {
            topOfParent(dp(4))
            startOfParent(dp(6))
            endOfParent(dp(6))
        })
        add(groupScrollView, lParams(matchParent, wrapContent) {
            below(searchInput, dp(4))
            startOfParent()
            endOfParent()
        })
        add(recyclerView, lParams(matchParent, matchConstraints) {
            below(groupScrollView)
            bottomOfParent()
            startOfParent()
            endOfParent()
        })
        add(emptyView, lParams(matchParent, matchConstraints) {
            below(groupScrollView)
            bottomOfParent()
            startOfParent()
            endOfParent()
        })
    }

    val addButton = ToolButton(ctx, R.drawable.ic_baseline_plus_24, theme).apply {
        contentDescription = ctx.getString(R.string.add)
    }

    val importButton = ToolButton(ctx, R.drawable.ic_baseline_content_paste_24, theme).apply {
        contentDescription = ctx.getString(R.string.quickphrase_import_json)
    }

    val exportButton = ToolButton(ctx, R.drawable.ic_baseline_share_24, theme).apply {
        contentDescription = ctx.getString(R.string.quickphrase_export_json)
    }

    val extension = horizontalLayout {
        add(addButton, lParams(dp(40), dp(40)))
        add(importButton, lParams(dp(40), dp(40)))
        add(exportButton, lParams(dp(40), dp(40)))
    }

    fun updateGroups(groups: List<String>, activeGroup: String?) {
        selectedGroup = activeGroup
        groupTabsRow.removeAllViews()

        fun makeTab(label: String, groupValue: String?) {
            val isSelected = selectedGroup == groupValue
            val tab = TextView(ctx).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setPaddingDp(10, 4, 10, 4)
                setTextColor(if (isSelected) theme.genericActiveForegroundColor else theme.keyTextColor)
                background = GradientDrawable().apply {
                    cornerRadius = ctx.dp(6f)
                    setColor(if (isSelected) theme.genericActiveBackgroundColor else theme.clipboardEntryColor)
                }
                setOnClickListener {
                    selectedGroup = groupValue
                    onGroupSelected?.invoke(groupValue)
                }
            }
            groupTabsRow.addView(
                tab,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ctx.dp(28)).apply {
                    marginEnd = ctx.dp(4)
                }
            )
        }

        makeTab(ctx.getString(R.string.quickphrase_group_all), null)
        for (g in groups) {
            makeTab(g, g)
        }
    }

    fun setEmptyState(empty: Boolean) {
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        recyclerView.visibility = if (empty) View.GONE else View.VISIBLE
    }
}
