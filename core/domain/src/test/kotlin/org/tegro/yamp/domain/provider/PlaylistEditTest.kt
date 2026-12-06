package org.tegro.yamp.domain.provider

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.TrackRef

class PlaylistEditTest {
    private fun track(id: String) = Track(TrackRef.of("fake", id), id, emptyList(), null, null, null, false)
    private fun slot(index: Int, id: String) = PlaylistSlot(index, TrackRef.of("fake", id).ref)
    private fun err(outcome: Outcome<*>): ProviderError = (outcome as Outcome.Err).error

    @Test
    fun `can asks the supported set and an empty set is read-only`() {
        val partial = FakePlaylistEdit(setOf(PlaylistOp.CREATE, PlaylistOp.ADD))
        assertTrue(partial.can(PlaylistOp.ADD))
        assertFalse(partial.can(PlaylistOp.RENAME))
        assertFalse(partial.readOnly)

        val none = FakePlaylistEdit(emptySet())
        assertTrue(none.readOnly)
        assertFalse(none.can(PlaylistOp.CREATE))
        assertEquals(7, PlaylistOp.entries.size)
    }

    @Test
    fun `an operation outside supports is Unsupported and the editor is not reached`() = runBlocking {
        val editor = FakePlaylistEdit(PlaylistOp.entries.toSet() - PlaylistOp.RENAME - PlaylistOp.SET_PUBLIC)
        val ref = editor.seed("Road trip", listOf(track("a")))

        assertEquals(ProviderError.Unsupported(PlaylistOp.RENAME), err(editor.rename(ref, "New")))
        assertEquals(ProviderError.Unsupported(PlaylistOp.SET_PUBLIC), err(editor.setPublic(ref, true)))
        assertEquals("Road trip", editor.titleOf(ref))
        assertTrue(editor.calls.isEmpty())
    }

    @Test
    fun `a read-only editor refuses every operation with its own op`() = runBlocking {
        val editor = FakePlaylistEdit(emptySet())
        val ref = editor.seed("Road trip", listOf(track("a")))
        val answers = listOf(
            PlaylistOp.CREATE to editor.create("x", emptyList()),
            PlaylistOp.ADD to editor.add(ref, listOf(track("b"))),
            PlaylistOp.REMOVE to editor.remove(ref, listOf(slot(0, "a"))),
            PlaylistOp.MOVE to editor.move(ref, slot(0, "a"), 0),
            PlaylistOp.RENAME to editor.rename(ref, "x"),
            PlaylistOp.SET_PUBLIC to editor.setPublic(ref, true),
            PlaylistOp.DELETE to editor.delete(ref)
        )
        answers.forEach { (op, outcome) -> assertEquals(ProviderError.Unsupported(op), err(outcome)) }
        assertEquals(listOf(track("a")), editor.tracksOf(ref))
    }

    @Test
    fun `a slot that no longer matches is a Conflict and nothing changes`() = runBlocking {
        val editor = FakePlaylistEdit()
        val ref = editor.seed("Mix", listOf(track("a"), track("b"), track("c")))

        assertEquals(ProviderError.Conflict, err(editor.remove(ref, listOf(slot(0, "a"), slot(1, "c")))))
        assertEquals(ProviderError.Conflict, err(editor.move(ref, slot(2, "b"), 0)))
        assertEquals(ProviderError.Conflict, err(editor.move(ref, slot(0, "a"), 3)))
        assertEquals(listOf("a", "b", "c"), editor.tracksOf(ref)!!.map { it.title })
    }

    @Test
    fun `slots tell duplicates apart`() = runBlocking {
        val editor = FakePlaylistEdit()
        val ref = editor.seed("Mix", listOf(track("a"), track("b"), track("a")))

        assertTrue(editor.remove(ref, listOf(slot(2, "a"))) is Outcome.Ok)
        assertEquals(listOf("a", "b"), editor.tracksOf(ref)!!.map { it.title })
    }

    @Test
    fun `add skips what is there, a new playlist is private`() = runBlocking {
        val editor = FakePlaylistEdit()
        val created = (editor.create("Mix", listOf(track("a"), track("a"), track("b"))) as Outcome.Ok).value
        assertFalse(created.isPublic)
        assertEquals(false, editor.isPublic(created.ref))
        assertEquals(2, created.trackCount)

        assertEquals(1, (editor.add(created.ref, listOf(track("b"), track("c"))) as Outcome.Ok).value)
        assertNotNull(editor.tracksOf(created.ref))
        assertEquals(listOf("a", "b", "c"), editor.tracksOf(created.ref)!!.map { it.title })
    }

    @Test
    fun `move puts the entry at the target index`() = runBlocking {
        val editor = FakePlaylistEdit()
        val ref = editor.seed("Mix", listOf(track("a"), track("b"), track("c")))

        assertTrue(editor.move(ref, slot(0, "a"), 2) is Outcome.Ok)
        assertEquals(listOf("b", "c", "a"), editor.tracksOf(ref)!!.map { it.title })
    }

    @Test
    fun `a provider that does not report writes has a constant change counter`() {
        val provider = object : MusicProvider {
            override val account = org.tegro.yamp.domain.account.AccountId.yandex("1")
            override val streams: StreamResolver get() = error("not used")
        }
        assertEquals(0, provider.changes.value)
        assertEquals(provider.changes, provider.changes)
    }
}
