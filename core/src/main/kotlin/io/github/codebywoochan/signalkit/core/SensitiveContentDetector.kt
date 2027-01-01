package io.github.codebywoochan.signalkit.core

/**
 * Flags messages that look like OTPs, verification codes or passwords.
 *
 * Runs before user rules; a flagged message is never evaluated, stored or logged. Detection is
 * keyword based and therefore incomplete. The keywords lean towards false positives (dropping a
 * harmless message) over false negatives. Matching is case-insensitive and runs on text with
 * whitespace collapsed.
 *
 * @param extraKeywords additional keywords, matched literally (not as regular expressions).
 */
public class SensitiveContentDetector(extraKeywords: Collection<String> = emptyList()) {

    private val keywords: Regex

    init {
        val extras = extraKeywords.map { it.trim() }.filter { it.isNotEmpty() }.map { Regex.escape(it) }
        keywords = Regex((DEFAULT_PATTERNS + extras).joinToString("|"), setOf(RegexOption.IGNORE_CASE))
    }

    /** Returns `true` if any of [texts] contains a sensitive keyword. `null` and empty values are ignored. */
    public fun isSensitive(vararg texts: String?): Boolean =
        texts.any { !it.isNullOrEmpty() && keywords.containsMatchIn(TextNormalizer.collapseWhitespace(it)) }

    public companion object {
        /**
         * Built-in patterns covering common Korean and English wording. Korean card approval
         * numbers ("승인번호") are deliberately absent: they are not one-time codes.
         */
        public val DEFAULT_PATTERNS: List<String> = listOf(
            "인증\\s?번호", "인증\\s?코드", "인증\\s?문자", "확인\\s?코드",
            "보안\\s?코드", "보안\\s?카드", "보안\\s?번호",
            "비밀\\s?번호", "비번", "패스워드", "암호",
            "일회용", "1회용", "\\bOTP\\b", "2단계\\s?인증",
            "verification", "verify\\s?code", "security\\s?code", "auth(entication)?\\s?code",
            "pass\\s?code", "password", "one[- ]?time",
        )
    }
}
