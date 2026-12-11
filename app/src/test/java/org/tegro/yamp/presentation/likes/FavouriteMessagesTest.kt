package org.tegro.yamp.presentation.likes

import org.junit.Assert.assertEquals
import org.junit.Test
import org.tegro.yamp.R
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.presentation.main.favouriteRefusalMessage

/** A refused favourite becomes one of four texts (canvas p5-heart-messages); the domain carries kinds, never strings. */
class FavouriteMessagesTest {
    @Test
    fun eachKindOfRefusalHasItsOwnText() {
        assertEquals(R.string.fav_msg_forbidden, favouriteRefusalMessage(ProviderError.Forbidden))
        assertEquals(R.string.fav_msg_unsupported, favouriteRefusalMessage(ProviderError.Unsupported(FavKind.ALBUM)))
        assertEquals(R.string.playlist_msg_unavailable, favouriteRefusalMessage(ProviderError.Unavailable("refused by the service")))
        assertEquals(R.string.fav_msg_failed, favouriteRefusalMessage(ProviderError.Server(500)))
        assertEquals(R.string.fav_msg_failed, favouriteRefusalMessage(ProviderError.Unauthorized))
        assertEquals(R.string.fav_msg_failed, favouriteRefusalMessage(ProviderError.Unknown("x")))
    }
}
