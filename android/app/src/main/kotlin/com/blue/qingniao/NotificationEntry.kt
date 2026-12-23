package com.blue.qingniao

import android.content.ComponentName
import android.content.Context
import android.content.Intent

internal object NotificationEntry {
    private const val ALIAS = "com.blue.qingniao.NotificationEntry"

    private fun component(context: Context) =
        ComponentName(context, ALIAS)

    fun open(context: Context) = Intent().setComponent(component(context))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun isFromNotification(context: Context, intent: Intent) = intent.component == component(context)
}
