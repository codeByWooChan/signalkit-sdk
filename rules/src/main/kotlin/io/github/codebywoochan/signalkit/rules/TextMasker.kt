package io.github.codebywoochan.signalkit.rules

/**
 * Masking used by the `MASKED` storage policy. Only identifiers with a recognizable shape are hidden:
 *
 * - email addresses become `***@***`;
 * - digit groups joined by hyphens or spaces with 8 or more digits in total (phone, account and
 *   card numbers) have every digit replaced by `*`;
 * - any remaining run of 4 or more digits (tracking numbers, codes, partial card numbers) is
 *   replaced by `*`.
 *
 * Comma-grouped amounts such as `35,000` are kept, but an ungrouped amount like `35000` is masked.
 * Names and addresses have no fixed shape and are not masked.
 */
public object TextMasker {
    private val email = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val groupedDigits = Regex("\\d[\\d\\- ]{6,}\\d")
    private val longDigits = Regex("\\d{4,}")

    public fun mask(text: String): String {
        var t = email.replace(text, "***@***")
        t = groupedDigits.replace(t) { m ->
            if (m.value.count(Char::isDigit) >= 8) m.value.map { if (it.isDigit()) '*' else it }.joinToString("") else m.value
        }
        return longDigits.replace(t) { "*".repeat(it.value.length) }
    }
}
