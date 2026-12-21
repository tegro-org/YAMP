package org.tegro.yamp.presentation.main.components

import androidx.compose.runtime.staticCompositionLocalOf
import org.tegro.yamp.data.favourites.TrackHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.service

/**
 * Which rows have a heart (docs/favourites.md §7): MainScreen provides the app's answer, the track's own account's
 * provider (`ProviderTrackHearts`). Read by the lists that show tracks of several accounts or providers (Search,
 * History, a catalogue page's rows, a track's menu).
 */
val LocalTrackHearts = staticCompositionLocalOf<TrackHearts> { YandexOnlyHearts }

/**
 * What a screen shown without the app's providers (a preview, a screenshot test) answers: the hearts as they were
 * before the capability (Yandex tracks only). The running app never uses it.
 */
internal object YandexOnlyHearts : TrackHearts {
    override fun canHeart(track: Track, account: AccountId): Boolean = track.ref.service == Provider.YANDEX

    override fun canHeartIn(account: AccountId): Boolean = account.provider == Provider.YANDEX

    override fun canHeartByRef(track: Track): Boolean = false
}
