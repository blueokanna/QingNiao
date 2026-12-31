package com.blue.qingniao

import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Intent
import android.provider.Telephony
import android.telephony.SubscriptionManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class IncomingSmsDecodeTest {
    private val context get() = RuntimeEnvironment.getApplication()

    // GSM SMS-DELIVER with an international sender and UCS-2 payload.
    private fun pdu(text: String) = "00040b915155252122f100086221132100000004"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray() + text.toByteArray(Charsets.UTF_16BE)

    private fun incoming(action: String) = Intent(action).putExtra("pdus", arrayOf(pdu("OK"), pdu("42")))

    @Test fun removingATaskIsNotEvidenceOfAStoppedPackage() {
        assertTrue(SmsAccess.isStop(ApplicationExitInfo.REASON_OTHER, "stop app due to o-stop(40)"))
        assertTrue(SmsAccess.isStop(ApplicationExitInfo.REASON_USER_REQUESTED, "[FORCE STOP] user"))
        assertFalse(SmsAccess.isStop(ApplicationExitInfo.REASON_USER_REQUESTED, "[REMOVE TASK] remove task"))
        assertFalse(SmsAccess.isStop(ApplicationExitInfo.REASON_OTHER, null))
        assertFalse(SmsAccess.isStop(ApplicationExitInfo.REASON_LOW_MEMORY, "[FORCE STOP]"))
    }

    @Test fun twoBroadcastsWithDifferentExtraTypesShareOneReceipt() {
        val directed = incoming(Telephony.Sms.Intents.SMS_DELIVER_ACTION)
            .putExtra("subscription", 81L).putExtra("format", "3gpp")
        val fallback = incoming(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
            .putExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, 81)
        val message = checkNotNull(decodeIncomingSms(context, directed))
        assertEquals("OK42", message.body)
        assertEquals("+15555212221", message.address)
        assertEquals(81, message.subscriptionId)
        assertEquals(message.key, decodeIncomingSms(context, fallback)?.key)
        assertFalse(fallback.hasExtra("format"))
        fallback.putExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, 82)
        assertNotEquals(message.key, decodeIncomingSms(context, fallback)?.key)
    }

    @Test fun invalidMetadataCannotTruncateToAnotherSim() {
        val intent = Intent().putExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, Int.MAX_VALUE)
            .putExtra("subscription", 0x100000001L).putExtra("slot", " 1 ")
        assertEquals(1, SimSubscriptions.incomingSlot(intent))
        assertEquals(-1, SimSubscriptions.incomingId(context, intent))
        intent.putExtra("sub_id", "37")
        assertEquals(37, SimSubscriptions.incomingId(context, intent))
        intent.putExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, 0)
        assertEquals(0, SimSubscriptions.incomingId(context, intent))
    }

    @Test fun neverCommitsAPartialMessageWhenOnePduIsUnreadable() {
        assertNull(decodeIncomingSms(context, Intent()))
        val broken = Intent().putExtra("format", "3gpp").putExtra("pdus", arrayOf(pdu("OK"), byteArrayOf()))
        assertNull(decodeIncomingSms(context, broken))
    }
}
