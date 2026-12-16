/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.sms.OtpStore
import org.fcitx.fcitx5.android.sms.SmsCodeExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsCodeExtractorTest {

    @Test
    fun extractsChineseAndEnglishOtps_4to8Alphanumeric() {
        val cases = listOf(
            "【美团】您的验证码为：482910，请在5分钟内使用，切勿泄露给他人。" to "482910",
            "【支付宝】校验码839201，您正在登录账号，10分钟内有效。" to "839201",
            "【某银行】动态码: 7391 (切勿告知他人)" to "7391",
            "【企业微信】确认码：92018412，用于设备绑定。" to "92018412",
            "【云服务】随机码 A8K29M 请在页面输入完成验证。" to "A8K29M",
            "Your verification code is 592814. Valid for 10 minutes." to "592814",
            "OTP: 9K3M72. Do not share this code with anyone." to "9K3M72",
            "Use PIN 4920 to complete sign-in." to "4920",
            "482910 is your Google verification code." to "482910",
            "G-619204 is your Google verification code." to "619204"
        )
        for ((sms, expected) in cases) {
            assertEquals("Failed for SMS: $sms", expected, SmsCodeExtractor.extract(sms))
        }
    }

    @Test
    fun rejectsPhoneNumbersAmountsOrdersDatesAndNonOtpMessages() {
        val negatives = listOf(
            "您的尾号1234信用卡于2026-04-15 12:30消费RMB 2500.00元。",
            "【顺丰速运】您的快递单号SF1234567890已派送，联系快递员13800138000。",
            "【京东】订单号987654321012已发货，金额¥1299.00。",
            "您的话费余额为58.50元，请及时充值。客服电话13912345678。",
            "会议时间2026-05-01 14:30，请准时参加。",
            "Login attempt from unknown device at 12:30, contact support."
        )
        for (sms in negatives) {
            assertNull("False positive on: $sms", SmsCodeExtractor.extract(sms))
        }
    }

    @Test
    fun extractsRealOtpEvenWhenPhoneOrderAndAmountAppearInSameMessage() {
        val mixed =
            "【商城】订单号88291034，金额¥1280.00，客服13800138000；本次支付验证码：673921（2026-04-15 12:30前有效）。"
        assertEquals("673921", SmsCodeExtractor.extract(mixed))
    }

    @Test
    fun otpStoreEnforcesThreeMinuteTtlAndConsume() {
        var now = 1_000_000L
        val store = OtpStore(ttlMs = OtpStore.DEFAULT_TTL_MS, nowFn = { now })

        val offered = store.offer("482910", "com.android.mms")
        assertNotNull(offered)
        assertEquals(180_000L, offered!!.expiresAtMs - offered.receivedAtMs)

        now += 179_999L
        assertEquals("482910", store.getActive()?.code)

        now += 1L
        assertNull("OTP must expire after 3 minutes", store.getActive())
        assertNull(store.activeOtp.value)

        // Consume clears immediately
        store.offer("739201", "com.android.mms")
        val consumed = store.consume()
        assertEquals("739201", consumed?.code)
        assertNull(store.getActive())
        assertNull(store.activeOtp.value)
    }

    @Test
    fun perMessageExtractionLatencyIsWellUnder5Ms() {
        val sample =
            "【隐私输入法】订单号1234567890，金额¥399.00，手机号13800138000，您的登录验证码是 849201，请在5分钟内使用。"
        // Warmup
        repeat(50) { SmsCodeExtractor.extract(sample) }

        val iterations = 1000
        val startNs = System.nanoTime()
        repeat(iterations) {
            val code = SmsCodeExtractor.extract(sample)
            assertEquals("849201", code)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val avgMs = elapsedMs / iterations
        assertTrue("Expected < 5ms per SMS, got $avgMs ms", avgMs < 5.0)
    }
}
