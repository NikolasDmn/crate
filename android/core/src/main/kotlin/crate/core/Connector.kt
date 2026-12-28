package crate.core

import okhttp3.OkHttpClient

/** Finds out what is behind an address and signs in to it. */
class Connector(private val http: OkHttpClient, private val clientVersion: String) {
    suspend fun signIn(address: String, user: String, password: String, deviceId: String): Session {
        val candidates = ServerAddress.candidates(address)
        if (candidates.isEmpty()) throw ServerError.BadAddress()
        var failure: ServerError? = null
        for (base in candidates) {
            try {
                JellyfinServer.find(base, http)?.let { name ->
                    return JellyfinServer.signIn(base, name, user.trim(), password, deviceId, clientVersion, http)
                }
                SubsonicServer.signIn(base, user.trim(), password, deviceId, http)?.let { return it }
                failure = failure ?: ServerError.NotAMusicServer()
            } catch (e: ServerError.Unreachable) {
                failure = failure ?: e
            } catch (e: ServerError.NotSecure) {
                failure = failure ?: e
            }
        }
        throw failure!!
    }
}
