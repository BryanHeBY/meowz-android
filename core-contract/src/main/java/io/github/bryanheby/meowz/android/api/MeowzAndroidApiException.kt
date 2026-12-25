package io.github.bryanheby.meowz.android.api

import java.io.IOException

/**
 * Failures talking to the embedded engine's controller API.
 *
 * Extends [IOException] so callers that only care about "the engine didn't
 * answer" can catch a single type; the subclasses let the UI distinguish
 * "engine isn't running" (expected whenever the VPN is off) from a genuine
 * protocol error worth surfacing.
 */
sealed class MeowzAndroidApiException(message: String, cause: Throwable? = null) :
    IOException(message, cause) {

    /** The engine answered, but not with a success code. */
    class Http(
        val operation: String,
        val code: Int,
        val errorBody: String? = null,
        internal val speedErrorCode: String? = null,
    ) : MeowzAndroidApiException("$operation returned HTTP $code")

    /** Nothing is listening — usually just means the VPN is not connected. */
    class Unreachable(cause: Throwable) :
        MeowzAndroidApiException("engine unreachable", cause)

    /** The engine answered with something we could not decode. */
    class Decode(val operation: String, cause: Throwable) :
        MeowzAndroidApiException("$operation: malformed response", cause)
}
