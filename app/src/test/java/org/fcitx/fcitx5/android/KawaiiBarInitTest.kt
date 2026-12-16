/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android

import android.content.SharedPreferences
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mechdancer.dependency.ComponentNotExistException
import org.mechdancer.dependency.DynamicScope
import org.mechdancer.dependency.manager.wrapToUniqueComponent
import org.mechdancer.dependency.plusAssign
import java.lang.reflect.InvocationTargetException

class KawaiiBarInitTest {

    @Test
    fun kawaiiBarConstructionDoesNotEagerlyAccessThemeOrDynamicScope() {
        AppPrefs.init(InMemorySharedPreferences())

        // Must succeed before DynamicScope / setupScope() registers Theme or other components.
        val bar = KawaiiBarComponent()

        val isWeChatModeDelegate = KawaiiBarComponent::class.java
            .getDeclaredField("isWeChatMode\$delegate")
            .apply { isAccessible = true }
            .get(bar) as Lazy<*>
        assertFalse(
            "isWeChatMode must remain lazy until after setupScope()",
            isWeChatModeDelegate.isInitialized()
        )

        val themeDelegate = KawaiiBarComponent::class.java
            .getDeclaredField("theme\$delegate")
            .apply { isAccessible = true }
            .get(bar) as Lazy<*>
        assertFalse(
            "theme dependency must not be resolved during KawaiiBarComponent construction",
            themeDelegate.isInitialized()
        )
    }

    @Test
    fun themeLookupFailsWithoutThemeInScopeAndSucceedsAfterScopeSetup() {
        AppPrefs.init(InMemorySharedPreferences())

        val getThemeMethod = KawaiiBarComponent::class.java
            .getDeclaredMethod("getTheme")
            .apply { isAccessible = true }

        // Without Theme registered in DynamicScope, accessing theme throws ComponentNotExistException
        val barWithoutTheme = KawaiiBarComponent()
        val scopeWithoutTheme = DynamicScope()
        scopeWithoutTheme += barWithoutTheme
        try {
            getThemeMethod.invoke(barWithoutTheme)
            fail("Expected ComponentNotExistException when Theme is absent from DynamicScope")
        } catch (e: InvocationTargetException) {
            assertTrue(
                "Expected ComponentNotExistException, got ${e.cause}",
                e.cause is ComponentNotExistException
            )
        }

        // Constructing KawaiiBarComponent before setupScope(), then registering Theme in DynamicScope
        val bar = KawaiiBarComponent()
        val scope = DynamicScope()
        val theme: Theme = ThemePreset.WeChatLight
        scope += theme.wrapToUniqueComponent()
        scope += bar

        val resolvedTheme = getThemeMethod.invoke(bar)
        assertSame(theme, resolvedTheme)
        assertEquals("WeChatLight", theme.name)
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()

        override fun getString(key: String?, defValue: String?): String? =
            data[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            data[key] as? Int ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            data[key] as? Long ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            data[key] as? Float ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            data[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }

            override fun putInt(key: String?, value: Int) = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float) = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?) = apply {
                if (key != null) pending[key] = null
            }

            override fun clear() = apply {
                clearAll = true
            }

            override fun commit(): Boolean {
                applyChanges()
                return true
            }

            override fun apply() {
                applyChanges()
            }

            private fun applyChanges() {
                val changedKeys = mutableListOf<String>()
                if (clearAll) {
                    changedKeys.addAll(data.keys)
                    data.clear()
                }
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                    changedKeys.add(k)
                }
                changedKeys.distinct().forEach { key ->
                    listeners.toList().forEach { it.onSharedPreferenceChanged(this@InMemorySharedPreferences, key) }
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {
            if (listener != null) listeners.remove(listener)
        }
    }
}
