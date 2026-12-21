package org.tegro.yamp.presentation.account

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The sign-out dialogs warn only when nothing would be left to open the app with (D100). */
class LeavesNoSourceTest {
    @Test
    fun removingTheOnlyAccountOrTheLastSetOfYandexLoginsWarns() {
        assertTrue(leavesNoSource(setOf("yandex:1"), setOf("yandex:1")))
        assertTrue(leavesNoSource(setOf("jellyfin:srv/1"), setOf("jellyfin:srv/1")))
        val both = setOf("yandex:1", "yandex:2")
        assertTrue(leavesNoSource(both, both))
    }

    @Test
    fun anotherSourceOrAStayingYandexAccountMeansNoWarning() {
        val leaving = setOf("yandex:1", "yandex:2")
        assertFalse(leavesNoSource(leaving + "local:device", leaving))
        assertFalse(leavesNoSource(leaving + "jellyfin:srv/1", leaving))
        assertFalse(leavesNoSource(leaving, setOf("yandex:1")))
    }

    @Test
    fun anotherUserOnTheSameServerIsAnotherSource() {
        assertFalse(leavesNoSource(setOf("jellyfin:srv/1", "jellyfin:srv/2"), setOf("jellyfin:srv/1")))
    }
}
