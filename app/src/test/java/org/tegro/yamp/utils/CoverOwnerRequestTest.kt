package org.tegro.yamp.utils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.tegro.yamp.data.provider.jellyfin.CoverOwner
import org.tegro.yamp.domain.account.AccountId

/** R2-10: naming a cover's owner changes no cache key, so covers already saved still show. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class CoverOwnerRequestTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cover = "https://jf.example/Items/1/Images/Primary?tag=a"

    private fun request(owner: AccountId?) = ImageRequest.Builder(context).cover(cover, CoverSize.Medium, owner).build()

    @Test
    fun theOwnerIsNamedOnTheRequestAndInNoKey() {
        val owner = AccountId.jellyfin("srv", "u1")
        val named = request(owner)
        val plain = request(null)

        assertEquals(owner.value, named.httpHeaders[CoverOwner.HEADER])
        assertNull(plain.httpHeaders[CoverOwner.HEADER])
        assertNull(request(AccountId.yandex("1")).httpHeaders[CoverOwner.HEADER])
        assertEquals(plain.memoryCacheKey, named.memoryCacheKey)
        assertEquals(plain.diskCacheKey, named.diskCacheKey)
        assertEquals(plain.data, named.data)
    }
}
