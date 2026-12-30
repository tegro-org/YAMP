package org.tegro.yamp.data.network

/** Only presentation metadata. Never keep stream URLs in the quality dialog cache. */
data class StreamOffer(
    val variants: List<Variant>,
    val selected: String? = null,
    val losslessIssue: LosslessIssue? = null
) {
    data class Variant(val format: String, val preview: Boolean)
}

enum class LosslessIssue {
    PREVIEW, PLUS_REQUIRED, UNAVAILABLE, INVALID_SIGNATURE, PLUS_REQUIRED_403, FORBIDDEN, INVALID_ID, NO_STREAM;

    companion object {
        /** Classify the provider's error before any localization. */
        fun fromServer(message: String, hasPlus: Boolean): LosslessIssue = when {
            message.contains("not-allowed", true) || message.contains("no-rights", true) ->
                if (hasPlus) UNAVAILABLE else PLUS_REQUIRED
            message.contains("bad-signature", true) -> INVALID_SIGNATURE
            message.contains("403") -> if (hasPlus) FORBIDDEN else PLUS_REQUIRED_403
            else -> UNAVAILABLE
        }
    }
}
