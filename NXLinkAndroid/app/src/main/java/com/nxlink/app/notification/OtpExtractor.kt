package com.nxlink.app.notification

object OtpExtractor {

    private val DATE_REGEX = Regex("(?<!\\d)\\d{4}[-/.年]\\d{1,2}[-/.月]\\d{1,2}日?(?!\\d)")
    private val TIME_REGEX = Regex("(?<!\\d)\\d{1,2}:\\d{2}(?::\\d{2})?(?!\\d)")
    private val CN_PHONE_REGEX = Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)")
    private val DASH_PHONE_REGEX = Regex("(?<!\\d)(?:\\d{3,4}-\\d{3,4}-\\d{3,4}|0\\d{2,3}-\\d{7,8})(?!\\d)")
    private val LONG_NUMBER_REGEX = Regex("(?<!\\d)\\d{9,}(?!\\d)")

    private val KEYWORD_REGEX = Regex(
        "(?:验证码|校验码|动态码|认证码|安全码|登录码|确认码|授权码|短信码|口令|" +
            "\\b(?:verification\\s+code|security\\s+code|login\\s+code|auth\\s+code|passcode|" +
            "one[- ]time\\s+(?:password|code)|otp|pin|code)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val SENTENCE_BREAK_REGEX = Regex("[。！？!?]")
    private val NUMERIC_CODE_REGEX = Regex("(?:(?<![A-Za-z0-9])G-)?(?<![A-Za-z0-9])(\\d{4,8})(?![A-Za-z0-9])")
    private val ALNUM_CODE_REGEX = Regex("(?<![A-Za-z0-9])([A-Z0-9]{4,8})(?![A-Za-z0-9])")
    private val UNIT_FOLLOW_REGEX = Regex(
        "^\\s*(?:分钟|分|秒|小时|时|天|日|月|年|元|块|万|千|%|min|mins|minute|minutes|sec|secs|second|seconds|hour|hours|hr|hrs|days?\\b)",
        RegexOption.IGNORE_CASE
    )
    private val UNIT_SUFFIX_REGEX = Regex("^\\d+(?:MIN|SEC|HR|MS|MB|GB|KB|PX|CNY|USD)$")

    fun extract(title: String, body: String): String? {
        val raw = buildString {
            if (title.isNotBlank()) append(title).append(' ')
            append(body)
        }
        val cleaned = sanitizeNoise(raw)
        val keywords = KEYWORD_REGEX.findAll(cleaned).toList()
        if (keywords.isEmpty()) return null

        for (kw in keywords) {
            val afterWindow = sliceUntilBreak(cleaned, kw.range.last + 1, 36)
            findNumericInWindow(afterWindow)?.let { return it }
        }

        for (kw in keywords) {
            val beforeWindow = sliceBeforeBreak(cleaned, kw.range.first, 36)
            findNumericInWindow(beforeWindow, preferLast = true)?.let { return it }
        }

        for (kw in keywords) {
            val afterWindow = sliceUntilBreak(cleaned, kw.range.last + 1, 28)
            findAlnumInWindow(afterWindow)?.let { return it }
        }

        return null
    }

    private fun sanitizeNoise(input: String): String = input
        .replace(DATE_REGEX, " ")
        .replace(TIME_REGEX, " ")
        .replace(DASH_PHONE_REGEX, " ")
        .replace(CN_PHONE_REGEX, " ")
        .replace(LONG_NUMBER_REGEX, " ")

    private fun sliceUntilBreak(text: String, start: Int, maxLen: Int): String {
        if (start >= text.length) return ""
        val end = minOf(text.length, start + maxLen)
        val sub = text.substring(start, end)
        val br = SENTENCE_BREAK_REGEX.find(sub)
        return if (br != null) sub.substring(0, br.range.first) else sub
    }

    private fun sliceBeforeBreak(text: String, end: Int, maxLen: Int): String {
        if (end <= 0) return ""
        val start = maxOf(0, end - maxLen)
        val sub = text.substring(start, end)
        val br = SENTENCE_BREAK_REGEX.findAll(sub).lastOrNull()
        return if (br != null) sub.substring(br.range.last + 1) else sub
    }

    private fun findNumericInWindow(window: String, preferLast: Boolean = false): String? {
        val matches = NUMERIC_CODE_REGEX.findAll(window).toList()
        val ordered = if (preferLast) matches.asReversed() else matches
        for (m in ordered) {
            val code = m.groupValues[1]
            val tail = window.substring(m.range.last + 1)
            if (UNIT_FOLLOW_REGEX.containsMatchIn(tail)) continue
            return code
        }
        return null
    }

    private fun findAlnumInWindow(window: String): String? {
        for (m in ALNUM_CODE_REGEX.findAll(window)) {
            val code = m.groupValues[1]
            if (!code.any { it.isDigit() }) continue
            if (UNIT_SUFFIX_REGEX.matches(code)) continue
            val tail = window.substring(m.range.last + 1)
            if (UNIT_FOLLOW_REGEX.containsMatchIn(tail)) continue
            return code
        }
        return null
    }
}

class NotificationDedupCache(
    private val windowMs: Long = 10_000L,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val recent = LinkedHashMap<String, Long>()

    @Synchronized
    fun isDuplicate(signature: String): Boolean {
        val now = clock()
        val iter = recent.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (now - entry.value > windowMs) iter.remove()
        }
        val prev = recent[signature]
        if (prev != null && now - prev <= windowMs) return true
        recent[signature] = now
        return false
    }

    @Synchronized
    fun clear() {
        recent.clear()
    }
}

object NotificationPolicy {
    fun shouldForward(
        packageName: String,
        ownPackage: String,
        isOngoing: Boolean,
        isLowPriority: Boolean,
        otpCode: String?,
        allowedPackages: Set<String>
    ): Boolean {
        if (packageName.isBlank() || packageName == ownPackage) return false
        if (isOngoing || isLowPriority) return false
        return otpCode != null || packageName in allowedPackages
    }
}
