package org.tegro.yamp.domain.provider

/**
 * What a provider call returns (docs/phase-3-providers.md D73): a value or a [ProviderError]. Repositories may
 * throw internally; the provider maps once at its boundary, so no exception crosses it. UI text comes from
 * resources, keyed by the error type.
 */
sealed interface Outcome<out T> {
    data class Ok<out T>(val value: T) : Outcome<T>
    data class Err(val error: ProviderError) : Outcome<Nothing>
}

/**
 * What a capability of a provider is asked to do, for [ProviderError.Unsupported]: [PlaylistOp] for playlist editing,
 * [FavKind] for favourites. Domain only names the kind, never a text.
 */
sealed interface Capability

/** Why a provider call failed, in the terms the UI and the player act on. */
sealed interface ProviderError {
    data object Network : ProviderError
    data object Timeout : ProviderError
    data object Unauthorized : ProviderError
    data object NotFound : ProviderError
    data class Unavailable(val reason: String) : ProviderError
    data object RateLimited : ProviderError
    data class Server(val code: Int) : ProviderError
    data class Unknown(val message: String?) : ProviderError

    /** What a write expected is no longer so (the playlist changed elsewhere): the caller reloads. */
    data object Conflict : ProviderError

    /** The service refuses this account the action (not the owner, no permission). */
    data object Forbidden : ProviderError

    /**
     * The account cannot do [op] — a [PlaylistOp] or a [FavKind] (an old server, a device list); never reached the service.
     * One error for every capability: the UI maps the kind of [op] to its text.
     */
    data class Unsupported(val op: Capability) : ProviderError
}

inline fun <T, R> Outcome<T>.map(transform: (T) -> R): Outcome<R> = when (this) {
    is Outcome.Ok -> Outcome.Ok(transform(value))
    is Outcome.Err -> this
}

fun <T> Outcome<T>.getOrNull(): T? = (this as? Outcome.Ok)?.value
