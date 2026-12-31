package com.blue.qingniao

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.app.job.JobScheduler
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class IncomingSmsSchedulingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val jobs get() = app.getSystemService(JobScheduler::class.java)
    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java))

    @Test fun normalReceiptsShareAPersistedJobAndDoNotArmAlarms() {
        repeat(4) { IncomingSmsRecovery.schedule(app) }
        val job = jobs.allPendingJobs.single()
        assertTrue(job.isPersisted)
        assertEquals(IncomingSmsRecoveryService::class.java.name, job.service.className)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun failedDeliveryGetsOneBackupEvenWhenAndroidAcceptedTheJob() {
        IncomingSmsRecovery.schedule(app)
        val job = jobs.allPendingJobs.single()
        IncomingSmsRecovery.schedule(app, deliveryFailed = true)
        val first = alarms.scheduledAlarms.single()
        SystemClock.sleep(1000)
        IncomingSmsRecovery.schedule(app, deliveryFailed = true)
        IncomingSmsRecovery.schedule(app)
        assertSame(job, jobs.allPendingJobs.single())
        assertSame(first, alarms.scheduledAlarms.single())
        assertNotEquals(0, shadowOf(checkNotNull(first.operation)).flags and PendingIntent.FLAG_ONE_SHOT)
    }

    @Test fun schedulerRejectionUsesOnePrivateInexactAlarmWithoutPostponingIt() {
        shadowOf(jobs).failOnJob(9024)
        IncomingSmsRecovery.schedule(app)
        val first = alarms.scheduledAlarms.single()
        SystemClock.sleep(1000)
        IncomingSmsRecovery.schedule(app)
        assertTrue(jobs.allPendingJobs.isEmpty())
        assertSame(first, alarms.scheduledAlarms.single())
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, first.type)
        assertTrue(first.isAllowWhileIdle)
        assertNotEquals(0L, first.windowLengthMs)
        val operation = checkNotNull(first.operation)
        assertTrue(operation.isImmutable)
        val intent = shadowOf(operation).savedIntent
        assertEquals(IncomingSmsRetryReceiver::class.java.name, intent.component?.className)
        assertNull(intent.extras)
    }

    @Test fun failedAlarmRegistrationDoesNotLeaveAStalePendingIntent() {
        shadowOf(jobs).failOnJob(9024)
        val unavailable = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.ALARM_SERVICE) throw SecurityException("Alarm service unavailable")
                return super.getSystemService(name)
            }
        }
        IncomingSmsRecovery.schedule(unavailable)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        IncomingSmsRecovery.schedule(app)
        assertEquals(1, alarms.scheduledAlarms.size)
    }
}
