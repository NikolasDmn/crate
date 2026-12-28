package crate.core

import java.io.IOException

/** Everything that can go wrong with a server, in terms the interface can explain. */
sealed class ServerError(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class BadAddress : ServerError("Not a valid address")
    class Unreachable(cause: Throwable) : ServerError("Server did not answer", cause)
    class NotSecure : ServerError("Server has no working https")
    class NotAMusicServer : ServerError("No Jellyfin or Subsonic server at this address")
    class LoginPageInFront : ServerError("A web page answered instead of the music server")
    class WrongLogin : ServerError("Name or password not accepted")
    /** The song or playlist is not on the server any more. */
    class Gone : ServerError("Not on the server any more")
    class Failed(detail: String) : ServerError(detail)
}
