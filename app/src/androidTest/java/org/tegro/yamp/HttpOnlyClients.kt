package org.tegro.yamp

import okhttp3.OkHttpClient
import org.tegro.yamp.data.network.YandexClients
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.domain.account.AccountId

/** Every account's raw requests go through one [http] client; no API is used (a download's file). */
class HttpOnlyClients(private val http: OkHttpClient = OkHttpClient()) : YandexClients {
    override fun api(account: AccountId?): YandexMusicApi = error("no API in this test")
    override fun current(): YandexMusicApi = error("no API in this test")
    override fun http(account: AccountId?): OkHttpClient = http
    override fun evictCaches() = Unit
}
