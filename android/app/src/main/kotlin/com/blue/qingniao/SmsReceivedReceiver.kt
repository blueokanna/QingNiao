package com.blue.qingniao

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

class SmsReceivedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val app = context.applicationContext
        if (SmsAccess.isDefaultSmsApp(app)) {
            IncomingSmsIntake.receive(app, intent, goAsync(), fromSystemDelivery = false)
            return
        }
        val message = decodeIncomingSms(app, intent) ?: return
        if (message.body.isEmpty()) return
        val completion = SmsBroadcastCompletion(goAsync())
        completion.finishByDeadline()
        try {
            MessageIo.notificationExecutor.execute {
                try {
                    if (!SmsAccess.isDefaultSmsApp(app)) {
                        Notifications.showSms(
                                app,
                                message.address,
                                message.body,
                                message.subscriptionId,
                                -1L
                        )
                    }
                } catch (error: Exception) {
                    Log.w(
                            "IncomingSms",
                            "SMS notification unavailable: ${error.javaClass.simpleName}"
                    )
                } finally {
                    completion.finish()
                }
            }
        } catch (error: Exception) {
            Log.w(
                    "IncomingSms",
                    "SMS notification queue unavailable: ${error.javaClass.simpleName}"
            )
            completion.finish()
        }
    }
}
