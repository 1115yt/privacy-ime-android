/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.clipboard

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ViewAnimator
import androidx.transition.Fade
import androidx.transition.TransitionManager
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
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
import splitties.views.dsl.coordinatorlayout.coordinatorLayout
import splitties.views.dsl.coordinatorlayout.defaultLParams
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.dsl.recyclerview.recyclerView
import splitties.views.setPaddingDp
import timber.log.Timber

class ClipboardUi(override val ctx: Context, private val theme: Theme) : Ui {

    companion object {
        const val FILTER_ALL = 0
        const val FILTER_TEXT = 1
        const val FILTER_IMAGE = 2
    }

    var onQueryChanged: ((String) -> Unit)? = null
    var onFilterChanged: ((Int) -> Unit)? = null

    private var activeFilter = FILTER_ALL

    val searchInput = EditText(ctx).apply {
        hint = ctx.getString(R.string.clipboard_search_hint)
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

    private fun makeFilterChip(labelRes: Int, filterMode: Int): TextView = textView {
        text = ctx.getString(labelRes)
        textSize = 12f
        gravity = Gravity.CENTER
        setPaddingDp(10, 4, 10, 4)
        setOnClickListener {
            selectFilter(filterMode)
        }
    }

    val chipAll = makeFilterChip(R.string.clipboard_filter_all, FILTER_ALL)
    val chipText = makeFilterChip(R.string.clipboard_filter_text, FILTER_TEXT)
    val chipImage = makeFilterChip(R.string.clipboard_filter_image, FILTER_IMAGE)

    val filterBar = horizontalLayout {
        gravity = Gravity.CENTER_VERTICAL
        setPaddingDp(6, 4, 6, 4)
        add(searchInput, LinearLayout.LayoutParams(0, dp(30), 1f).apply {
            marginEnd = dp(6)
        })
        add(chipAll, lParams(wrapContent, dp(28)) { marginEnd = dp(4) })
        add(chipText, lParams(wrapContent, dp(28)) { marginEnd = dp(4) })
        add(chipImage, lParams(wrapContent, dp(28)))
    }

    init {
        updateChipStyles()
    }

    fun selectFilter(mode: Int) {
        if (activeFilter == mode) return
        activeFilter = mode
        updateChipStyles()
        onFilterChanged?.invoke(mode)
    }

    private fun updateChipStyles() {
        val chips = listOf(
            chipAll to FILTER_ALL,
            chipText to FILTER_TEXT,
            chipImage to FILTER_IMAGE
        )
        for ((chip, mode) in chips) {
            val selected = mode == activeFilter
            chip.background = GradientDrawable().apply {
                cornerRadius = ctx.dp(6f)
                setColor(if (selected) theme.genericActiveBackgroundColor else theme.clipboardEntryColor)
            }
            chip.setTextColor(if (selected) theme.genericActiveForegroundColor else theme.keyTextColor)
        }
    }

    val recyclerView = recyclerView {
        addItemDecoration(SpacesItemDecoration(dp(4)))
    }

    val enableUi = ClipboardInstructionUi.Enable(ctx, theme)

    val emptyUi = ClipboardInstructionUi.Empty(ctx, theme)

    val viewAnimator = view(::ViewAnimator) {
        add(recyclerView, lParams(matchParent, matchParent))
        add(emptyUi.root, lParams(matchParent, matchParent))
        add(enableUi.root, lParams(matchParent, matchParent))
    }

    private val contentContainer = constraintLayout {
        add(filterBar, lParams(matchParent, wrapContent) {
            topOfParent()
            startOfParent()
            endOfParent()
        })
        add(viewAnimator, lParams(matchParent, matchConstraints) {
            below(filterBar)
            bottomOfParent()
            startOfParent()
            endOfParent()
        })
    }

    private val keyBorder by ThemeManager.prefs.keyBorder
    private val disableAnimation by AppPrefs.getInstance().advanced.disableAnimation

    override val root = coordinatorLayout {
        if (!keyBorder) {
            backgroundColor = theme.barColor
        }
        add(contentContainer, defaultLParams(matchParent, matchParent))
    }

    val deleteAllButton = ToolButton(ctx, R.drawable.ic_baseline_delete_sweep_24, theme).apply {
        contentDescription = ctx.getString(R.string.delete_all)
    }

    val extension = horizontalLayout {
        add(deleteAllButton, lParams(dp(40), dp(40)))
    }

    private fun setDeleteButtonShown(enabled: Boolean) {
        deleteAllButton.visibility = if (enabled) View.VISIBLE else View.INVISIBLE
    }

    fun switchUiByState(state: ClipboardStateMachine.State) {
        Timber.d("Switch clipboard to $state")
        if (!disableAnimation)
            TransitionManager.beginDelayedTransition(root, Fade().apply { duration = 100L })
        when (state) {
            ClipboardStateMachine.State.Normal -> {
                filterBar.visibility = View.VISIBLE
                viewAnimator.displayedChild = 0
                setDeleteButtonShown(true)
            }
            ClipboardStateMachine.State.AddMore -> {
                filterBar.visibility = View.GONE
                viewAnimator.displayedChild = 1
                setDeleteButtonShown(false)
            }
            ClipboardStateMachine.State.EnableListening -> {
                filterBar.visibility = View.GONE
                viewAnimator.displayedChild = 2
                setDeleteButtonShown(false)
            }
        }
    }
}
