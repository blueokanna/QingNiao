package com.blue.qingniao

import android.app.Application
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercises the durable SQLite handoff, including reopening and receipt retention. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class IncomingSmsStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: IncomingSmsStore

    private fun message(id: Int = 1, subscription: Int = 37) = IncomingSms(
        IncomingSms.key(listOf("pdu-$id".toByteArray()), "3gpp", subscription),
        "+12345", "message-$id", 1000L + id, 500L + id, subscription,
        "+54321", 0, true,
    )

    @Before fun setUp() {
        context.deleteDatabase("incoming_sms.db")
        store = IncomingSmsStore(context)
    }

    @After fun tearDown() { store.close() }

    private fun reopen() {
        store.close()
        store = IncomingSmsStore(context)
    }

    @Test fun duplicateBroadcastAfterReopenPreservesOriginalTimeAndSim() {
        val sms = message()
        store.enqueue(sms)
        reopen()
        store.enqueue(sms.copy(receivedAt = 9999))
        store.enqueue(message(subscription = 51))
        val pending = store.pending(20)
        assertEquals(2, pending.size)
        assertEquals(setOf(sms, message(subscription = 51)), pending.toSet())
        assertEquals(sms, store.pending(sms.key))
    }

    @Test fun completedReceiptClearsPrivateContentAndSuppressesReplayAfterReopen() {
        val sms = message()
        assertTrue(store.enqueue(sms))
        store.complete(sms.key, SmsAlert.POSTED)
        reopen()
        assertFalse(store.enqueue(sms.copy(receivedAt = 9999)))
        assertFalse(store.hasPending())
        assertNull(store.pending(sms.key))
        store.readableDatabase.rawQuery(
            "SELECT address,body,service_center,completed_at FROM incoming_sms WHERE receipt_key=?",
            arrayOf(sms.key),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertTrue(cursor.isNull(0))
            assertTrue(cursor.isNull(1))
            assertTrue(cursor.isNull(2))
            assertFalse(cursor.isNull(3))
        }
    }

    @Test fun failedRowsRotateBehindNewMessagesAndRemainRecoverableAfterPruning() {
        val failed = message()
        val fresh = message(2)
        store.enqueue(failed)
        store.attempted(failed.key)
        assertFalse(store.hasUnattempted())
        store.enqueue(fresh)
        reopen()
        assertEquals(listOf(fresh), store.pending(1))
        assertTrue(store.hasUnattempted())
        store.pruneReceipts()
        assertEquals(listOf(fresh, failed), store.pending(20))
    }

    @Test fun receiptLimitsAndExpiryNeverRemovePendingBodies() {
        val pending = message()
        store.enqueue(pending)
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            for (id in 2..1030) {
                val sms = message(id)
                store.enqueue(sms)
                store.complete(sms.key, SmsAlert.POSTED)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        store.pruneReceipts()
        db.rawQuery("SELECT COUNT(*) FROM incoming_sms WHERE completed_at IS NOT NULL", null).use {
            assertTrue(it.moveToFirst())
            assertEquals(1024, it.getInt(0))
        }
        db.execSQL("UPDATE incoming_sms SET completed_at=1 WHERE completed_at IS NOT NULL")
        store.pruneReceipts()
        reopen()
        assertEquals(listOf(pending), store.pending(20))
        store.readableDatabase.rawQuery("SELECT COUNT(*) FROM incoming_sms", null).use {
            assertTrue(it.moveToFirst())
            assertEquals(1, it.getInt(0))
        }
    }

    @Test fun statusSeparatesPendingAndCompletedWithoutExposingMessageData() {
        val first = message()
        val next = message(2)
        assertEquals(0, store.status()["pending"])
        assertNull(store.status()["receivedAt"])
        store.enqueue(first)
        store.complete(first.key, SmsAlert.DISABLED)
        store.enqueue(next)
        reopen()
        val status = store.status()
        assertEquals(setOf("pending", "receivedAt", "completedAt", "alert"), status.keys)
        assertEquals(1, status["pending"])
        assertEquals(next.receivedAt, status["receivedAt"])
        assertNotNull(status["completedAt"])
        assertEquals("DISABLED", status["alert"])
        store.complete(next.key, SmsAlert.POSTED)
        assertEquals("POSTED", store.status()["alert"])
        assertEquals(0, store.status()["pending"])
    }

    @Test fun upgradeKeepsPendingMessagesAndCompletedReceipts() {
        val pending = message(2)
        val completed = message()
        store.enqueue(completed)
        store.enqueue(pending)
        store.complete(completed.key, SmsAlert.POSTED)
        with(store.writableDatabase) {
            execSQL("CREATE TABLE old AS SELECT receipt_key,address,body,received_at,sent_at,sub_id," +
                "service_center,protocol,reply_path,attempted_at,completed_at FROM incoming_sms")
            execSQL("DROP TABLE incoming_sms")
            execSQL("ALTER TABLE old RENAME TO incoming_sms")
            version = 2
        }
        reopen()
        assertEquals(pending, store.pending(pending.key))
        assertFalse(store.enqueue(completed))
        assertNull(store.status()["alert"])
        store.complete(pending.key, SmsAlert.READ)
        assertEquals("READ", store.status()["alert"])
    }
}
