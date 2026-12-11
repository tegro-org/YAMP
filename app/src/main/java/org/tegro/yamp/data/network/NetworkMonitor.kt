package org.tegro.yamp.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import javax.inject.Inject
import javax.inject.Singleton

/** How often a fresh "offline" state is re-asked before the app trusts it (a missed callback heals in seconds). */
private const val OFFLINE_RECHECK_MS = 5_000L
/** How many such asks: fifty seconds of grace after going offline; after that the callbacks and a user action carry it. */
private const val OFFLINE_RECHECKS = 10

@Singleton
class NetworkMonitor @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun isCurrentlyConnected(): Boolean {
        return try {
            val activeNetwork = connectivityManager.activeNetwork ?: return false
            val caps = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) {
            android.util.Log.e("NetworkMonitor", "Unexpected error", e)
            false
        }
    }

    val isConnectedFlow: Flow<Boolean> = callbackFlow {
        // The last value sent, so the re-check below only speaks when the answer changed.
        val last = java.util.concurrent.atomic.AtomicBoolean(true)
        var recheck: kotlinx.coroutines.Job? = null
        fun emit(value: Boolean) {
            if (last.getAndSet(value) == value) return
            trySend(value)
            recheck?.cancel()
            // A short, bounded re-ask after going offline: enough to heal a missed callback (the one that kept the app
            // "offline" for hours on 2026-12-04), and nothing after that — the callbacks and a user action carry it.
            if (!value) recheck = launch {
                repeat(OFFLINE_RECHECKS) {
                    delay(OFFLINE_RECHECK_MS)
                    if (isCurrentlyConnected()) {
                        emit(true)
                        return@launch
                    }
                }
            }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                super.onAvailable(network)
                emit(true)
            }

            // The default network changed (Wi-Fi → mobile, a VPN going away) or went away: ask the system instead of
            // assuming "gone" — a replaced network is still a network (2026-12-04: a VPN loss sent "gone" and the app
            // stayed offline for hours although the phone was online).
            override fun onLost(network: Network) {
                super.onLost(network)
                emit(isCurrentlyConnected())
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                super.onCapabilitiesChanged(network, caps)
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) emit(true)
            }
        }

        val registered = try {
            connectivityManager.registerDefaultNetworkCallback(callback)
            true
        } catch (e: Exception) {
            android.util.Log.e("NetworkMonitor", "Unexpected error", e)
            false
        }
        // The state now; a false taken while the default network is being chosen is corrected by the re-check
        // below within seconds (2026-12-04: one false at start-up and no callback ever came, for hours).
        emit(if (registered) isCurrentlyConnected() else true)
        // Outside any catch: a cancelled collector must cancel the flow, never run awaitClose a second time
        awaitClose {
            if (registered) runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        }
    }.distinctUntilChanged()

    /**
     * Whether the network now in use is metered (mobile data, or a Wi-Fi the user marked as metered — the
     * car's 4G router on a head unit): per-account quality picks its "metered" choice then.
     */
    fun isMetered(): Boolean = runCatching { connectivityManager.isActiveNetworkMetered }.getOrDefault(false)

    /** [isMetered] as it changes: a move between Wi-Fi and mobile data, or the metered flag toggled. */
    val meteredFlow: Flow<Boolean> = callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            }

            override fun onLost(network: Network) {
                trySend(isMetered())
            }
        }
        trySend(isMetered())
        val registered = runCatching { connectivityManager.registerDefaultNetworkCallback(callback) }.isSuccess
        awaitClose { if (registered) runCatching { connectivityManager.unregisterNetworkCallback(callback) } }
    }.distinctUntilChanged()

    suspend fun isYandexReachable(timeoutMs: Int = 1500): Boolean = withContext(Dispatchers.IO) {
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("oauth.yandex.ru", 443), timeoutMs)
            }
            true
        } catch (e: java.io.IOException) {
            // Unreachable, timed out or refused: all the same here
            false
        }
    }

    /**
     * Whether [host] answers at all on 443. The service may answer while the server the streams come from does
     * not (a network letting only some addresses through): that is not a weak link.
     */
    suspend fun isReachable(host: String, timeoutMs: Int = 1500): Boolean = isReachable(host, 443, timeoutMs)

    /** Whether [host] answers on [port]: a Jellyfin server may sit on its own port (the queue list's offline mix row). */
    suspend fun isReachable(host: String, port: Int, timeoutMs: Int): Boolean = withContext(Dispatchers.IO) {
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            true
        } catch (e: java.io.IOException) {
            false
        }
    }
}
