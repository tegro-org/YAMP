package org.tegro.yamp.data.account

import android.content.Context
import org.tegro.yamp.data.cache.CacheDatabase

/** The accounts the stored queues and downloads name: what is left to go by when the account list cannot be read. */
internal object DatabaseAccountIds {
    fun read(context: Context): List<String> =
        CacheDatabase.get(context).openHelper.readableDatabase
            .query("SELECT account FROM queues WHERE account IS NOT NULL UNION SELECT account FROM download_origins")
            .use { cursor -> buildList { while (cursor.moveToNext()) cursor.getString(0)?.let(::add) } }
}
