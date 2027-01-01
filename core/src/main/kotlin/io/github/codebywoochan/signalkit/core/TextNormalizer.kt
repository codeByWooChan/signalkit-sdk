package io.github.codebywoochan.signalkit.core

/** Whitespace normalization shared by matching and dedup keys. */
public object TextNormalizer {
    private val whitespace = Regex("[\\s\\u00A0\\u2007\\u202F\\u200B\\uFEFF]+")

    /**
     * Collapses every run of whitespace, including line breaks, non-breaking and zero-width
     * spaces, into a single space and trims the result.
     */
    public fun collapseWhitespace(text: String): String = whitespace.replace(text, " ").trim()

    /**
     * Stable form used for comparison and hashing; `null` becomes an empty string.
     * Part of the persisted dedup key format, so the output must not change without a key version bump.
     */
    public fun canonical(text: String?): String =
        if (text == null) "" else collapseWhitespace(text.replace("\r\n", "\n").replace('\r', '\n'))
}
