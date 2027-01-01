package io.github.codebywoochan.signalkit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the text helpers with non-Korean input (synthetic data only).
 * Some tests pin current limitations on purpose: sender normalization and canonical text feed the
 * persisted dedup keys, so changing them would need a new key version (see DedupKeys).
 */
class InternationalTextTest {

    @Test fun koreanCountryCodeIsFoldedToDomesticForm() {
        assertEquals("01000000000", SenderNormalizer.normalize("+82 10-0000-0000"))
        assertEquals("01000000000", SenderNormalizer.normalize("0082-10-0000-0000"))
        assertEquals("15880000", SenderNormalizer.normalize("1588-0000"))
    }

    @Test fun otherCountryCodesKeepTheirDigits() {
        // Only +82 is folded. A UK or US number written internationally and domestically stays different,
        // so the allow list must contain the form the device actually delivers.
        assertEquals("442000000000", SenderNormalizer.normalize("+44 20 0000 0000"))
        assertEquals("02000000000", SenderNormalizer.normalize("020 0000 0000"))
        assertEquals("16505550000", SenderNormalizer.normalize("+1 (650) 555-0000"))
    }

    @Test fun alphanumericSenderIdsAreLowercased() {
        assertEquals("examplebank", SenderNormalizer.normalize("ExampleBank"))
        assertEquals("ad-exmple", SenderNormalizer.normalize(" AD-EXMPLE "))
    }

    @Test fun alphanumericSenderIdsWithSameDigitsStayDistinct() {
        assertEquals("info4u", SenderNormalizer.normalize("Info4U"))
        assertNotEquals(SenderNormalizer.normalize("Info4U"), SenderNormalizer.normalize("Shop4Me"))
    }

    @Test fun whitespaceCollapseCoversAsciiAndCommonUnicodeSpaces() {
        assertEquals("Card APPROVED 12.30 USD", TextNormalizer.collapseWhitespace(" Card\u00A0APPROVED\n\t12.30  USD "))
        // The ideographic space (U+3000, common in Japanese text) is not treated as whitespace.
        assertEquals("カード\u3000承認", TextNormalizer.collapseWhitespace("カード\u3000承認"))
    }

    @Test fun defaultSensitiveFilterCoversKoreanAndEnglish() {
        val d = SensitiveContentDetector()
        assertTrue(d.isSensitive("Your verification code is 000000"))
        assertTrue(d.isSensitive("Use one-time passcode 000000"))
        assertTrue(d.isSensitive("YOUR OTP IS 000000"))
        assertTrue(d.isSensitive("인증번호 [000000]"))
        assertFalse(d.isSensitive("Card APPROVED 12.30 USD at Cafe"))
    }

    @Test fun otherLanguagesNeedCustomKeywords() {
        val jp = "認証コード: 000000"
        assertFalse(SensitiveContentDetector().isSensitive(jp))
        assertTrue(SensitiveContentDetector(listOf("認証コード", "ワンタイムパスワード")).isSensitive(jp))
    }

    @Test fun dedupKeyIsStableAcrossWhitespaceButNotAcrossUnicodeForms() {
        val composed = "승인"                      // NFC
        val decomposed = "\u1109\u1173\u11BC\u110B\u1175\u11AB" // NFD jamo for the same word
        val k1 = DedupKeys.sms(Sha256Hasher, "15880000", 1_000, "$composed  1,000")
        val k2 = DedupKeys.sms(Sha256Hasher, "15880000", 1_000, "$composed 1,000")
        val k3 = DedupKeys.sms(Sha256Hasher, "15880000", 1_000, "$decomposed 1,000")
        assertEquals(k1, k2)
        assertNotEquals(k1, k3)    // no Unicode normalization in v1 keys
    }
}
