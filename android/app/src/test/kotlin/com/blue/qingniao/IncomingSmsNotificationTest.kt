package com.blue.qingniao

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class IncomingSmsNotificationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val sender = "+15555212221"

    @Before fun prepare() {
        app.deleteDatabase("aurora.db")
        app.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit()
            .clear().putBoolean("preview", false).commit()
        shadowOf(manager).setNotificationsEnabled(true)
    }

    @Test fun filteredMessagesAndDisabledChannelsNeverUseTheFallback() {
        fun notify() = Notifications.showSms(app, sender, "private", 37, 10L)
        AuroraStore(app).use { it.block(sender) }
        assertEquals(SmsAlert.FILTERED, notify())
        AuroraStore(app).use {
            it.unblock(sender)
            // Robolectric's legacy SQLite predates Android 12's UPSERT support.
            it.writableDatabase.execSQL("INSERT INTO thread_state(thread_id,muted) VALUES(10,1)")
        }
        assertEquals(SmsAlert.FILTERED, notify())
        AuroraStore(app).use { it.writableDatabase.execSQL("DELETE FROM thread_state WHERE thread_id=10") }
        manager.createNotificationChannel(NotificationChannel("messages_37", "SIM", NotificationManager.IMPORTANCE_NONE))
        assertEquals(SmsAlert.DISABLED, notify())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Suppress("DEPRECATION")
    @Test fun actionFailureKeepsTheOriginalIdentityChannelAndHiddenPreview() {
        var attemptedReply = false
        val strings = object : Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
            override fun getString(id: Int): String = when (id) {
                R.string.notification_messages -> "Messages"
                R.string.notification_new_message -> "New message"
                R.string.notification_reply -> {
                    attemptedReply = true
                    throw NotFoundException("Unavailable reply label")
                }
                else -> super.getString(id)
            }
        }
        val context = object : ContextWrapper(app) {
            override fun getResources(): Resources = strings
        }
        assertEquals(SmsAlert.POSTED, Notifications.showSms(context, sender, "private", 37, 10L))
        assertTrue(attemptedReply)
        val identity = MessageNotificationIdentity.of(sender, 37)
        val posted = checkNotNull(shadowOf(manager).getNotification(identity.tag, identity.id))
        assertEquals("messages_37", posted.channelId)
        assertEquals(R.drawable.ic_stat_message, posted.smallIcon.resId)
        assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
        assertEquals("New message", posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(posted.actions.isNullOrEmpty())
        val open = shadowOf(posted.contentIntent).savedIntent
        assertTrue(NotificationEntry.isFromNotification(app, open))
        assertEquals(10L, open.getLongExtra("threadId", -1))
        assertEquals(sender, open.getStringExtra("address"))
    }
}
