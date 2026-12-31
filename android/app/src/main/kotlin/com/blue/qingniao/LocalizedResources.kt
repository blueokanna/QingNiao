package com.blue.qingniao

import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

fun SharedPreferences.readFlag(key: String, fallback: Boolean): Boolean =
    AppPrefs.bool(this, key, fallback)

object LocalizedResources {
    // Android can recreate a retained task with its old window locales after a
    // language change while the process was dead. Leave the window's other
    // configuration and the user's separate in-app language choice untouched.
    internal fun currentLocales(context: Context): LocaleList {
        val window = context.resources.configuration.locales
        if (Build.VERSION.SDK_INT < 33) return window
        return try {
            val manager = context.getSystemService(LocaleManager::class.java) ?: return window
            preferredLocales(manager.applicationLocales, manager.systemLocales).takeUnless { it.isEmpty } ?: window
        } catch (_: RuntimeException) {
            window
        }
    }

    internal fun preferredLocales(app: LocaleList, system: LocaleList): LocaleList {
        if (app.isEmpty) return system
        if (system.isEmpty) return app
        // Avoid converting via language tags. Some releases serialize a trailing
        // comma when the last input locale is a duplicate.
        val ordered = LinkedHashSet<Locale>(app.size() + system.size())
        for (i in 0 until app.size()) app[i]?.let(ordered::add)
        for (i in 0 until system.size()) system[i]?.let(ordered::add)
        return LocaleList(*ordered.toTypedArray())
    }

    fun text(context: Context, resource: Int): String {
        val language = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
            .getString("locale", "system")
        if (language == null || language == "system") return context.getString(resource)
        val configuration = Configuration(context.resources.configuration)
        configuration.setLocales(LocaleList.forLanguageTags(language))
        return context.createConfigurationContext(configuration).getString(resource)
    }
}
