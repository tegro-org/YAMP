package org.tegro.yamp

import android.app.Application
import android.app.LocaleManager
import android.os.LocaleList
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.presentation.main.components.LanguageRow
import org.tegro.yamp.ui.theme.YandexMusicTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppLanguageTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun appInfoAndPickerShareAnOverrideSeparateFromTheDeviceLanguage() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val languages = AppLanguages(app)
        val system = checkNotNull(app.getSystemService(LocaleManager::class.java))
        languages.refresh()
        assertEquals(AppLanguage.SYSTEM, languages.choice.value)
        languages.select(AppLanguage.ENGLISH)
        assertEquals("en", system.applicationLocales.toLanguageTags())
        system.applicationLocales = LocaleList.forLanguageTags("ru-RU")
        languages.refresh()
        assertEquals(AppLanguage.RUSSIAN, languages.choice.value)
        languages.select(AppLanguage.SYSTEM)
        assertTrue(system.applicationLocales.isEmpty)
    }

    @Test
    @Config(sdk = [28])
    fun legacyChoiceSurvivesAColdStartAndSystemClearsIt() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        fun restart() = AppLanguages(app).apply { start() }
        val first = restart()
        first.select(AppLanguage.RUSSIAN)
        val russian = restart()
        assertEquals(AppLanguage.RUSSIAN, russian.choice.value)
        assertEquals("Язык", russian.legacyResources?.getString(R.string.settings_language))
        russian.select(AppLanguage.ENGLISH)
        val english = restart()
        assertEquals("Language", english.legacyResources?.getString(R.string.settings_language))
        english.select(AppLanguage.SYSTEM)
        val system = restart()
        assertEquals(AppLanguage.SYSTEM, system.choice.value)
        assertEquals(null, system.legacyResources)
    }

    @Test
    fun nativeNamesStayReadableAndTheCurrentChoiceDoesNothing() {
        val choices = mutableListOf<AppLanguage>()
        compose.setContent { YandexMusicTheme { LanguageRow(AppLanguage.SYSTEM) { choices.add(it) } } }
        compose.onNodeWithText("System").performClick()
        compose.onNodeWithText("Русский").performClick()
        compose.onNodeWithText("English").performClick()
        assertEquals(listOf(AppLanguage.RUSSIAN, AppLanguage.ENGLISH), choices)
    }

    @Test
    @Config(sdk = [28])
    fun legacyCancellationLeavesTheChoiceAloneAndRestartAppliesItOnce() {
        val choices = mutableListOf<AppLanguage>()
        compose.setContent { YandexMusicTheme { LanguageRow(AppLanguage.ENGLISH) { choices.add(it) } } }
        compose.onNodeWithText("English").performClick()
        compose.onNodeWithText("Restart").assertDoesNotExist()
        compose.onNodeWithText("Русский").performClick()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(choices.isEmpty())
        compose.onNodeWithText("Русский").performClick()
        compose.onNodeWithText("Restart").performClick()
        assertEquals(listOf(AppLanguage.RUSSIAN), choices)
    }
}
