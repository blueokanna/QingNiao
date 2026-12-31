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
import android.telephony.TelephonyManager
import android.util.Log
import android.util.LruCache
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class IncomingSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        IncomingSmsIntake.receive(context.applicationContext, intent, goAsync(), fromSystemDelivery = true)
    }
}

internal object IncomingSmsIntake {
    // Preserve the provider lookup timestamp if the journal is temporarily unavailable
    // between SMS_DELIVER and SMS_RECEIVED. Access is confined to the intake executor.
    private val recent = LruCache<String, Long>(64)

    fun receive(app: Context, intent: Intent, pending: BroadcastReceiver.PendingResult, fromSystemDelivery: Boolean) {
        val completion = SmsBroadcastCompletion(pending)
        try {
            MessageIo.smsIntakeExecutor.execute {
                var handedOff = false
                try {
                    val canPersist = fromSystemDelivery || SmsAccess.isDefaultSmsApp(app)
                    val decoded = decodeIncomingSms(app, intent) ?: return@execute
                    if (!canPersist) {
                        if (decoded.body.isEmpty()) return@execute
                        completion.finishByDeadline()
                        MessageIo.notificationExecutor.execute {
                            try {
                                if (!SmsAccess.isDefaultSmsApp(app)) {
                                    Notifications.showSms(app, decoded.address, decoded.body, decoded.subscriptionId,
                                        threadId = -1, allowMessageActions = false)
                                }
                            } catch (error: Exception) {
                                Log.w("IncomingSms", "SMS notification unavailable: ${error.javaClass.simpleName}")
                            } finally {
                                completion.finish()
                            }
                        }
                        handedOff = true
                        return@execute
                    }
                    val receivedAt = recent[decoded.key] ?: decoded.receivedAt.also { recent.put(decoded.key, it) }
                    val message = decoded.copy(receivedAt = receivedAt)
                    val journaled = try {
                        if (!IncomingSmsStore(app).use { it.enqueue(message) }) return@execute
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
                        deliver(app, message, journaled, fromSystemDelivery, completion)
                    }
                    handedOff = true
                } catch (error: Exception) {
                    Log.e("IncomingSms", "SMS intake failed: ${error.javaClass.simpleName}")
                } finally {
                    if (!handedOff) completion.finish()
                }
            }
        } catch (error: Exception) {
            Log.e("IncomingSms", "SMS intake unavailable: ${error.javaClass.simpleName}")
            completion.finish()
        }
    }

    private fun deliver(app: Context, message: IncomingSms, journaled: Boolean,
                        fromSystemDelivery: Boolean, completion: SmsBroadcastCompletion) {
        try {
            if (journaled) IncomingSmsRecovery.deliverPending(app, message.key, fromSystemDelivery)
            else IncomingSmsRecovery.deliverWithoutJournal(app, message, fromSystemDelivery)
        } catch (error: Exception) {
            if (journaled) {
                Log.w("IncomingSms", "SMS remains journaled: ${error.javaClass.simpleName}")
                IncomingSmsRecovery.schedule(app, deliveryFailed = true)
            } else {
                Log.e("IncomingSms", "Both SMS storage paths failed: ${error.javaClass.simpleName}")
                try {
                    MessageNotifications.show(app, "", LocalizedResources.text(app, R.string.notification_retry), 9023)
                } catch (alertError: Exception) {
                    Log.w("IncomingSms", "Storage alert unavailable: ${alertError.javaClass.simpleName}")
                }
            }
        } finally {
            completion.finish()
        }
    }
}

private val receivedTimes = AtomicLong(0)

internal fun decodeIncomingSms(context: Context, intent: Intent): IncomingSms? = try {
    val subscription = SimSubscriptions.incomingId(context, intent)
    // Some ROMs omit the format on SMS_RECEIVED. The framework rejects null
    // formats before its GSM/CDMA fallback, even for an otherwise valid PDU.
    val format = when (val supplied = intent.getStringExtra("format")?.trim()?.lowercase()) {
        "3gpp", "3gpp2" -> supplied
        else -> {
            val cdma = runCatching {
                val phones = context.getSystemService(TelephonyManager::class.java)
                val phone = if (SmsSubscriptionIdentity.validId(subscription))
                    phones.createForSubscriptionId(subscription) else phones
                phone.phoneType == TelephonyManager.PHONE_TYPE_CDMA
            }.getOrDefault(false)
            if (cdma) "3gpp2" else "3gpp"
        }
    }
    val normalized = if (format == intent.getStringExtra("format")) intent
        else Intent(intent).putExtra("format", format)
    val parts = Telephony.Sms.Intents.getMessagesFromIntent(normalized)
    if (parts.isNullOrEmpty()) null else {
        val first = parts[0]
        val pdus = ArrayList<ByteArray>(parts.size)
        val body = StringBuilder()
        for (part in parts) {
            pdus.add(requireNotNull(part.pdu))
            body.append(part.messageBody.orEmpty())
        }
        IncomingSms(
            IncomingSms.key(pdus, format, subscription, SimSubscriptions.incomingSlot(intent)),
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
        val open = NotificationEntry.open(context).putExtra("address", address)
        val action = PendingIntent.getActivity(context, id, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, "incoming").setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle(LocalizedResources.text(context, R.string.app_name))
            .setContentText(if (preferences.readFlag("preview", true)) text else LocalizedResources.text(context, R.string.notification_new_message))
            .setContentIntent(action)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true).build()
        try { manager.notify(id, notification) } catch (_: SecurityException) { }
    }
}
