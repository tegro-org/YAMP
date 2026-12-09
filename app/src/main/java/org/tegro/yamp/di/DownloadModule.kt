package org.tegro.yamp.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.download.DownloadAccounts
import org.tegro.yamp.data.download.LikesRead
import org.tegro.yamp.data.download.LikesReader
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.repository.AuthRepository
import javax.inject.Singleton

/** What the downloads' keep rule asks of the rest of the app: the saved likes and the signed-in accounts. */
@Module
@InstallIn(SingletonComponent::class)
object DownloadModule {
    @Provides
    @Singleton
    fun provideLikesReader(library: LibraryRepository): LikesReader = LikesReader { account ->
        library.likedIdsOrNull(account)?.let { LikesRead.Ok(it) } ?: LikesRead.Unreadable
    }

    @Provides
    @Singleton
    fun provideDownloadAccounts(auth: AuthRepository, jellyfin: JellyfinAccountStore, context: AccountContext): DownloadAccounts =
        object : DownloadAccounts {
            override fun yandex(): List<AccountId> = auth.getAllAccounts().map { it.accountId() }

            override fun jellyfin(): List<AccountId> = jellyfin.accounts.value.map { it.id }

            override fun context(): AccountId? = context.current()
        }
}
