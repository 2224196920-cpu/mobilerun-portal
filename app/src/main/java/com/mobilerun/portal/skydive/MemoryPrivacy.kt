package com.mobilerun.portal.skydive

/**
 * Pure-Kotlin sensitive information detector & redactor.
 * Guards manual entries, auto-captured replies/summaries, and exports against leaking secrets.
 */
internal object MemoryPrivacy {
    private val PASSWORD_WORDS = Regex(
        """(?i)(密码|口令|支付密码|银行卡密码|开机密码|锁屏密码|解锁密码|交易密码|私钥|助记词|mnemonic|private\s*key|password|passwd|\bpwd\b|passphrase|secret\s*key|api[\s_-]*key|access[\s_-]*token|refresh[\s_-]*token)""",
    )
    private val API_KEY_PATTERN = Regex(
        """\b(sk-[A-Za-z0-9_-]{12,}|gh[pousr]_[A-Za-z0-9]{16,}|AIza[0-9A-Za-z_-]{20,}|AKIA[0-9A-Z]{16}|eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{6,})\b""",
    )
    private val BEARER_PATTERN = Regex("""(?i)Bearer\s+[A-Za-z0-9._\-+/=]{12,}""")
    private val ID_CARD_PATTERN = Regex("""(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)""")
    private val BANK_CARD_PATTERN = Regex("""(?<!\d)(?:\d[ -]?){13,19}(?!\d)""")
    private val OTP_PATTERN = Regex("""(?i)(验证码|校验码|动态码|otp|verification\s*code)[^\d]{0,8}(\d{4,8})""")
    private val CN_PHONE_PATTERN = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""")
    private val PIN_ASSIGN_PATTERN = Regex("""(?i)\b(pin|cvv|cvc)\b\s*[:=：为是]?\s*\d{3,8}""")

    /** Returns a human-readable list of detected sensitive categories, empty if safe. */
    fun detectReasons(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val reasons = LinkedHashSet<String>()
        if (PASSWORD_WORDS.containsMatchIn(raw)) reasons += "密码/私钥关键词"
        if (API_KEY_PATTERN.containsMatchIn(raw) || BEARER_PATTERN.containsMatchIn(raw)) reasons += "API密钥/令牌"
        if (ID_CARD_PATTERN.containsMatchIn(raw)) reasons += "身份证号"
        if (hasLikelyCardNumber(raw)) reasons += "银行卡号"
        if (OTP_PATTERN.containsMatchIn(raw)) reasons += "验证码"
        if (PIN_ASSIGN_PATTERN.containsMatchIn(raw)) reasons += "PIN/安全码"
        if (CN_PHONE_PATTERN.containsMatchIn(raw)) reasons += "手机号"
        return reasons.toList()
    }

    private fun hasLikelyCardNumber(raw: String): Boolean {
        return BANK_CARD_PATTERN.findAll(raw).any { m ->
            val digits = m.value.filter { it.isDigit() }
            digits.length in 13..19 && !digits.startsWith("179") // exclude epoch ms
        }
    }

    /** Redacts sensitive tokens/numbers so auto-saved text or exports never expose raw secrets. */
    fun redact(raw: String): String {
        var out = raw
        out = API_KEY_PATTERN.replace(out, "[已脱敏密钥]")
        out = BEARER_PATTERN.replace(out, "Bearer [已脱敏令牌]")
        out = ID_CARD_PATTERN.replace(out, "[已脱敏证件号]")
        out = OTP_PATTERN.replace(out) { m -> "${m.groupValues[1]}[已脱敏]" }
        out = PIN_ASSIGN_PATTERN.replace(out) { m -> "${m.groupValues[1]}=[已脱敏]" }
        out = CN_PHONE_PATTERN.replace(out, "[已脱敏号码]")
        out = BANK_CARD_PATTERN.replace(out) { m ->
            val digits = m.value.filter { it.isDigit() }
            if (digits.length in 13..19 && !digits.startsWith("179")) "[已脱敏卡号]" else m.value
        }
        return out
    }

    /** True when content contains high-risk secrets that must be blocked outright (passwords/keys/cards). */
    fun isHardBlocked(raw: String): Boolean {
        if (raw.isBlank()) return false
        return PASSWORD_WORDS.containsMatchIn(raw) ||
            API_KEY_PATTERN.containsMatchIn(raw) ||
            BEARER_PATTERN.containsMatchIn(raw) ||
            ID_CARD_PATTERN.containsMatchIn(raw) ||
            hasLikelyCardNumber(raw) ||
            OTP_PATTERN.containsMatchIn(raw) ||
            PIN_ASSIGN_PATTERN.containsMatchIn(raw)
    }
}
