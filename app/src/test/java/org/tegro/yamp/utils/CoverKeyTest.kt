package org.tegro.yamp.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The key one image has at every size (5c-3): a cover key and the URL a screen loads for it meet in one form. */
class CoverKeyTest {
    private val jellyfinKey = "https://srv.example/Items/7/Images/Primary?fillWidth={px}&fillHeight={px}&quality=90&tag=t"
    /** A Jellyfin key without its server: the form every address of the same image has. */
    private val jellyfinForm = "Items/7/Images/Primary?fillWidth={px}&fillHeight={px}&quality=90&tag=t"
    private val yandexKey = "avatars.yandex.net/get-music-content/1/abc/%%"

    @Test
    fun aJellyfinCoverIsTheSameKeyAtEverySize() {
        for (size in CoverSize.entries) {
            assertEquals(jellyfinForm, normalizeCoverKey(jellyfinKey.toCoverUrl(size)!!))
        }
        assertEquals("a key is already in its form", jellyfinForm, normalizeCoverKey(jellyfinForm))
        assertEquals(jellyfinForm, normalizeCoverKey(jellyfinKey))
    }

    @Test
    fun aJellyfinCoverIsTheSameKeyOnEveryServerAddress() {
        // The server's address changed once: the queue kept the old one, the download the new one (fake hosts only)
        val addresses = listOf(
            "https://old.example.invalid",
            "https://new.example.test",
            "http://192.0.2.7:8096",
            "https://example.test:8920",
            "https://user@example.test",
            // behind a reverse proxy's sub-path
            "https://proxy.example.test/jellyfin",
            "https://proxy.example.test:8443/media/jf/"
        )
        val keys = addresses.map { it.trimEnd('/') + "/Items/7/Images/Primary?fillWidth={px}&fillHeight={px}&quality=90&tag=t" }
        for (key in keys) {
            assertEquals(key, jellyfinForm, normalizeCoverKey(key))
            for (size in CoverSize.entries) assertEquals(key, jellyfinForm, normalizeCoverKey(key.toCoverUrl(size)!!))
            assertTrue(key, isCoverTemplate(key))
        }
        assertEquals("one key from every host", 1, keys.map(::normalizeCoverKey).toSet().size)
    }

    @Test
    fun aJellyfinKeyKeepsItsIdItsImageTypeAndItsTag() {
        val host = "https://srv.example.test"
        // a different image is a different key: the id, the image type and the tag count
        assertNotEquals(normalizeCoverKey("$host/Items/7/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"), normalizeCoverKey("$host/Items/8/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"))
        assertNotEquals(normalizeCoverKey("$host/Items/7/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"), normalizeCoverKey("$host/Items/7/Images/Backdrop?fillWidth={px}&fillHeight={px}&tag=a"))
        assertNotEquals(normalizeCoverKey("$host/Items/7/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"), normalizeCoverKey("$host/Items/7/Images/Primary?fillWidth={px}&fillHeight={px}&tag=b"))
        assertEquals("Items/7/Images/Primary/0?fillWidth={px}&fillHeight={px}&tag=a", normalizeCoverKey("$host/Items/7/Images/Primary/0?fillWidth=1000&fillHeight=1000&tag=a"))
        // a URL with no size at all stays without one (it is the one image the server sends)
        assertEquals("Items/7/Images/Primary?tag=a", normalizeCoverKey("$host/Items/7/Images/Primary?tag=a"))
        // a sized URL equals its template; an odd size stays as it is (but loses its host like every Jellyfin image)
        for (px in listOf(200, 400, 1000)) {
            assertEquals("Items/7/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a", normalizeCoverKey("$host/Items/7/Images/Primary?fillWidth=$px&fillHeight=$px&tag=a"))
        }
        assertEquals("Items/7/Images/Primary?fillWidth=300&fillHeight=300&tag=a", normalizeCoverKey("$host/Items/7/Images/Primary?fillWidth=300&fillHeight=300&tag=a"))
    }

    @Test
    fun aUrlThatOnlyMentionsAJellyfinPathInItsQueryIsNotOne() {
        val other = "https://example.test/pic?u=/Items/7/Images/Primary&fillWidth=400&fillHeight=400"
        assertEquals("https://example.test/pic?u=/Items/7/Images/Primary&fillWidth={px}&fillHeight={px}", normalizeCoverKey(other))
        assertFalse(isCoverTemplate("https://example.test/pic?u=/Items/7/Images/Primary"))
        assertEquals("https://example.test/pic?u=/Items/7/Images/Primary", normalizeCoverKey("https://example.test/pic?u=/Items/7/Images/Primary"))
        // not an image path
        assertEquals("https://example.test/Items/7/Download", normalizeCoverKey("https://example.test/Items/7/Download"))
        assertFalse(isCoverTemplate("https://example.test/Items/7/Download"))
    }

    @Test
    fun aYandexCoverIsTheSameKeyAtEverySizeWhateverItsScheme() {
        for (size in CoverSize.entries) {
            assertEquals(yandexKey, normalizeCoverKey(yandexKey.toCoverUrl(size)!!))
        }
        assertEquals(yandexKey, normalizeCoverKey(yandexKey))
        assertEquals(yandexKey, normalizeCoverKey("https://$yandexKey"))
        assertEquals(yandexKey, normalizeCoverKey("http://avatars.yandex.net/get-music-content/1/abc/400x400"))
    }

    @Test
    fun theSizesAreExactlyTheThreeTheAppLoads() {
        // Not a size of ours: not a template, left as it is
        val odd = "https://srv.example/Items/7/Images/Primary?fillWidth=300&fillHeight=300&tag=t"
        assertEquals("Items/7/Images/Primary?fillWidth=300&fillHeight=300&tag=t", normalizeCoverKey(odd))
        // The two sides must agree, not just be a size each
        val skewed = "https://srv.example/Items/7/Images/Primary?fillWidth=200&fillHeight=400&tag=t"
        assertEquals("Items/7/Images/Primary?fillWidth=200&fillHeight=400&tag=t", normalizeCoverKey(skewed))
        // "1200x1200" is not "200x200" with something before it
        val long = "https://avatars.example/a/1200x1200"
        assertEquals(long, normalizeCoverKey(long))
    }

    @Test
    fun anythingElseIsUnchanged() {
        for (url in listOf(
            "https://example.org/logo.png",
            "http://example.org/logo.png",
            "content://org.tegro.yamp.artwork/local/abc-sig/400",
            "android.resource://org.tegro.yamp/123",
            "https://example.test/Items/7/Download",
            "Items/7/Download",
            "not a url at all",
            "https://example.test/Images/Primary",
            ""
        )) assertEquals(url, normalizeCoverKey(url))
    }

    @Test
    fun theTemplateKeysAreTheOnesThatStandForEverySize() {
        assertTrue(isCoverTemplate(jellyfinKey))
        assertTrue(isCoverTemplate(yandexKey))
        // A fixed URL that happens to end in a size is that one URL, and normalises like a template would: the caller keeps them apart
        val fixed = "https://example.org/pic/200x200"
        assertFalse(isCoverTemplate(fixed))
        assertEquals("example.org/pic/%%", normalizeCoverKey(fixed))
        assertFalse(isCoverTemplate("https://example.org/logo.png"))
    }
}
