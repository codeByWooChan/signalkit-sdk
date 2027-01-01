package io.github.codebywoochan.signalkit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Allow-list identity keeps alphanumeric IDs apart, while SMS dedup keys stay in the original v1 format. */
class SenderIdentityTest {
    @Test fun alphanumericIdsAndBareNumbersAreDifferentSenders() {
        val ids = listOf("BANK123", "SHOP123", "123").map(SenderNormalizer::normalize)
        assertEquals(listOf("bank123", "shop123", "123"), ids)
        assertEquals(3, ids.toSet().size)
        assertEquals("bank123", SenderNormalizer.normalize("  Bank123 "))
    }

    @Test fun koreanAndNumericSendersAreUnchanged() {
        assertEquals("01000000000", SenderNormalizer.normalize("+82 10-0000-0000"))
        assertEquals("01000000000", SenderNormalizer.normalize("0082 10 0000 0000"))
        assertEquals("01000000000", SenderNormalizer.normalize("821000000000"))
        assertEquals("15880000", SenderNormalizer.normalize("1588-0000"))
        assertEquals("16505550000", SenderNormalizer.normalize("+1 (650) 555-0000"))
        assertEquals("examplebank", SenderNormalizer.normalize("ExampleBank"))
        assertEquals("#", SenderNormalizer.normalize(" # "))
        assertEquals("", SenderNormalizer.normalize("  "))
    }

    @Test fun smsDedupKeysMatchTheFirstReleaseFormat() {
        val hasher = KeyHasher { it }
        val raws = listOf(
            "BANK123", "SHOP123", "123", "Info4U", "+82 10-0000-0000", "0082 10 0000 0000", "821000000000",
            "1588-0000", "+1 (650) 555-0000", "ExampleBank", "+82Bank10", " # ", "",
        )
        for (raw in raws) {
            assertEquals(raw, "SMS|v1|${firstReleaseNormalize(raw)}|1|body", DedupKeys.sms(hasher, SenderNormalizer.normalize(raw), 1_000, "body"))
        }
        // Values stored by earlier versions (already reduced) produce the same key.
        assertEquals(DedupKeys.sms(hasher, "123", 1_000, "body"), DedupKeys.sms(hasher, SenderNormalizer.normalize("BANK123"), 1_000, "body"))
    }

    @Test fun dedupFormOnlyReducesMixedIds() {
        assertEquals("123", SenderNormalizer.dedupForm("bank123"))
        assertEquals("examplebank", SenderNormalizer.dedupForm("examplebank"))
        assertEquals("01000000000", SenderNormalizer.dedupForm("01000000000"))
        assertNotEquals(SenderNormalizer.normalize("BANK123"), SenderNormalizer.dedupForm(SenderNormalizer.normalize("BANK123")))
    }

    /** Copy of the normalization shipped before alphanumeric IDs were kept apart. Do not change. */
    private fun firstReleaseNormalize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val trimmed = raw.trim()
        val digits = trimmed.filter { it in '0'..'9' }
        if (digits.isEmpty()) return trimmed.lowercase()
        val hasPlus = trimmed.startsWith("+")
        return when {
            digits.startsWith("0082") -> "0" + digits.removePrefix("0082").trimStart('0')
            hasPlus && digits.startsWith("82") -> "0" + digits.removePrefix("82").trimStart('0')
            !hasPlus && digits.length == 12 && digits.startsWith("8210") -> "0" + digits.substring(2)
            else -> digits
        }
    }
}
