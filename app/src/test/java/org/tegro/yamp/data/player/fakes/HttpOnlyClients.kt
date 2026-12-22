package org.tegro.yamp.data.player.fakes

import okhttp3.OkHttpClient
import org.tegro.yamp.data.network.YandexClients
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.domain.account.AccountId

/** Every account's raw requests (a download's file) go through one [http] client, a test server behind it; no API is used. */
class HttpOnlyClients(private val http: OkHttpClient = OkHttpClient()) : YandexClients {
    override fun api(account: AccountId?): YandexMusicApi = error("downloads use no API")
    override fun current(): YandexMusicApi = error("downloads use no API")
    override fun http(account: AccountId?): OkHttpClient = http
    override fun evictCaches() = Unit
}
