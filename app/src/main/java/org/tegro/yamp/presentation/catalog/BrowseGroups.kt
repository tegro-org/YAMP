package org.tegro.yamp.presentation.catalog

import org.tegro.yamp.data.favourites.ItemHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Page

/**
 * The two groups of an Albums / Artists / Playlists page (5b steps 6a and 6b, docs/favourites.md §4–§6): «Favourites · [favourites]» on
 * top, then «All · [all]» — or «My playlists · [all]» ([own]) on a Yandex Playlists page, where the favourites are other users' playlists
 * and the rest is the account's own. A page without favourites has no groups at all ([BrowseList.groups] null): it is the plain list it
 * always was.
 */
data class BrowseGroups(
    /** How many of the page's first items are the favourites; the rest is «All». */
    val favourites: Int,
    /** The number «All» says: the list's whole length minus the favourites, also while the last pages are not in yet. */
    val all: Int,
    /** The second group is the account's own list, not "all of them" (Yandex): its header says «My playlists». */
    val own: Boolean = false
)

/**
 * Which items of a page are favourites right now (an overlay over what the page was opened with). The page's own read is the
 * [initial] set; after it every emission of the account's live `favouriteIds` is a change: what it gained is added, what it lost is
 * taken away. The first emission is only the point to measure from (the mirror as it was when the page opened). So a heart tapped
 * anywhere moves its item at once, and a mirror that was not read yet (an offline start) cannot wipe a favourite the page was
 * opened with. Not thread-safe: the page's view model uses it on the main thread.
 */
internal class FavouriteMembers(initial: Set<String>) {
    var current: Set<String> = initial
        private set
    private var seen: Set<String>? = null

    /** [ids] is the account's live set (item keys); true when [current] changed. */
    fun update(ids: Set<String>): Boolean {
        val before = seen
        seen = ids
        if (before == null) return false
        val gone = before - ids
        val came = ids - before
        if (gone.isEmpty() && came.isEmpty()) return false
        current = current - gone + came
        return true
    }

    /** A new reading of the favourites replaces what the page knew (the live set stays the point to measure from). */
    fun reset(keys: Set<String>) {
        current = keys
    }
}

/** A grouped page, ready to show: [items] are the favourites first, then «All»; [groups] null when there are no favourites. */
internal class GroupedItems(val items: List<BrowseItem>, val groups: BrowseGroups?)

/**
 * The page's items as the groups show them.
 *
 * [loaded] is everything the paged list has given so far, untouched (the favourites among it included: an item that stops being
 * a favourite goes back to its place in «All» without asking the server again). [read] is the server's list of the favourites,
 * whole (null for a provider that has the whole list in [loaded]). [members] is who is a favourite now ([FavouriteMembers]).
 * [total] is the length of the whole list when the service said it; [byName] sorts the favourites by name (Jellyfin: the server's
 * ones plus those hearted on this page), otherwise they keep the order of [loaded] (This device: the list is by name already).
 * [separate] (Yandex Playlists): the favourites are other users' playlists that are not in [loaded] at all — they are [read], in the
 * service's order (the newest like first), and [loaded] is the account's own list, shown whole as the second group.
 *
 * «All · N» says the whole list minus the favourites, as the boards draw it («Favourites · 2», «All · 484», the page's count 486);
 * until the last page is in, the server's total is what it is counted from, never what happens to be loaded.
 */
internal fun groupBrowse(
    loaded: List<BrowseItem>,
    read: List<BrowseItem>,
    members: Set<String>,
    total: Int?,
    byName: Boolean,
    separate: Boolean = false
): GroupedItems {
    val favourites = when {
        separate -> read.distinctBy { it.key }.filter { it.key in members }
        byName -> (read + loaded).distinctBy { it.key }.filter { it.key in members }.sortedWith(NAME_ORDER)
        else -> loaded.filter { it.key in members }
    }
    if (favourites.isEmpty()) return GroupedItems(loaded, null)
    val rest = loaded.filter { it.key !in members }
    val all = if (total != null) (total - favourites.size).coerceAtLeast(rest.size) else rest.size
    return GroupedItems(favourites + rest, BrowseGroups(favourites.size, all, own = separate))
}

/**
 * What a tap on the heart of [item] does, for an item standing in the «Favourites» group of [account]'s page (5b step 8, decision 7): the
 * removal of the favourite (`ItemHearts.remove`: explicit, not the header heart's flip by the account's set, which an unread
 * mirror would turn into an add), or null where there is no
 * heart: the item's own account's provider cannot favourite its kind (or this very item), or it is no album, artist or playlist. Whether
 * the item is in the group is the caller's, from the page's [BrowseGroups]; this answers only for those. Pure, memory only.
 */
internal fun favouriteHeartAction(item: BrowseItem, account: AccountId, hearts: ItemHearts): (() -> Unit)? {
    val (kind, ref) = when (item) {
        is BrowseItem.OfAlbum -> FavKind.ALBUM to item.album.ref
        is BrowseItem.OfArtist -> FavKind.ARTIST to item.artist.ref
        is BrowseItem.OfPlaylist -> FavKind.PLAYLIST to item.playlist.ref
        is BrowseItem.OfGenre -> return null
    }
    if (!hearts.canHeart(account, kind, ref)) return null
    return { hearts.remove(account, ref, kind) }
}

private val NAME_ORDER: Comparator<BrowseItem> = compareBy(String.CASE_INSENSITIVE_ORDER) { it.name() }

private fun BrowseItem.name(): String = when (this) {
    is BrowseItem.OfAlbum -> album.title
    is BrowseItem.OfArtist -> artist.name
    is BrowseItem.OfPlaylist -> playlist.title
    is BrowseItem.OfGenre -> genre.name
}

/**
 * What a grouped page keeps besides what it shows (the view model's, one per open Albums / Artists / Playlists page that has groups):
 * the paged list as the provider gave it, the server's favourites, who is a favourite now. The page's [BrowseList] is derived from it
 * by [list] after every page and every heart, so nothing is lost when an item changes group.
 */
internal class GroupSource(
    val kind: FavKind,
    private val byName: Boolean,
    read: List<BrowseItem>,
    val members: FavouriteMembers,
    /** Yandex Playlists: the favourites are not part of the page's own list ([groupBrowse]). */
    val separate: Boolean = false
) {
    private var read: List<BrowseItem> = read

    private var loaded: List<BrowseItem> = emptyList()
    private var total: Int? = null

    /** The first page, or the next one. [total] of the service wins when it says one. */
    fun append(items: List<BrowseItem>, total: Int?) {
        loaded = loaded + items
        this.total = total ?: this.total
    }

    /** How many loaded items «All» holds: a page that adds none of them (all its items are favourites) has shown nothing new. */
    fun allSize(): Int = loaded.count { it.key !in members.current }

    /** Whether a heart made the page a favourite it has not read (a separate list only: the item is not among the page's own). */
    fun needsRead(): Boolean = separate && members.current.any { key -> read.none { it.key == key } }

    /** The favourites read again: they are the truth now, whoever is a favourite is who the service listed. */
    fun reread(items: List<BrowseItem>) {
        read = items
        members.reset(items.mapTo(HashSet()) { it.key })
    }

    fun list(next: Page.Cursor?, loadingMore: Boolean = false): BrowseList {
        val grouped = groupBrowse(loaded, read, members.current, total, byName, separate)
        return BrowseList(grouped.items, next, loadingMore, grouped.groups)
    }
}
