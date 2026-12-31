package com.blue.qingniao

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Telephony
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** A short, coalesced drain plus persisted system retry; no resident service or polling loop. */
internal object IncomingSmsRecovery {
    private const val JOB_ID = 9024
    private const val TAG = "IncomingSms"
    private val drainQueued = AtomicBoolean(false)
    private val requests = IncomingSmsRecoveryRequests()

    fun schedule(context: Context, deliveryFailed: Boolean = false) {
        // Android can accept a job but leave it ineligible in the NEVER standby bucket.
        // Give an actual failed intake one extra chance even when the job is pending.
        if (!requestJob(context) || deliveryFailed) scheduleFallback(context)
    }

    private fun requestJob(context: Context): Boolean = try {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        requests.request({ scheduler.getPendingJob(JOB_ID) != null }) {
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, IncomingSmsRecoveryService::class.java))
                .setPersisted(true)
                .setMinimumLatency(15_000)
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
        }
    } catch (error: Exception) {
        Log.w(TAG, "SMS recovery scheduling failed: ${error.javaClass.simpleName}")
        false
    }

    // Further intakes must not postpone an existing inexact, private wakeup.
    @Synchronized private fun scheduleFallback(context: Context) {
        val intent = Intent(context, IncomingSmsRetryReceiver::class.java)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        try {
            if (PendingIntent.getBroadcast(context, JOB_ID, intent, flags or PendingIntent.FLAG_NO_CREATE) != null) return
            val alarm = PendingIntent.getBroadcast(context, JOB_ID, intent, flags)
            try {
                context.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 30_000L, alarm,
                )
            } catch (error: Exception) {
                alarm.cancel()
                throw error
            }
        } catch (error: Exception) {
            Log.w(TAG, "SMS retry alarm unavailable: ${error.javaClass.simpleName}")
        }
    }

    internal fun jobStarted(): Long = requests.started()

    internal fun jobFinished(generation: Long, retry: Boolean, finish: (Boolean) -> Unit) =
        requests.finish(generation, retry, finish)

    fun restore(context: Context, completion: SmsBroadcastCompletion? = null,
                roleGranted: Boolean = false, systemEvent: Boolean = false) {
        val app = context.applicationContext
        // A new boot, upgrade or role change may request a fresh backup. The alarm
        // itself (and Application.onCreate when it wakes the process) must not rearm it.
        fun ensureJob() {
            if (!requestJob(app) && systemEvent) scheduleFallback(app)
        }
        // Unlike a live delivery, every message here is already durable.
        completion?.finishByDeadline()
        try {
            if (!app.getDatabasePath(IncomingSmsStore.DATABASE_NAME).exists()) {
                completion?.finish()
                return
            }
            MessageIo.smsDeliveryExecutor.execute {
                try {
                    if (!roleGranted && !SmsAccess.isDefaultSmsApp(app)) return@execute
                    if (!IncomingSmsStore(app).use { it.hasPending() }) return@execute
                    ensureJob()
                    // Keep the broadcast alive for the first bounded batch. The provider
                    // and drain() still check current access after a role transition.
                    if (completion == null) drainSoon(app)
                    else if (drain(app) && systemEvent) scheduleFallback(app)
                } catch (error: Exception) {
                    ensureJob()
                    Log.w(TAG, "SMS recovery unavailable: ${error.javaClass.simpleName}")
                } finally {
                    completion?.finish()
                }
            }
        } catch (error: Exception) {
            ensureJob()
            completion?.finish()
            Log.w(TAG, "SMS recovery queue unavailable: ${error.javaClass.simpleName}")
        }
    }

    fun drainSoon(context: Context) {
        if (!drainQueued.compareAndSet(false, true)) return
        val app = context.applicationContext
        try {
            MessageIo.smsDeliveryExecutor.execute {
                // The executor serializes deliveries. Let arrivals during this batch enqueue
                // one successor, including arrivals after pending() took its snapshot.
                drainQueued.set(false)
                if (drain(app)) requestJob(app)
            }
        } catch (error: Exception) {
            drainQueued.set(false)
            requestJob(app)
            Log.w(TAG, "SMS delivery queue unavailable: ${error.javaClass.simpleName}")
        }
    }

    fun deliverPending(context: Context, key: String, fromSystemDelivery: Boolean) {
        IncomingSmsStore(context).use { store ->
            val message = store.pending(key) ?: return
            store.attempted(key)
            delivery(context, store::complete).deliver(message, fromSystemDelivery)
            store.pruneReceipts()
        }
    }

    fun deliverWithoutJournal(context: Context, message: IncomingSms, fromSystemDelivery: Boolean) {
        delivery(context, markComplete = { _, _ -> }).deliver(message, fromSystemDelivery)
    }

    private fun delivery(context: Context, markComplete: (String, SmsAlert) -> Unit) =
        IncomingSmsDelivery(object : IncomingSmsDelivery.Target {
            override fun isDefaultSmsApp() = SmsAccess.isDefaultSmsApp(context)
            override fun persist(message: IncomingSms) = SmsRepository.persistIncoming(context, message)
            override fun complete(key: String, alert: SmsAlert) = markComplete(key, alert)
            override fun notify(message: IncomingSms, saved: SavedIncomingSms) =
                Notifications.showSms(context, message.address, message.body, message.subscriptionId, saved.threadId)
            override fun notificationFailed(error: Exception) {
                Log.w(TAG, "SMS saved; notification unavailable: ${error.javaClass.simpleName}")
            }
        })

    /** Returns whether a later job should retry. A provider call may outlive this batch budget. */
    fun drain(context: Context, stopped: () -> Boolean = { false }): Boolean {
        if (stopped() || !SmsAccess.isDefaultSmsApp(context)) return false
        val deadline = SystemClock.elapsedRealtime() + 5_000
        return try {
            IncomingSmsStore(context).use { store ->
                val delivery = delivery(context, store::complete)
                // Rotate failed rows by attempted_at, so one broken row cannot starve newer SMS.
                var delivered = false
                for (message in store.pending(20)) {
                    if (stopped() || SystemClock.elapsedRealtime() >= deadline) break
                    try {
                        store.attempted(message.key)
                        if (!delivery.deliver(message)) break
                        delivered = true
                    } catch (error: Exception) {
                        // Do not log exceptions/messages that may contain an SMS body or sender.
                        Log.w(TAG, "SMS remains journaled: ${error.javaClass.simpleName}")
                    }
                }
                store.pruneReceipts()
                val pending = store.hasPending() && SmsAccess.isDefaultSmsApp(context)
                if (pending && delivered && !stopped() && store.hasUnattempted()) drainSoon(context)
                pending
            }
        } catch (error: Exception) {
            Log.w(TAG, "SMS journal unavailable: ${error.javaClass.simpleName}")
            true
        }
    }
}

class IncomingSmsRecoveryService : JobService() {
    private val handler = Handler(Looper.getMainLooper())
    private val runs = IncomingSmsJobRuns()

    override fun onStartJob(params: JobParameters): Boolean {
        val stopped = runs.start(params.jobId)
        val generation = IncomingSmsRecovery.jobStarted()
        val app = applicationContext
        MessageIo.smsDeliveryExecutor.execute {
            val retry = IncomingSmsRecovery.drain(app, stopped::get)
            handler.post {
                // Binder supplies different JobParameters objects to start/stop callbacks.
                // An old completion must not remove a replacement job's token.
                if (runs.finish(params.jobId, stopped)) {
                    IncomingSmsRecovery.jobFinished(generation, retry) { reschedule ->
                        jobFinished(params, reschedule)
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runs.stop(params.jobId)
        return true
    }

    override fun onDestroy() {
        runs.stopAll()
        super.onDestroy()
    }
}

class IncomingSmsRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val roleGranted = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> false
            Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED -> {
                val key = Telephony.Sms.Intents.EXTRA_IS_DEFAULT_SMS_APP
                if (intent.hasExtra(key) && !intent.getBooleanExtra(key, false)) return
                intent.hasExtra(key)
            }
            else -> return
        }
        IncomingSmsRecovery.restore(context, SmsBroadcastCompletion(goAsync()), roleGranted, systemEvent = true)
    }
}

class IncomingSmsRetryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        IncomingSmsRecovery.restore(context, SmsBroadcastCompletion(goAsync()))
    }
}
