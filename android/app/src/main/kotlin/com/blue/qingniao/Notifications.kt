package com.blue.qingniao

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.widget.Toast


object Notifications {
    const val KEY_REPLY = "qingniao_reply"
    const val GROUP = "com.blue.qingniao.MESSAGES"
    const val SUMMARY_ID = 4100
    private const val TEST_ID = 4101
    private const val POST_PROMOTED = "android.permission.POST_PROMOTED_NOTIFICATIONS"
    // The extra is the API 36 compatibility path for the API 37 builder method.
    private const val REQUEST_PROMOTION = "android.requestPromotedOngoing"
    private const val EXTRA_ADDRESS = "qingniao.message.address"
    internal const val EXTRA_TAG = "qingniao.notification.tag"

    private fun channelId(subscriptionId: Int): String =
        if (SmsSubscriptionIdentity.validId(subscriptionId)) "messages_$subscriptionId" else "messages_unknown"

    internal fun channelStatus(context: Context): List<Map<String, Any>> =
        context.getSystemService(NotificationManager::class.java).notificationChannels
            .filter { it.id.startsWith("messages_") }
            .map { channel ->
                mapOf(
                    "id" to channel.id,
                    "label" to channel.name.toString(),
                    "enabled" to (channel.importance != NotificationManager.IMPORTANCE_NONE),
                )
            }

    internal fun userEnabled(context: Context): Boolean =
        AppPrefs.bool(context.getSharedPreferences("appearance", Context.MODE_PRIVATE), "notifications", true)

    private fun messageChannel(context: Context, manager: NotificationManager, subscriptionId: Int): NotificationChannel? {
        val id = channelId(subscriptionId)
        val existing = manager.getNotificationChannel(id)
        if (existing?.importance == NotificationManager.IMPORTANCE_NONE) return null
        val label = SimSubscriptions.notificationLabel(context, subscriptionId)
        val description = LocalizedResources.text(context, R.string.notification_messages)
        if (existing?.name == label && existing.description == description) return existing
        val channel = NotificationChannel(id, label, NotificationManager.IMPORTANCE_HIGH).apply {
            this.description = description
            enableVibration(true)
            setShowBadge(true)
        }
        manager.createNotificationChannel(channel)
        return manager.getNotificationChannel(id)?.takeUnless { it.importance == NotificationManager.IMPORTANCE_NONE }
    }

    internal fun postTest(context: Context, selectedChannel: String?): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(TEST_ID)
        if (!userEnabled(context) || !manager.areNotificationsEnabled()) return false
        val channel = if (selectedChannel == null) {
            messageChannel(context, manager, SimSubscriptions.notificationTestId(context))
        } else if (selectedChannel.startsWith("messages_")) {
            manager.getNotificationChannel(selectedChannel)
        } else null
        if (channel == null || channel.importance == NotificationManager.IMPORTANCE_NONE) return false
        val text = LocalizedResources.text(context, R.string.notification_test_body)
        val notification = Notification.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle(LocalizedResources.text(context, R.string.notification_test_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, TEST_ID, NotificationEntry.open(context), PendingIntent.FLAG_IMMUTABLE))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        return try {
            manager.notify(TEST_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    internal fun showSms(
        context: Context,
        address: String,
        body: String,
        subscriptionId: Int,
        threadId: Long,
        allowMessageActions: Boolean = true,
    ): SmsAlert {
        val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
        if (!AppPrefs.bool(prefs, "notifications", true)) return SmsAlert.DISABLED
        val preview = AppPrefs.bool(prefs, "preview", true)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return SmsAlert.DISABLED
        // Blocking suppresses alerts, not the durable inbox copy; unblocking restores visibility.
        AuroraStore(context).use { store ->
            if (store.isBlocked(address) || (threadId >= 0 && store.isMuted(threadId))) return SmsAlert.FILTERED
        }
        val channel = messageChannel(context, manager, subscriptionId) ?: return SmsAlert.DISABLED

        val identity = MessageNotificationIdentity.of(address, subscriptionId)
        val id = identity.id
        val open = NotificationEntry.open(context)
            .setData(Uri.parse(identity.actionUri("open")))
            .putExtra("address", address)
            .putExtra("threadId", threadId)
        val contentIntent = PendingIntent.getActivity(
            context,
            id,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val text = if (preview) body else LocalizedResources.text(context, R.string.notification_new_message)
        fun basic() = Notification.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_stat_message)
            .addExtras(android.os.Bundle().apply { putString(EXTRA_ADDRESS, address) })
            .setContentTitle(address)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)

        try {
            val otp = if (preview) extractOtp(context, body) else null
            val builder = basic().setSubText(channel.name)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setGroup(GROUP)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
            if (allowMessageActions) builder.addAction(replyAction(context, identity, address, subscriptionId))
            if (otp != null) builder.addAction(copyAction(context, identity, otp))
            if (allowMessageActions) builder.addAction(readAction(context, identity, address, threadId))

            val promoted = allowMessageActions && channel.importance > NotificationManager.IMPORTANCE_MIN &&
                AppPrefs.bool(prefs, "fluidCloud", true) && promotionActive(context)
            if (promoted && Build.VERSION.SDK_INT >= 36) {
                builder.setOngoing(true).setAutoCancel(false)
                    .setShortCriticalText(if (otp != null) "OTP" else "SMS")
                    .addExtras(android.os.Bundle().apply { putBoolean(REQUEST_PROMOTION, true) })
                if (!runCatching { builder.build().hasPromotableCharacteristics() }.getOrDefault(false)) {
                    builder.setOngoing(false).setAutoCancel(true).setShortCriticalText(null)
                    builder.addExtras(android.os.Bundle().apply { putBoolean(REQUEST_PROMOTION, false) })
                }
            }
            manager.notify(identity.tag, id, builder.build())
        } catch (_: RuntimeException) {
            // A vendor may reject live updates or one of the actions. Keep the same
            // identity, channel, lock-screen visibility and preview policy.
            if (!manager.areNotificationsEnabled()) return SmsAlert.DISABLED
            manager.notify(identity.tag, id, basic().build())
            return SmsAlert.POSTED
        }

        try {
            val summary = Notification.Builder(context, channel.id)
                .setSmallIcon(R.drawable.ic_stat_message)
                .setContentTitle(LocalizedResources.text(context, R.string.app_name))
                .setContentText(LocalizedResources.text(context, R.string.notification_new_message))
                .setContentIntent(PendingIntent.getActivity(context, SUMMARY_ID, NotificationEntry.open(context), PendingIntent.FLAG_IMMUTABLE))
                .setGroup(GROUP)
                .setGroupSummary(true)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
                .build()
            manager.notify(SUMMARY_ID, summary)
        } catch (_: RuntimeException) {
            // The individual notification was already accepted.
        }
        return SmsAlert.POSTED
    }

    private fun replyAction(context: Context, identity: MessageNotificationIdentity, address: String,
                            subscriptionId: Int): Notification.Action {
        val replyIntent = Intent(context, ReplyReceiver::class.java)
            .setData(Uri.parse(identity.actionUri("reply")))
            .putExtra(EXTRA_TAG, identity.tag)
            .putExtra("address", address)
            .putExtra("sub", subscriptionId)
            .putExtra("notif", identity.id)
        val replyPending = PendingIntent.getBroadcast(
            context,
            identity.id,
            replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        return Notification.Action.Builder(
            Icon.createWithResource(context, android.R.drawable.ic_menu_send),
            LocalizedResources.text(context, R.string.notification_reply),
            replyPending,
        ).addRemoteInput(RemoteInputBuilder.build(context)).setAuthenticationRequired(true).build()
    }

    private fun readAction(context: Context, identity: MessageNotificationIdentity, address: String,
                           threadId: Long): Notification.Action {
        val readIntent = Intent(context, MarkReadReceiver::class.java)
            .setData(Uri.parse(identity.actionUri("read")))
            .putExtra(EXTRA_TAG, identity.tag)
            .putExtra("address", address)
            .putExtra("thread", threadId)
            .putExtra("notif", identity.id)
        val readPending = PendingIntent.getBroadcast(
            context,
            identity.id,
            readIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Action.Builder(
            Icon.createWithResource(context, android.R.drawable.ic_menu_view),
            LocalizedResources.text(context, R.string.notification_mark_read),
            readPending,
        ).setAuthenticationRequired(true).build()
    }

    private fun copyAction(context: Context, identity: MessageNotificationIdentity, code: String): Notification.Action {
        val copy = Intent(context, CopyOtpReceiver::class.java)
            .setData(Uri.parse(identity.actionUri("copy")))
            .putExtra(EXTRA_TAG, identity.tag)
            .putExtra("code", code)
            .putExtra("notif", identity.id)
        return Notification.Action.Builder(
            Icon.createWithResource(context, android.R.drawable.ic_menu_edit),
            LocalizedResources.text(context, R.string.notification_copy_code),
            PendingIntent.getBroadcast(context, identity.id, copy, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
        ).setAuthenticationRequired(true).build()
    }

    fun showProgress(
        context: Context,
        address: String,
        text: String,
        subscriptionId: Int,
        notificationId: Int,
    ) {
        val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
        if (!AppPrefs.bool(prefs, "notifications", true)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        val channel = messageChannel(context, manager, subscriptionId) ?: return
        val open = NotificationEntry.open(context).putExtra("address", address)
        val contentIntent = PendingIntent.getActivity(
            context,
            notificationId,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setSubText(channel.name)
            .setContentTitle(address.ifBlank { "MMS" })
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setProgress(0, 0, true)
            .setGroup(GROUP)
        try {
            manager.notify(notificationId, builder.build())
        } catch (_: SecurityException) {

        }
    }

    
    fun canPromote(context: Context): Boolean {
        return Build.VERSION.SDK_INT >= 36 && context.checkSelfPermission(POST_PROMOTED) == PackageManager.PERMISSION_GRANTED
    }

    
    fun promotionActive(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36 || !canPromote(context)) return false
        return runCatching {
            context.getSystemService(NotificationManager::class.java).canPostPromotedNotifications()
        }.getOrDefault(false)
    }

    fun fluidCloudEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
        return AppPrefs.bool(prefs, "fluidCloud", true) && canPromote(context)
    }

    fun markReplied(context: Context, address: String, notificationId: Int, tag: String? = null) {
        cancel(context, notificationId, tag)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, "Replied to $address", Toast.LENGTH_SHORT).show()
        }
    }

    /** A conversation can contain receipts on several subscriptions. */
    fun cancelForAddress(context: Context, address: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        try {
            manager.activeNotifications.filter { status ->
                val notification = status.notification
                notification.extras.getString(EXTRA_ADDRESS) == address ||
                    // Match legacy untagged SMS only; a coincidentally equal progress ID
                    // or another sender's hash must not clear an unrelated notification.
                    (status.tag == null && status.id == address.hashCode() &&
                        notification.category == Notification.CATEGORY_MESSAGE &&
                        notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == address)
            }.forEach { manager.cancel(it.tag, it.id) }
            clearSummaryIfEmpty(manager)
        } catch (_: Exception) { }
    }

    fun cancel(context: Context, notificationId: Int, tag: String? = null) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(tag, notificationId)
        clearSummaryIfEmpty(manager)
    }

    private fun clearSummaryIfEmpty(manager: NotificationManager) {
        try {
            val remaining = manager.activeNotifications.any { status ->
                (status.id != SUMMARY_ID || status.tag != null) && status.notification.group == GROUP
            }
            if (!remaining) manager.cancel(SUMMARY_ID)
        } catch (_: Exception) { }
    }
}


private object RemoteInputBuilder {
    fun build(context: Context) = android.app.RemoteInput.Builder(Notifications.KEY_REPLY)
        .setLabel(LocalizedResources.text(context, R.string.notification_reply))
        .setAllowFreeFormInput(true)
        .build()
}


private val otpPattern = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")

private fun extractOtp(context: Context, body: String): String? {
    val lower = body.lowercase()
    val keywords = context.resources.getStringArray(R.array.verification_keywords)
    if (keywords.none { lower.contains(it) }) return null
    val code = otpPattern.findAll(body).take(2).singleOrNull()?.groupValues?.get(1) ?: return null
    if (code.length == 4 && (code.startsWith("19") || code.startsWith("20"))) return null
    return code
}

class CopyOtpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = intent.getStringExtra("code") ?: return
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val clip = ClipData.newPlainText("Verification code", code)
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        clipboard.setPrimaryClip(clip)
        Notifications.cancel(context, intent.getIntExtra("notif", code.hashCode()),
            intent.getStringExtra(Notifications.EXTRA_TAG))
        if (Build.VERSION.SDK_INT < 33) Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, LocalizedResources.text(context, R.string.notification_code_copied), Toast.LENGTH_SHORT).show()
        }
    }
}

class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val results = android.app.RemoteInput.getResultsFromIntent(intent) ?: return
        val text = results.getCharSequence(Notifications.KEY_REPLY)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val address = intent.getStringExtra("address") ?: return
        val subscriptionId = intent.getIntExtra("sub", -1)
        val notificationId = intent.getIntExtra("notif", address.hashCode())
        val pending = goAsync()
        MessageIo.receiverExecutor.execute {
            try {
                check(SmsAccess.isDefaultSmsApp(context))
                MessageStore(context).use { store ->
                    val subscription = if (subscriptionId >= 0) {
                        subscriptionId
                    } else {
                        SubscriptionManager.getDefaultSmsSubscriptionId()
                    }
                    SmsTransport.send(context, store, address, text, subscription)
                }
                Notifications.markReplied(context, address, notificationId, intent.getStringExtra(Notifications.EXTRA_TAG))
            } catch (error: Exception) {
                MessageNotifications.show(
                    context,
                    address,
                    LocalizedResources.text(context, R.string.notification_failed),
                    notificationId + 9000,
                )
            } finally {
                pending.finish()
            }
        }
    }
}

class MarkReadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val threadId = intent.getLongExtra("thread", -1)
        val address = intent.getStringExtra("address")
        val notificationId = intent.getIntExtra("notif", address?.hashCode() ?: 0)
        val tag = intent.getStringExtra(Notifications.EXTRA_TAG)
        val pending = SmsBroadcastCompletion(goAsync())
        pending.finishByDeadline()
        MessageIo.receiverExecutor.execute {
            try {
                if (!SmsAccess.isDefaultSmsApp(context)) return@execute
                val values = ContentValues().apply {
                    put("read", 1)
                    put("seen", 1)
                }
                if (threadId >= 0) {
                    val args = arrayOf(threadId.toString())
                    val selection = "thread_id=? AND read=0"
                    context.contentResolver.update(Telephony.Sms.CONTENT_URI, values, selection, args)
                    context.contentResolver.update(Telephony.Mms.CONTENT_URI, values, selection, args)
                } else if (address != null) {
                    context.contentResolver.update(Telephony.Sms.CONTENT_URI, values, "address=? AND read=0", arrayOf(address))
                }
                if (address != null) Notifications.cancelForAddress(context, address)
                else Notifications.cancel(context, notificationId, tag)
            } catch (error: Exception) {
                android.util.Log.w("MessageNotifications", "Mark read unavailable: ${error.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }
}
