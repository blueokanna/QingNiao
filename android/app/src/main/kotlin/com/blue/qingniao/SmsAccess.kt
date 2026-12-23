package com.blue.qingniao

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
    fun hasRequiredComponents(context: Context): Boolean {
        val manager = context.packageManager
        fun intent(action: String) = Intent(action).setPackage(context.packageName)
        val sms = intent(Telephony.Sms.Intents.SMS_DELIVER_ACTION)
        val mms = intent(Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION)
            .setType("application/vnd.wap.mms-message")

        return manager.queryBroadcastReceivers(sms, 0).any {
                it.activityInfo?.exported == true && it.activityInfo.permission == "android.permission.BROADCAST_SMS"
            } &&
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
