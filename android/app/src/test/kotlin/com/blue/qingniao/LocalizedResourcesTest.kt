package com.blue.qingniao

import android.app.Application
import android.os.LocaleList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class LocalizedResourcesTest {
    private val system = LocaleList.forLanguageTags("en-US,fr-FR")

    @Test fun android12UsesTheWindowConfiguration() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(context.resources.configuration.locales, LocalizedResources.currentLocales(context))
    }

    @Test fun appLocaleComesFirstAndSystemFallbacksAreUnique() {
        val preferred = LocaleList.forLanguageTags("zh-CN,fr-FR")
        val locales = LocalizedResources.preferredLocales(preferred, system)
        assertEquals("zh-CN,fr-FR,en-US", locales.toLanguageTags())
    }

    @Test fun clearingTheOverrideRestoresTheWholeSystemList() {
        assertSame(system, LocalizedResources.preferredLocales(LocaleList.getEmptyLocaleList(), system))
    }
}
