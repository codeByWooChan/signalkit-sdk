package io.github.codebywoochan.signalkit.rules

import java.util.regex.PatternSyntaxException

/** Thrown when a user-supplied regex runs longer than [SafeRegex]'s time limit. */
public class RegexTimeoutException : RuntimeException("Regex timed out")

/**
 * Compiles and runs user-supplied regexes with a time limit.
 *
 * `java.util.regex` cannot be interrupted, so the input is wrapped in a [CharSequence] that checks
 * a deadline as the matcher reads it and throws [RegexTimeoutException] once it has passed. Input
 * longer than [MAX_INPUT_LENGTH] is truncated before matching.
 *
 * Thread-safe. Compiled patterns are kept in a small LRU cache.
 */
public class SafeRegex(
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
) {
    private val cache = object : LinkedHashMap<String, Regex>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>?) = size > 256
    }

    /** @throws java.util.regex.PatternSyntaxException if [pattern] is invalid. */
    public fun compile(pattern: String, caseSensitive: Boolean): Regex {
        val key = (if (caseSensitive) "1:" else "0:") + pattern
        synchronized(cache) {
            cache[key]?.let { return it }
            val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
            val regex = Regex(pattern, options)
            cache[key] = regex
            return regex
        }
    }

    /** @throws RegexTimeoutException if matching exceeds the time limit. */
    public fun find(regex: Regex, input: String): MatchResult? =
        regex.find(DeadlineCharSequence(clip(input), System.nanoTime() + timeoutMillis * 1_000_000))

    private fun clip(input: String) = if (input.length > MAX_INPUT_LENGTH) input.substring(0, MAX_INPUT_LENGTH) else input

    public companion object {
        public const val DEFAULT_TIMEOUT_MS: Long = 50L
        public const val MAX_PATTERN_LENGTH: Int = 500
        public const val MAX_INPUT_LENGTH: Int = 10_000

        /** Returns an error message describing why [pattern] is unusable, or `null` if it is fine. */
        public fun validate(pattern: String): String? {
            if (pattern.isEmpty()) return "Regex is empty"
            if (pattern.length > MAX_PATTERN_LENGTH) return "Regex must be at most $MAX_PATTERN_LENGTH characters"
            return try {
                Regex(pattern); null
            } catch (e: PatternSyntaxException) {
                "Invalid regex: ${e.description} (at index ${e.index})"
            }
        }

        public fun groupCount(pattern: String): Int = java.util.regex.Pattern.compile(pattern).matcher("").groupCount()
    }
}

private class DeadlineCharSequence(
    private val inner: CharSequence,
    private val deadlineNanos: Long,
) : CharSequence {
    private var counter = 0
    override val length: Int get() = inner.length
    // Checking the clock on every read is costly; every 1024 reads keeps the overrun small.
    override fun get(index: Int): Char {
        if (++counter and 0x3FF == 0 && System.nanoTime() > deadlineNanos) throw RegexTimeoutException()
        return inner[index]
    }
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        DeadlineCharSequence(inner.subSequence(startIndex, endIndex), deadlineNanos)
    override fun toString(): String = inner.toString()
}
