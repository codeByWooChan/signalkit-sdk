package io.github.codebywoochan.signalkit.core

/**
 * Normalizes SMS sender addresses so they can be compared against allow lists and rule sender
 * filters.
 *
 * - Numeric senders keep only ASCII digits; spaces, `-`, `(`, `)` and `+` are dropped.
 * - South Korean numbers written with the country code (`+82 10…`, `0082 10…`, or a bare
 *   12-digit `8210…`) are rewritten to the domestic form starting with `0`.
 * - Other country codes are not rewritten: `+1 555…` becomes `1555…`, so the international and
 *   national forms of a non-Korean number normalize differently.
 * - Alphanumeric sender IDs (any letter present) are trimmed and lowercased and otherwise kept
 *   as is, so `BANK123`, `SHOP123` and `123` stay three different senders.
 *
 * SMS dedup keys use [dedupForm] of this value, which reproduces the key format of the first
 * release; see there for why the two differ.
 */
public object SenderNormalizer {
    public fun normalize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val trimmed = raw.trim()
        if (trimmed.any { it.isLetter() }) return trimmed.lowercase()
        return numeric(trimmed)
    }

    /**
     * Sender form used inside SMS dedup keys ([DedupKeys.sms], key version `v1`).
     *
     * The first key format reduced alphanumeric IDs that contain digits to their digits. Keys
     * are persisted, so that reduction is kept here rather than in [normalize]: existing
     * events keep their keys and are not imported twice. As a consequence two different
     * alphanumeric senders with the same digits, identical body and the same second can share a
     * key; collection and rule matching still tell them apart.
     *
     * Accepts both the current [normalize] output and values produced by earlier versions.
     */
    public fun dedupForm(normalizedSender: String): String =
        if (normalizedSender.any { it.isLetter() } && normalizedSender.any { it in '0'..'9' }) numeric(normalizedSender)
        else normalizedSender

    private fun numeric(trimmed: String): String {
        val digits = trimmed.filter { it in '0'..'9' }
        if (digits.isEmpty()) return trimmed.lowercase()
        val hasPlus = trimmed.startsWith("+")
        return when {
            digits.startsWith("0082") -> "0" + digits.removePrefix("0082").trimStart('0')
            hasPlus && digits.startsWith("82") -> "0" + digits.removePrefix("82").trimStart('0')
            // Korean mobile number with the country code but no '+': 8210xxxxxxxx (12 digits).
            !hasPlus && digits.length == 12 && digits.startsWith("8210") -> "0" + digits.substring(2)
            else -> digits
        }
    }
}
