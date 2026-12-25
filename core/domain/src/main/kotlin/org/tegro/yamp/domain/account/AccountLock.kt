package org.tegro.yamp.domain.account

/** Why a signed-in account has no usable token (docs/credential-storage.md §3). The account itself is always known. */
enum class AccountLock {
    /** The token did not read yet; the store is retrying. */
    CHECKING,

    /** The token cannot be read: "Sign in again". Not stored, every start tries again. */
    UNREADABLE,

    /** The service answered that the token is not valid: "Sign in again". Stored with the account. */
    REJECTED
}
