package io.github.codebywoochan.signalkit.collector

import android.app.Notification
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import io.github.codebywoochan.signalkit.core.CollectionPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// All numbers and message text are synthetic.
class SmsAssemblerTest {
    @Test fun joinsMultipartInOrderAndNormalizesSender() {
        val parts = listOf(
            SmsAssembler.Part("+82 10-0000-0000", "[가상카드] 승인 ", 1_000),
            SmsAssembler.Part("+82 10-0000-0000", "10,000원 가상상점", 1_000),
        )
        val s = SmsAssembler.assemble(parts, 5_000).single()
        assertEquals("01000000000", s.sender)
        assertEquals("[가상카드] 승인 10,000원 가상상점", s.body)
        assertEquals(1_000, s.eventTime)
        assertEquals(5_000, s.receivedAt)
        assertEquals(CollectionPath.SMS_REALTIME, s.path)
    }

    @Test fun missingTimestampFallsBackToReceivedAtAndBlankSenderDropped() {
        val s = SmsAssembler.assemble(listOf(SmsAssembler.Part("1588-0000", "a", 0), SmsAssembler.Part(null, "b", 1)), 9)
        assertEquals(1, s.size)
        assertEquals(9, s[0].eventTime)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationContentTest {
    @Test fun prefersBigTextThenLinesThenText() {
        val b = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "가상페이")
            putCharSequence(Notification.EXTRA_TEXT, "짧은 본문")
            putCharSequence(Notification.EXTRA_BIG_TEXT, "긴 본문 10,000원")
        }
        assertEquals(NotificationContent.Text("가상페이", "긴 본문 10,000원"), NotificationContent.extract(b))
        b.remove(Notification.EXTRA_BIG_TEXT)
        b.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, arrayOf("줄1", "줄2"))
        assertEquals("줄1\n줄2", NotificationContent.extract(b)!!.body)
        b.remove(Notification.EXTRA_TEXT_LINES)
        assertEquals("짧은 본문", NotificationContent.extract(b)!!.body)
    }

    @Test fun emptyNotificationIgnored() {
        assertNull(NotificationContent.extract(Bundle().apply { putCharSequence(Notification.EXTRA_TITLE, "제목만") }))
        assertNull(NotificationContent.extract(null))
    }

    @Test fun messagingStyleYieldsOneTextPerMessageWithTimeAndSender() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val me = androidx.core.app.Person.Builder().setName("나").build()
        val bank = androidx.core.app.Person.Builder().setName("가상카드").build()
        val n = androidx.core.app.NotificationCompat.Builder(ctx, "c")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setStyle(androidx.core.app.NotificationCompat.MessagingStyle(me)
                .addMessage("[가상카드] 승인 1,000원", 1_000L, bank)
                .addMessage("[가상카드] 승인 2,000원 (긴 본문이 잘리지 않는지 확인)", 2_000L, bank))
            .build()
        val texts = NotificationContent.extract(n)
        assertEquals(2, texts.size)
        assertEquals("가상카드", texts[1].title)
        assertEquals("[가상카드] 승인 2,000원 (긴 본문이 잘리지 않는지 확인)", texts[1].body)
        assertEquals(2_000L, texts[1].time)
        assertEquals("m2000", texts[1].keySuffix)
        val shape = NotificationContent.shape(n)
        assertEquals(2, shape.messageCount)
    }

    @Test fun plainNotificationYieldsSingleText() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val n = androidx.core.app.NotificationCompat.Builder(ctx, "c").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("가상페이").setContentText("결제 1,000원").build()
        val t = NotificationContent.extract(n).single()
        assertEquals("가상페이", t.title); assertNull(t.time); assertNull(t.keySuffix)
    }

    @Test fun skipsGroupSummaryAndForegroundService() {
        assertTrue(NotificationContent.shouldSkip(Notification.FLAG_GROUP_SUMMARY))
        assertTrue(NotificationContent.shouldSkip(Notification.FLAG_FOREGROUND_SERVICE))
        assertFalse(NotificationContent.shouldSkip(Notification.FLAG_AUTO_CANCEL))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CollectorSettingsTest {
    @Test fun defaultsToNothingAllowed() {
        val s = CollectorSettings(ApplicationProvider.getApplicationContext())
        assertFalse(s.isCollectionEnabled())
        assertFalse(s.isPackageAllowed("com.example.pay"))
        assertFalse(s.isSenderAllowed("15880000"))
        assertFalse(s.isSenderAllowed(""))
    }

    @Test fun sourceSwitchesAndMessagingToggle() {
        val s = CollectorSettings(ApplicationProvider.getApplicationContext())
        assertTrue(s.isSourceEnabled(io.github.codebywoochan.signalkit.core.SourceType.SMS))
        s.setSourceEnabled(io.github.codebywoochan.signalkit.core.SourceType.SMS, false)
        assertFalse(s.isSourceEnabled(io.github.codebywoochan.signalkit.core.SourceType.SMS))
        assertTrue(s.isSourceEnabled(io.github.codebywoochan.signalkit.core.SourceType.PUSH))
        assertFalse(s.isMessagingAppEnabled())
    }

    @Test fun allowListUsesNormalizedSender() {
        val s = CollectorSettings(ApplicationProvider.getApplicationContext())
        assertEquals("01000000000", s.setSenderAllowed("+82 10-0000-0000", true))
        assertTrue(s.isSenderAllowed("01000000000"))
        s.setPackageAllowed("com.example.pay", true)
        assertTrue(s.isPackageAllowed("com.example.pay"))
        s.setSenderAllowed("010-0000-0000", false)
        assertFalse(s.isSenderAllowed("01000000000"))
    }
}

class CapabilitiesTest {
    private val ready = CapabilityInputs(
        sdkInt = 37, receiveSms = true, readSms = true, notificationAccess = true, listenerConnected = true,
        collectionEnabled = true, smsSwitch = true, pushSwitch = true, messagingAppSwitch = true, hasMessagingApp = true,
        allowedSenders = 2, allowedPackages = 3, batteryExempt = true, isSamsung = true,
    )
    private fun status(i: CapabilityInputs, f: Feature) = Capabilities.evaluate(i).single { it.feature == f }.status

    @Test fun readyDevice() {
        assertEquals(CapabilityStatus.SUPPORTED, status(ready, Feature.SMS_REALTIME))
        assertEquals(CapabilityStatus.SUPPORTED, status(ready, Feature.PUSH_REALTIME))
        assertEquals(CapabilityStatus.LIMITED, status(ready, Feature.RCS_REALTIME))
        assertEquals(CapabilityStatus.UNSUPPORTED, status(ready, Feature.RCS_HISTORY))
        assertEquals(CapabilityStatus.UNSUPPORTED, status(ready, Feature.MMS_REALTIME))
        assertEquals(CapabilityStatus.LIMITED, status(ready, Feature.PUSH_RECOVERY))
    }

    @Test fun permissionsAndSetupAreDistinguished() {
        assertEquals(CapabilityStatus.PERMISSION_REQUIRED, status(ready.copy(receiveSms = false), Feature.SMS_REALTIME))
        assertEquals(CapabilityStatus.USER_SETUP_REQUIRED, status(ready.copy(allowedSenders = 0), Feature.SMS_REALTIME))
        assertEquals(CapabilityStatus.USER_SETUP_REQUIRED, status(ready.copy(messagingAppSwitch = false), Feature.RCS_REALTIME))
        assertEquals(CapabilityStatus.PERMISSION_REQUIRED, status(ready.copy(notificationAccess = false), Feature.RCS_REALTIME))
        assertEquals(CapabilityStatus.LIMITED, status(ready.copy(listenerConnected = false), Feature.PUSH_REALTIME))
        assertEquals(CapabilityStatus.USER_SETUP_REQUIRED, status(ready.copy(batteryExempt = false), Feature.BACKGROUND))
        assertEquals(CapabilityStatus.PERMISSION_REQUIRED, status(ready.copy(readSms = false), Feature.SMS_HISTORY))
    }

    @Test fun everyFeatureHasExactlyOneEntry() {
        assertEquals(Feature.entries.size, Capabilities.evaluate(ready).map { it.feature }.toSet().size)
    }
}
