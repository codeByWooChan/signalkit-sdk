package io.github.codebywoochan.signalkit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// All numbers and messages below are synthetic.
class SenderNormalizerTest {
    @Test fun domesticFormats() {
        assertEquals("01000000000", SenderNormalizer.normalize("010-0000-0000"))
        assertEquals("01000000000", SenderNormalizer.normalize("+82 10-0000-0000"))
        assertEquals("01000000000", SenderNormalizer.normalize("+82010-0000-0000"))
        assertEquals("01000000000", SenderNormalizer.normalize("0082 10 0000 0000"))
        assertEquals("01000000000", SenderNormalizer.normalize("821000000000"))
        assertEquals("15880000", SenderNormalizer.normalize("1588-0000"))
        assertEquals("15880000", SenderNormalizer.normalize(" 1588 0000 "))
    }

    @Test fun alphanumericAndBlank() {
        assertEquals("testbank", SenderNormalizer.normalize("TestBank"))
        assertEquals("", SenderNormalizer.normalize(null))
        assertEquals("", SenderNormalizer.normalize("  "))
    }
}

class SensitiveContentDetectorTest {
    private val d = SensitiveContentDetector()

    @Test fun detectsOtpAndPasswords() {
        listOf(
            "[가상] 인증번호 [000000]를 입력하세요",
            "인증 번호는 000000 입니다",
            "Your verification code is 000000",
            "OTP 000000",
            "비밀번호가 변경되었습니다",
            "일회용 비밀번호 000000",
            "보안카드 번호 입력",
        ).forEach { assertTrue(it, d.isSensitive(it)) }
    }

    @Test fun allowsOrdinaryApprovalMessages() {
        listOf(
            "[가상카드] 승인 10,000원 일시불 12/31 10:00 가상상점",
            "승인번호 00000000 결제 완료",
            "가상은행 입금 50,000원 잔액 100,000원",
            "택배가 배송 완료되었습니다",
            "TOPPING 주문 완료",
        ).forEach { assertFalse(it, d.isSensitive(it)) }
    }

    @Test fun titleIsCheckedToo() {
        assertTrue(d.isSensitive("인증번호 안내", "000000"))
    }

    @Test fun extraKeywords() {
        assertTrue(SensitiveContentDetector(listOf("가상비밀")).isSensitive("가상비밀 안내"))
    }
}

class DedupKeysTest {
    private val h = Sha256Hasher

    @Test fun smsKeyIgnoresPathAndSubSecondAndWhitespace() {
        val a = DedupKeys.sms(h, "15880000", 1_700_000_000_123, "승인 10,000원\r\n가상상점")
        val b = DedupKeys.sms(h, "15880000", 1_700_000_000_999, "승인  10,000원\n가상상점 ")
        assertEquals(a, b)
    }

    @Test fun sameAmountConsecutivePaymentsAreDistinct() {
        val a = DedupKeys.sms(h, "15880000", 1_700_000_000_000, "승인 10,000원 가상상점")
        val b = DedupKeys.sms(h, "15880000", 1_700_000_060_000, "승인 10,000원 가상상점")
        assertNotEquals(a, b)
    }

    @Test fun pushKeyStableForRecoveryButChangesOnUpdate() {
        val c1 = DedupKeys.contentHash(h, "가상페이", "결제 10,000원")
        val c2 = DedupKeys.contentHash(h, "가상페이", "결제 20,000원")
        val first = DedupKeys.push(h, "com.example.pay", "0|com.example.pay|1|null|10001", 1000L, c1)
        val recovered = DedupKeys.push(h, "com.example.pay", "0|com.example.pay|1|null|10001", 1000L, c1)
        val updated = DedupKeys.push(h, "com.example.pay", "0|com.example.pay|1|null|10001", 2000L, c2)
        val reposted = DedupKeys.push(h, "com.example.pay", "0|com.example.pay|1|null|10001", 3000L, c1)
        assertEquals(first, recovered)
        assertNotEquals(first, updated)
        assertNotEquals(first, reposted)
    }

    @Test fun rawSignalToStringHidesBody() {
        val s = RawSignal(CollectionPath.SMS_REALTIME, null, null, "15880000", null, "비밀 본문", 1, 2)
        assertFalse(s.toString().contains("비밀 본문"))
        assertFalse(s.toString().contains("15880000"))
    }
}
