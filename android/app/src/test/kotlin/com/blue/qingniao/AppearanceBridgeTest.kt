package com.blue.qingniao

import android.app.Activity
import android.app.Application
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class AppearanceBridgeTest {
    @Test fun codeRecyclingCanBeEnabledAndDisabledAcrossBridgeRecreation() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            fun call(method: String, args: Any? = null): Any? {
                var reply: Any? = null
                val result = object : MethodChannel.Result {
                    override fun success(value: Any?) { reply = value }
                    override fun error(code: String, message: String?, details: Any?) = throw AssertionError(code)
                    override fun notImplemented() = throw AssertionError(method)
                }
                assertTrue(AppearanceBridge(controller.get()).handle(MethodCall(method, args), result))
                return reply
            }

            for (value in listOf("true", "false")) {
                call("settingsSet", mapOf("key" to "recycleReadCodes", "value" to value))
                assertEquals(value, (call("settingsAll") as Map<*, *>)["recycleReadCodes"])
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
