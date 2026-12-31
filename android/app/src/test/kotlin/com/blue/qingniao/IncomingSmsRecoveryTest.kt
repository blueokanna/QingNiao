package com.blue.qingniao

import android.app.AlarmManager
import android.app.Application
import android.app.job.JobScheduler
import android.app.role.RoleManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.provider.Telephony
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise the real journal, recovery queue's delivery code and provider lookup together. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class IncomingSmsRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val roles get() = shadowOf(app.getSystemService(RoleManager::class.java))
    private val sms = IncomingSms("receipt", "+12345", "\u9752\u9e1f", 1001, 997, 37, null, 0, false)
    private val inbox = Inbox()

    private class Inbox : ContentProvider() {
        var writable = true
        var readable = true
        var failAfterInsert = false
        var read = false
        var inserts = 0
        private var row: ContentValues? = null
        override fun onCreate() = true
        override fun getType(uri: Uri) = "vnd.android.cursor.item/sms"
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            assertEquals(Telephony.Sms.Inbox.CONTENT_URI, uri)
            if (!writable) return null
            inserts++
            row = checkNotNull(values)
            if (failAfterInsert) throw IllegalStateException("Lost reply after provider commit")
            return Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, "8")
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor? {
            if (!readable) return null
            val cursor = MatrixCursor(checkNotNull(projection))
            val saved = row ?: return cursor
            if (uri == Telephony.Sms.CONTENT_URI) {
                val expected = listOf("1") + listOf("date", "date_sent", "address", "body", "sub_id")
                    .map { saved.getAsString(it) }
                if (expected != selectionArgs?.toList()) return cursor
            }
            cursor.addRow(listOf(42L, if (read) 1 else 0))
            return cursor
        }
    }

    @Before fun setup() {
        app.deleteDatabase(IncomingSmsStore.DATABASE_NAME)
        app.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit().putBoolean("notifications", false).commit()
        roles.addAvailableRole(RoleManager.ROLE_SMS)
        roles.addHeldRole(RoleManager.ROLE_SMS)
        ShadowContentResolver.registerProviderInternal("sms", inbox)
        IncomingSmsStore(app).use { assertTrue(it.enqueue(sms)) }
    }

    @Test fun providerUnavailableAndRoleLossRetainTheReceiptUntilAccessReturns() {
        inbox.readable = false
        assertTrue(IncomingSmsRecovery.drain(app))
        assertEquals(0, inbox.inserts)
        inbox.readable = true
        inbox.writable = false
        assertTrue(IncomingSmsRecovery.drain(app))
        inbox.writable = true
        roles.removeHeldRole(RoleManager.ROLE_SMS)
        assertFalse(IncomingSmsRecovery.drain(app))
        assertEquals(0, inbox.inserts)
        IncomingSmsStore(app).use { assertEquals(sms, it.pending(sms.key)) }
        roles.addHeldRole(RoleManager.ROLE_SMS)
        assertFalse(IncomingSmsRecovery.drain(app))
        assertEquals(1, inbox.inserts)
        IncomingSmsStore(app).use {
            assertFalse(it.hasPending())
            assertEquals("DISABLED", it.status()["alert"])
        }
    }

    @Test fun alarmRestoresPendingReceiptBeforeFinishingTheBroadcastAndDoesNotPoll() {
        shadowOf(app.getSystemService(JobScheduler::class.java)).failOnJob(9024)
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        fun restore() {
            val finished = CountDownLatch(1)
            IncomingSmsRecovery.restore(app, SmsBroadcastCompletion { finished.countDown() })
            assertTrue(finished.await(10, TimeUnit.SECONDS))
            assertTrue(alarms.scheduledAlarms.isEmpty())
        }
        inbox.writable = false
        restore()
        IncomingSmsStore(app).use { assertTrue(it.hasPending()) }
        inbox.writable = true
        restore()
        IncomingSmsStore(app).use { assertFalse(it.hasPending()) }
        restore()
        assertEquals(1, inbox.inserts)
    }

    @Test fun newSystemEventWithUnavailableProviderAlsoArmsTheBackup() {
        inbox.readable = false
        val finished = CountDownLatch(1)
        IncomingSmsRecovery.restore(app, SmsBroadcastCompletion { finished.countDown() }, systemEvent = true)
        assertTrue(finished.await(10, TimeUnit.SECONDS))
        assertEquals(1, app.getSystemService(JobScheduler::class.java).allPendingJobs.size)
        assertEquals(1, shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.size)
        IncomingSmsStore(app).use { assertTrue(it.hasPending()) }
    }

    @Test fun interruptedCommitReusesTheReadProviderRowAfterReopeningTheJournal() {
        inbox.failAfterInsert = true
        assertTrue(IncomingSmsRecovery.drain(app))
        assertEquals(1, inbox.inserts)
        IncomingSmsStore(app).use {
            assertTrue(it.enqueue(sms.copy(receivedAt = 9876)))
            assertEquals(sms, it.pending(sms.key))
        }
        inbox.failAfterInsert = false
        inbox.read = true
        assertFalse(IncomingSmsRecovery.drain(app))
        assertEquals(1, inbox.inserts)
        IncomingSmsStore(app).use {
            assertFalse(it.enqueue(sms))
            assertEquals("READ", it.status()["alert"])
        }
    }
}
