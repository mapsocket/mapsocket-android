package com.mapsocket.internal

import com.mapsocket.MapSocketError

internal object KeyValidator {
    /** Throws unless [key] looks like a publishable key. Secret keys are refused outright. */
    fun requirePublishable(key: String) {
        val k = key.trim()
        if (k.startsWith("sk_")) {
            throw MapSocketError(0, MapSocketError.SECRET_KEY_NOT_ALLOWED, MapSocketError.SECRET_KEY_MESSAGE)
        }
        if (!k.startsWith("pk_")) {
            throw MapSocketError(
                0, MapSocketError.INVALID_KEY,
                "That isn't a MapSocket publishable key; it should start with pk_live_.",
            )
        }
    }
}
