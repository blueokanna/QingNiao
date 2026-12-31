package com.blue.qingniao

import android.app.Application
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class SmsSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val page = ComponentName("com.android.settings", "com.android.settings.SmsRolePicker")

    private fun registerPicker(exported: Boolean = true, permission: String? = null) {
        val info = ActivityInfo().apply {
            name = page.className
            packageName = page.packageName
            applicationInfo = ApplicationInfo().apply {
                packageName = page.packageName
                flags = ApplicationInfo.FLAG_SYSTEM
            }
            this.exported = exported
            this.permission = permission
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(
            Intent("android.intent.action.MANAGE_DEFAULT_APP"),
            ResolveInfo().apply { activityInfo = info; isDefault = true },
        )
    }

    @Test fun usableSystemPickerReceivesOnlyTheSmsRole() {
        registerPicker()
        val intent = checkNotNull(SmsAccess.smsSettings(app))
        assertEquals(page, intent.component)
        assertEquals(RoleManager.ROLE_SMS, intent.getStringExtra("android.intent.extra.ROLE_NAME"))
    }

    @Test fun permissionControllerRequiringPrivilegedAccessFallsBackToTheList() {
        registerPicker(permission = "android.permission.MANAGE_ROLE_HOLDERS")
        assertNull(SmsAccess.smsSettings(app))
    }

    @Test fun missingOrPrivateSystemPickerFallsBackToTheList() {
        assertNull(SmsAccess.smsSettings(app))
        registerPicker(exported = false)
        assertNull(SmsAccess.smsSettings(app))
    }
}
