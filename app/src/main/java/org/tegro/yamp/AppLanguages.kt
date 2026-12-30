package org.tegro.yamp

import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AppLanguage(val tag: String) {
    SYSTEM(""), ENGLISH("en"), RUSSIAN("ru");

    companion object {
        fun fromTag(tag: String): AppLanguage {
            val language = Locale.forLanguageTag(tag).language
            return entries.firstOrNull { it.tag == language } ?: SYSTEM
        }
    }
}

/** Android owns the selection from API 33. Only older devices need a local preference. */
@Singleton
class AppLanguages @Inject constructor(private val app: Application) {
    private val preferences by lazy { app.getSharedPreferences("app_language", Context.MODE_PRIVATE) }
    private val selected = MutableStateFlow(AppLanguage.SYSTEM)
    val choice = selected.asStateFlow()
    private val effective = MutableStateFlow(app.resources.configuration.locales)
    val locales = effective.asStateFlow()

    @Volatile
    internal var legacyResources: Resources? = null
        private set

    fun start() {
        if (Build.VERSION.SDK_INT < 33) {
            // Needed before the first activity attaches its base context. Read once per process.
            applyLegacy(AppLanguage.fromTag(preferences.getString(KEY, null).orEmpty()))
        } else {
            refresh()
            // Hand the old choice to Android once after an OS upgrade.
            CoroutineScope(Dispatchers.IO).launch {
                val saved = preferences.getString(KEY, null) ?: return@launch
                withContext(Dispatchers.Main) {
                    if (manager().applicationLocales.isEmpty) setSystemChoice(AppLanguage.fromTag(saved))
                }
                preferences.edit { remove(KEY) }
            }
        }
    }

    /** App info may change the selection even when the effective locale stays the same. */
    fun refresh() {
        effective.value = app.resources.configuration.locales
        if (Build.VERSION.SDK_INT >= 33) {
            val list = manager().applicationLocales
            selected.value = if (list.isEmpty) AppLanguage.SYSTEM else AppLanguage.fromTag(list[0].toLanguageTag())
        }
    }

    fun select(language: AppLanguage) {
        if (language == selected.value) return
        if (Build.VERSION.SDK_INT >= 33) {
            setSystemChoice(language)
        } else {
            preferences.edit {
                if (language == AppLanguage.SYSTEM) remove(KEY) else putString(KEY, language.tag)
            }
            applyLegacy(language)
        }
    }

    private fun applyLegacy(language: AppLanguage) {
        legacyResources = if (language == AppLanguage.SYSTEM) null else app.baseContext.localized(language).resources
        effective.value = (legacyResources ?: app.baseContext.resources).configuration.locales
        selected.value = language
    }

    private companion object { const val KEY = "language" }

    @RequiresApi(33)
    private fun manager(): LocaleManager = checkNotNull(app.getSystemService(LocaleManager::class.java))

    @RequiresApi(33)
    private fun setSystemChoice(language: AppLanguage) {
        manager().applicationLocales = LocaleList.forLanguageTags(language.tag)
        refresh()
    }
}

internal fun Context.localized(language: AppLanguage): Context =
    createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(language.tag)) })
