package com.blue.qingniao

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Telephony
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class IncomingSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val app = context.applicationContext
        val completion = SmsBroadcastCompletion(goAsync())
        MessageIo.smsIntakeExecutor.execute {
            val message = decodeIncomingSms(app, intent)
            if (message == null) {
                completion.finish()
                return@execute
            }
            val journaled = try {
                IncomingSmsStore(app).use { it.enqueue(message) }
                true
            } catch (error: Exception) {
                Log.e("IncomingSms", "Unable to journal incoming SMS: ${error.javaClass.simpleName}")
                false
            }
            if (journaled) {
                IncomingSmsRecovery.schedule(app)
                completion.finishByDeadline()
            }
            MessageIo.smsDeliveryExecutor.execute {
                try {
                    if (journaled) IncomingSmsRecovery.deliverPending(app, message.key)
                    else IncomingSmsRecovery.deliverWithoutJournal(app, message)
                } catch (error: Exception) {
                    if (journaled) {
                        Log.w("IncomingSms", "SMS remains journaled: ${error.javaClass.simpleName}")
                        IncomingSmsRecovery.schedule(app)
                    } else {
                        Log.e("IncomingSms", "Both SMS storage paths failed: ${error.javaClass.simpleName}")
                        try {
                            MessageNotifications.show(app, "", "Unable to save message. Check permissions and storage.", 9023)
                        } catch (alertError: Exception) {
                            Log.w("IncomingSms", "Storage alert unavailable: ${alertError.javaClass.simpleName}")
                        }
                    }
                } finally {
                    completion.finish()
                }
            }
        }
    }
}

private val receivedTimes = AtomicLong(0)

internal fun decodeIncomingSms(context: Context, intent: Intent): IncomingSms? = try {
    val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
    if (parts.isNullOrEmpty()) null else {
        val subscription = SimSubscriptions.incomingId(context, intent)
        val first = parts[0]
        val pdus = ArrayList<ByteArray>(parts.size)
        val body = StringBuilder()
        for (part in parts) {
            pdus.add(requireNotNull(part.pdu))
            body.append(part.messageBody.orEmpty())
        }
        IncomingSms(
            IncomingSms.key(pdus, intent.getStringExtra("format"),
                subscription, SimSubscriptions.incomingSlot(intent)),
            first.originatingAddress ?: "Unknown number",
            body.toString(),
            receivedTimes.updateAndGet { maxOf(System.currentTimeMillis(), it + 1) },
            first.timestampMillis, subscription,
            first.serviceCenterAddress, first.protocolIdentifier, first.isReplyPathPresent,
        )
    }
} catch (error: Exception) {
    Log.w("IncomingSms", "Invalid SMS broadcast: ${error.javaClass.simpleName}")
    null
}

internal class SmsBroadcastCompletion(
    receivedAt: Long = SystemClock.uptimeMillis(),
    processStartedAt: Long = Process.getStartUptimeMillis(),
    private val onFinish: () -> Unit,
) {
    constructor(pending: BroadcastReceiver.PendingResult) : this(onFinish = pending::finish)

    private val finished = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    // Android starts the broadcast clock before forking a cold process. A newly
    // started process has already spent part of the foreground broadcast budget.
    private val deadline = if (receivedAt - processStartedAt in 0L..10_000L) {
        processStartedAt + 8_000
    } else receivedAt + 8_000
    private val timeout = Runnable {
        Log.w("IncomingSms", "SMS broadcast handoff exceeded its time budget")
        finish()
    }

    // For SMS_DELIVER, arm only after committing the journal and requesting recovery.
    fun finishByDeadline() { handler.postAtTime(timeout, deadline) }

    fun finish() {
        if (finished.compareAndSet(false, true)) {
            handler.removeCallbacks(timeout)
            onFinish()
        }
    }
}

object MessageNotifications {
    fun show(context: Context, address: String, text: String, id: Int) {
        val preferences = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
        if (!preferences.readFlag("notifications", true)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("incoming", LocalizedResources.text(context, R.string.notification_messages), NotificationManager.IMPORTANCE_HIGH))
        val open = Intent(context, MainActivity::class.java).putExtra("address", address)
        val action = PendingIntent.getActivity(context, id, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, "incoming").setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle(LocalizedResources.text(context, R.string.app_name))
            .setContentText(if (preferences.readFlag("preview", true)) text else LocalizedResources.text(context, R.string.notification_new_message))
            .setContentIntent(action)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true).build()
        try { manager.notify(id, notification) } catch (_: SecurityException) { }
    }
}
