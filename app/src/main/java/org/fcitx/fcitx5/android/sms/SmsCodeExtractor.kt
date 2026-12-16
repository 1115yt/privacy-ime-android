/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Privacy IME Contributors
 */
package org.fcitx.fcitx5.android.sms

/**
 * 100% offline SMS/notification OTP extractor using precompiled regular expressions.
 *
 * Extracts 4–8 character alphanumeric OTP codes near Chinese/English verification keywords
 * while rejecting phone numbers, currency amounts, order/tracking IDs, and dates/times.
 */
object SmsCodeExtractor {

    private val VERIFICATION_KEYWORD_REGEX = Regex(
        """(验证码|动态码|校验码|确认码|随机码|登录码|安全码|(?<![A-Za-z])(?:verification\s+code|security\s+code|auth\s+code|login\s+code|passcode|verification|verify|otp|code|pin)(?![A-Za-z]))""",
        RegexOption.IGNORE_CASE
    )

    // Patterns to mask out before scanning for OTP tokens so surrounding numbers/dates/amounts
    // never leak into OTP candidates.
    private val CURRENCY_PREFIX_REGEX = Regex(
        """(?:¥|￥|\$|RMB|CNY|USD|HKD|EUR)\s*\d+(?:[.,]\d+)?""",
        RegexOption.IGNORE_CASE
    )
    private val CURRENCY_SUFFIX_REGEX = Regex(
        """\d+(?:[.,]\d+)?\s*(?:元|块|毛|角|分|人民币|RMB|CNY|USD)""",
        RegexOption.IGNORE_CASE
    )
    private val DECIMAL_AMOUNT_REGEX = Regex("""(?<![A-Za-z0-9.])\d+\.\d{1,2}(?![A-Za-z0-9.])""")
    private val DATE_TIME_REGEX = Regex(
        """(?:\b(?:19|20)\d{2}[-/.年]\d{1,2}(?:[-/.月]\d{1,2}日?)?|\b\d{1,2}月\d{1,2}日|\b\d{1,2}[:：]\d{2}(?:[:：]\d{2})?\b)"""
    )
    private val PHONE_11_REGEX = Regex("""(?<![A-Za-z0-9])1[3-9]\d{9}(?![A-Za-z0-9])""")
    private val LONG_NUMBER_REGEX = Regex("""(?<![A-Za-z0-9])\d{9,}(?![A-Za-z0-9])""")
    private val ORDER_TRACKING_REGEX = Regex(
        """(?:订单号|订单|运单号|运单|快递单号|快递|物流单号|流水号|交易号|尾号|卡号|账号|order\s*(?:id|no\.?|number|#)?|tracking\s*(?:id|no\.?|number|#)?)\s*[:：#为是]?\s*[A-Za-z0-9-]{4,}""",
        RegexOption.IGNORE_CASE
    )
    private val DURATION_REGEX = Regex(
        """\d+\s*(?:分钟|秒钟|秒|小时|天|min|mins|minute|minutes|sec|secs|seconds|hours)""",
        RegexOption.IGNORE_CASE
    )
    private val GOOGLE_PREFIX_REGEX = Regex("""(?<![A-Za-z0-9])G-(\d{4,8})(?![A-Za-z0-9])""")

    // Direct pattern: keyword followed closely by separator and 4-8 char alphanumeric code (at least 1 digit).
    private val KEYWORD_THEN_CODE_REGEX = Regex(
        """(?:验证码|动态码|校验码|确认码|随机码|登录码|安全码|(?<![A-Za-z])(?:verification\s+code|security\s+code|auth\s+code|login\s+code|passcode|verification|verify|otp|code|pin)(?![A-Za-z]))[^A-Za-z0-9\n]{0,12}?(?:is|为|是)?[^A-Za-z0-9\n]{0,6}?(?<![A-Za-z0-9])((?=[A-Za-z0-9]*\d)[A-Za-z0-9]{4,8})(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE
    )

    // Reverse pattern: code followed closely by "is your verification code" / "是您的验证码"
    private val CODE_THEN_KEYWORD_REGEX = Regex(
        """(?<![A-Za-z0-9])((?=[A-Za-z0-9]*\d)[A-Za-z0-9]{4,8})(?![A-Za-z0-9])\s*(?:is\s+your\s+(?:[A-Za-z]+\s+){0,2}(?:code|otp|pin)|(?:为|是)(?:您的)?(?:验证码|动态码|校验码|确认码|随机码))""",
        RegexOption.IGNORE_CASE
    )

    // Fallback token pattern when a keyword exists elsewhere in the message.
    private val CODE_TOKEN_REGEX = Regex("""(?<![A-Za-z0-9])((?=[A-Za-z0-9]*\d)[A-Za-z0-9]{4,8})(?![A-Za-z0-9])""")

    fun extract(rawText: String?): String? {
        if (rawText.isNullOrBlank()) return null
        val text = rawText.trim()
        if (!VERIFICATION_KEYWORD_REGEX.containsMatchIn(text)) {
            return null
        }

        val sanitized = sanitizeFalsePositives(text)

        // 1. Direct keyword -> code match (highest confidence)
        KEYWORD_THEN_CODE_REGEX.find(sanitized)?.let { match ->
            val candidate = match.groupValues[1]
            if (isValidOtpCandidate(candidate)) {
                return candidate
            }
        }

        // 2. Code -> keyword match (e.g., "482910 is your verification code")
        CODE_THEN_KEYWORD_REGEX.find(sanitized)?.let { match ->
            val candidate = match.groupValues[1]
            if (isValidOtpCandidate(candidate)) {
                return candidate
            }
        }

        // 3. Nearest valid 4-8 alphanumeric token after/near a verification keyword
        val keywordMatch = VERIFICATION_KEYWORD_REGEX.find(sanitized) ?: return null
        val kwEnd = keywordMatch.range.last + 1
        val kwStart = keywordMatch.range.first

        var bestCandidate: String? = null
        var bestScore = Int.MAX_VALUE

        for (m in CODE_TOKEN_REGEX.findAll(sanitized)) {
            val token = m.groupValues[1]
            if (!isValidOtpCandidate(token)) continue
            val tokenStart = m.range.first
            val distance = when {
                tokenStart >= kwEnd -> tokenStart - kwEnd
                else -> (kwStart - m.range.last) + 40 // slight preference for tokens after keyword
            }
            if (distance < bestScore) {
                bestScore = distance
                bestCandidate = token
            }
        }
        return bestCandidate
    }

    private fun sanitizeFalsePositives(input: String): String {
        var s = GOOGLE_PREFIX_REGEX.replace(input) { " ${it.groupValues[1]} " }
        s = ORDER_TRACKING_REGEX.replace(s) { maskSpaces(it.value.length) }
        s = CURRENCY_PREFIX_REGEX.replace(s) { maskSpaces(it.value.length) }
        s = CURRENCY_SUFFIX_REGEX.replace(s) { maskSpaces(it.value.length) }
        s = DECIMAL_AMOUNT_REGEX.replace(s) { maskSpaces(it.value.length) }
        s = DATE_TIME_REGEX.replace(s) { maskSpaces(it.value.length) }
        s = DURATION_REGEX.replace(s) { maskSpaces(it.value.length) }
        s = PHONE_11_REGEX.replace(s) { maskSpaces(it.value.length) }
        s = LONG_NUMBER_REGEX.replace(s) { maskSpaces(it.value.length) }
        return s
    }

    private fun maskSpaces(len: Int): String = " ".repeat(len.coerceAtLeast(1))

    private fun isValidOtpCandidate(token: String): Boolean {
        if (token.length !in 4..8) return false
        var hasDigit = false
        for (ch in token) {
            if (ch in '0'..'9') hasDigit = true
            else if (ch !in 'A'..'Z' && ch !in 'a'..'z') return false
        }
        return hasDigit
    }
}
