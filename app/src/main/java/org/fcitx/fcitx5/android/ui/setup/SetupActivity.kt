/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.setup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import androidx.activity.enableEdgeToEdge
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.SubtypeManager
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.databinding.ActivitySetupBinding
import org.fcitx.fcitx5.android.ui.setup.SetupPage.Companion.firstUndonePage
import org.fcitx.fcitx5.android.ui.setup.SetupPage.Companion.isLastPage
import org.fcitx.fcitx5.android.utils.notificationManager
import timber.log.Timber

class SetupActivity : FragmentActivity() {

    private lateinit var viewPager: ViewPager2

    private lateinit var skipButton: Button
    private lateinit var prevButton: Button
    private lateinit var nextButton: Button

    private var fcitxConnection: FcitxConnection? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val binding = ActivitySetupBinding.inflate(layoutInflater)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val sysBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.root.setPadding(sysBars.left, sysBars.top, sysBars.right, sysBars.bottom)
            windowInsets
        }
        setContentView(binding.root)
        skipButton = binding.skipButton.apply {
            text = getString(R.string.skip)
            setOnClickListener { finish() }
        }
        prevButton = binding.prevButton.apply {
            text = getString(R.string.prev)
            setOnClickListener { viewPager.currentItem -= 1 }
        }
        nextButton = binding.nextButton.apply {
            setOnClickListener {
                if (viewPager.currentItem != SetupPage.entries.size - 1)
                    viewPager.currentItem += 1
                else finish()
            }
        }
        viewPager = binding.viewpager.apply {
            adapter = Adapter()
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) = updateButtons()
            })
        }
        // skip to undone page
        firstUndonePage()?.let { viewPager.currentItem = it.ordinal }
        updateButtons()
        shown = true
        createNotificationChannel()
        val conn = FcitxDaemon.connect(javaClass.name).also { fcitxConnection = it }
        lifecycleScope.launch {
            runCatching {
                conn.runOnReady {
                    ensureWeChatOfflineProfileOnce(this@SetupActivity, this)
                }
            }.onFailure {
                Timber.w(it, "Failed to initialize offline profile during SetupActivity")
            }
        }
    }

    private fun updateButtons() {
        val allDone = !SetupPage.hasUndonePage()
        val isFirstPage = viewPager.currentItem == 0
        val isLastPage = viewPager.currentItem.isLastPage()

        prevButton.visibility = if (isFirstPage) View.GONE else View.VISIBLE
        skipButton.visibility = if (allDone) View.GONE else View.VISIBLE
        nextButton.text = getString(if (isLastPage) R.string.done else R.string.next)
        nextButton.visibility = if (isLastPage && !allDone) View.GONE else View.VISIBLE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        supportFragmentManager.fragments.forEach {
            if (it.isVisible) (it as SetupFragment).sync()
        }
        updateButtons()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getText(R.string.setup_channel),
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = CHANNEL_ID }
            notificationManager.createNotificationChannel(channel)
        }
    }

    override fun onPause() {
        if (SetupPage.hasUndonePage())
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_baseline_keyboard_24)
                .setContentTitle(getText(R.string.app_name))
                .setContentText(getText(R.string.setup_keyboard))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(
                    PendingIntent.getActivity(
                        this,
                        0,
                        Intent(this, javaClass),
                        PendingIntent.FLAG_IMMUTABLE
                    )
                )
                .setAutoCancel(true)
                .build()
                .let { notificationManager.notify(NOTIFY_ID, it) }
        super.onPause()
    }

    override fun onResume() {
        notificationManager.cancel(NOTIFY_ID)
        super.onResume()
    }

    override fun onDestroy() {
        if (fcitxConnection != null) {
            FcitxDaemon.disconnect(javaClass.name)
            fcitxConnection = null
        }
        super.onDestroy()
    }

    private inner class Adapter : FragmentStateAdapter(this) {
        override fun getItemCount(): Int = SetupPage.entries.size

        override fun createFragment(position: Int): Fragment =
            SetupFragment().apply {
                arguments = Bundle().apply {
                    putSerializable(SetupFragment.PAGE, SetupPage.valueOf(position))
                }
            }
    }

    companion object {
        private var shown = false
        private const val CHANNEL_ID = "setup"
        private const val NOTIFY_ID = 233
        private const val PREF_WECHAT_PROFILE_CONFIGURED = "wechat_offline_profile_v2"

        fun shouldShowUp() = !shown && SetupPage.hasUndonePage()

        suspend fun ensureWeChatOfflineProfileOnce(context: Context, fcitx: FcitxAPI) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            if (prefs.getBoolean(PREF_WECHAT_PROFILE_CONFIGURED, false)) return
            ensureWeChatOfflineProfile(fcitx)
            prefs.edit { putBoolean(PREF_WECHAT_PROFILE_CONFIGURED, true) }
        }

        suspend fun ensureWeChatOfflineProfile(fcitx: FcitxAPI) {
            val available = fcitx.availableIme().map { it.uniqueName }.toSet()
            val enabled = fcitx.enabledIme().map { it.uniqueName }
            val needKeyboard = "keyboard-us" in available && "keyboard-us" !in enabled
            val needPinyin = "pinyin" in available && "pinyin" !in enabled
            val needReorder = enabled.firstOrNull() == "keyboard-us" && "pinyin" in enabled
            if (needKeyboard || needPinyin || needReorder) {
                val merged = buildList {
                    if ("pinyin" in available) add("pinyin")
                    if ("keyboard-us" in available) add("keyboard-us")
                    enabled.forEach { if (it !in this) add(it) }
                }.toTypedArray()
                fcitx.setEnabledIme(merged)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    SubtypeManager.syncWith(fcitx.enabledIme())
                }
            }
            if ("pinyin" in available && fcitx.currentIme().uniqueName == "keyboard-us") {
                fcitx.activateIme("pinyin")
            }
            val pinyinCfg = fcitx.getAddonConfig("pinyin")
            var changed = false
            listOf(
                "PredictionEnabled" to "True",
                "SpellEnabled" to "True",
                "CloudPinyinEnabled" to "False"
            ).forEach { (key, value) ->
                pinyinCfg.findByName(key)?.let { node ->
                    if (node.value != value) {
                        node.value = value
                        changed = true
                    }
                }
            }
            if (changed) {
                fcitx.setAddonConfig("pinyin", pinyinCfg)
            }
            fcitx.save()
        }
    }
}
