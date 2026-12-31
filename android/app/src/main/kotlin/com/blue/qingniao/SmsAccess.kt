package com.blue.qingniao

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony

object SmsAccess {
    fun isDefaultSmsApp(context: Context): Boolean {
        val roleHeld = runCatching {
            val roles = context.getSystemService(RoleManager::class.java)
            roles?.takeIf { it.isRoleAvailable(RoleManager.ROLE_SMS) }
                ?.isRoleHeld(RoleManager.ROLE_SMS)
        }.getOrNull()
        return roleHeld ?: (systemDefaultPackage(context) == context.packageName)
    }

    fun granted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun roleAvailable(context: Context): Boolean = runCatching {
        context.getSystemService(RoleManager::class.java)?.isRoleAvailable(RoleManager.ROLE_SMS) ?: false
    }.getOrDefault(false)

    fun systemDefaultPackage(context: Context): String? = runCatching {
        Telephony.Sms.getDefaultSmsPackage(context)
    }.getOrNull()

    @Suppress("DEPRECATION") // Int flags support API 31 and 32.
    internal fun smsSettings(context: Context): Intent? {
        val intent = Intent("android.intent.action.MANAGE_DEFAULT_APP")
            .putExtra("android.intent.extra.ROLE_NAME", RoleManager.ROLE_SMS)
        val flags = PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY
        val handler = context.packageManager.resolveActivity(intent, flags)?.activityInfo ?: return null
        if (!handler.exported || handler.permission?.let { !granted(context, it) } == true) return null
        return intent.setClassName(handler.packageName, handler.name)
    }

    // Historical hint only. Descriptions are vendor-specific and must never determine
    // whether we receive, write, or retry an SMS. Do not forward free text to Flutter.
    internal fun lastRecordedStop(context: Context): Long? = runCatching {
        context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(context.packageName, 0, 10)
            .firstOrNull { it.processName == context.packageName && isStop(it.reason, it.description) }
            ?.timestamp
    }.getOrNull()

    internal fun isStop(reason: Int, description: String?): Boolean = when (reason) {
        ApplicationExitInfo.REASON_USER_REQUESTED -> description?.startsWith("[FORCE STOP]") == true
        ApplicationExitInfo.REASON_OTHER -> description?.contains("due to o-stop(", ignoreCase = true) == true
        else -> false
    }

    @Suppress("DEPRECATION") // Int flags support API 31 and 32.
    fun hasRequiredComponents(context: Context): Boolean {
        val manager = context.packageManager
        fun intent(action: String) = Intent(action).setPackage(context.packageName)
        fun smsReceiver(action: String) = manager.queryBroadcastReceivers(intent(action), 0).any {
            it.activityInfo?.exported == true && it.activityInfo.permission == "android.permission.BROADCAST_SMS"
        }
        val mms = intent(Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION)
            .setType("application/vnd.wap.mms-message")

        return smsReceiver(Telephony.Sms.Intents.SMS_DELIVER_ACTION) &&
            smsReceiver(Telephony.Sms.Intents.SMS_RECEIVED_ACTION) &&
            manager.queryBroadcastReceivers(mms, 0).any {
                it.activityInfo?.exported == true && it.activityInfo.permission == "android.permission.BROADCAST_WAP_PUSH"
            } && listOf("sms", "smsto", "mms", "mmsto").all { scheme ->
                val uri = Uri.fromParts(scheme, "", null)
                val send = intent(Intent.ACTION_SENDTO).setData(uri)
                val respond = intent("android.intent.action.RESPOND_VIA_MESSAGE").setData(uri)
                manager.queryIntentActivities(send, PackageManager.MATCH_DEFAULT_ONLY)
                    .any { it.activityInfo?.exported == true } &&
                    manager.queryIntentServices(respond, PackageManager.MATCH_DEFAULT_ONLY).any {
                        it.serviceInfo?.exported == true &&
                            it.serviceInfo.permission == "android.permission.SEND_RESPOND_VIA_MESSAGE"
                    }
            }
    }
}
