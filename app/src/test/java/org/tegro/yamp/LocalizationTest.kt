package org.tegro.yamp

import android.app.Application
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.network.LosslessIssue
import org.tegro.yamp.data.network.StreamOffer
import org.tegro.yamp.presentation.player.description
import org.w3c.dom.Element

class TranslationInventoryTest {
    private val cyrillic = Regex("\\p{IsCyrillic}")
    private val argument = Regex("""%(?:(\d+)\$)?[\d.]*([dsf])""")

    private fun arguments(value: String) = argument.findAll(value.replace("%%", ""))
        .mapIndexed { index, match ->
            match.groupValues[1].ifEmpty { (index + 1).toString() } + match.groupValues[2]
        }.toSortedSet()

    private fun inventory(locale: String): Map<String, Set<String>> = buildMap {
        val file = File("src/main/res/values$locale/strings.xml")
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        for (i in 0 until root.childNodes.length) {
            val element = root.childNodes.item(i) as? Element ?: continue
            val key = element.tagName + "/" + element.getAttribute("name")
            if (locale.isEmpty()) assertFalse(key, cyrillic.containsMatchIn(element.textContent))
            val items = element.getElementsByTagName("item")
            val forms = (0 until items.length).map { arguments(items.item(it).textContent) }
            val signature = forms.firstOrNull() ?: arguments(element.textContent)
            forms.forEach { assertEquals(key, signature, it) }
            check(put(key, signature) == null) { "Duplicate $key" }
        }
    }

    @Test
    fun englishAndRussianHaveTheSameKeysAndArguments() {
        val en = inventory("")
        val ru = inventory("-ru")
        assertEquals(en.keys, ru.keys)
        en.forEach { (key, signature) -> assertEquals(key, signature, ru.getValue(key)) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalizedResourcesTest {
    private fun resources(language: String): Resources {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
        return app.createConfigurationContext(config).resources
    }

    @Test
    fun trackCountsUseTheResourceLocale() {
        val en = resources("en")
        val ru = resources("ru")
        val forms = mapOf(
            0 to "треков", 1 to "трек", 2 to "трека", 5 to "треков", 11 to "треков", 12 to "треков",
            14 to "треков", 21 to "трек", 22 to "трека", 25 to "треков", 51 to "трек", 101 to "трек"
        )
        forms.forEach { (n, form) ->
            assertEquals(if (n == 1) "1 track" else "$n tracks", en.getQuantityString(R.plurals.queue_tracks, n, n))
            assertEquals("$n $form", ru.getQuantityString(R.plurals.queue_tracks, n, n))
        }
        assertEquals("Queue", resources("de").getString(R.string.player_queue_title))
    }

    @Test
    fun missingDriveKeepsItsName() {
        assertEquals("21 tracks are on USB", resources("en").getQuantityString(R.plurals.local_queue_absent, 21, 21, "USB"))
        assertEquals("21 трек — на хранилище USB", resources("ru").getQuantityString(R.plurals.local_queue_absent, 21, 21, "USB"))
    }

    @Test
    fun storageAndStreamUnitsUseTheSelectedLocale() {
        val en = resources("en-US")
        val ru = resources("ru-RU")
        assertEquals("1.5 GB", en.getString(R.string.storage_size_gb, 1.5))
        assertEquals("1,5 ГБ", ru.getString(R.string.storage_size_gb, 1.5))
        assertEquals("MP3 · 320 kbps", en.getString(R.string.quality_stream, "MP3", 320))
        assertEquals("MP3 · 320 кбит/с", ru.getString(R.string.quality_stream, "MP3", 320))
    }

    @Test
    fun carNotificationAndWidgetLabelsAreLocalized() {
        val en = resources("en-US")
        val ru = resources("ru-RU")
        assertEquals("Liked", en.getString(R.string.auto_liked))
        assertEquals("Мне нравится", ru.getString(R.string.auto_liked))
        assertEquals("Preparing…", en.getString(R.string.notification_preparing))
        assertEquals("Подготовка…", ru.getString(R.string.notification_preparing))
        assertEquals("Play or pause", en.getString(R.string.widget_cd_play_pause))
        assertEquals("Воспроизведение или пауза", ru.getString(R.string.widget_cd_play_pause))
    }

    @Test
    fun qualityMessagesKeepTheSameReasonAcrossLocales() {
        val en = resources("en")
        val ru = resources("ru")
        val offer = StreamOffer(listOf(StreamOffer.Variant("MP3 128", true)), losslessIssue = LosslessIssue.PREVIEW)
        assertEquals("MP3 128 (preview) (Lossless: Yandex Plus required (preview))", offer.description(en))
        assertEquals("MP3 128 (фрагмент) (Lossless: нужен Яндекс Плюс (превью))", offer.description(ru))
        assertEquals(LosslessIssue.PLUS_REQUIRED_403, LosslessIssue.fromServer("HTTP 403", false))
        assertEquals(LosslessIssue.FORBIDDEN, LosslessIssue.fromServer("HTTP 403", true))
        assertEquals(LosslessIssue.UNAVAILABLE, LosslessIssue.fromServer("no-rights", true))
        assertEquals(LosslessIssue.PLUS_REQUIRED, LosslessIssue.fromServer("not-allowed", false))
        val denied = offer.copy(losslessIssue = LosslessIssue.FORBIDDEN)
        assertEquals("MP3 128 (preview) (Lossless: access restricted (403))", denied.description(en))
        assertEquals("MP3 128 (фрагмент) (Lossless: доступ ограничен (403))", denied.description(ru))
    }
}
