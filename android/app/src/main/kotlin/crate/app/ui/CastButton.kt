package crate.app.ui

import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.cast.MediaRouteButton
import androidx.mediarouter.media.MediaRouter
import crate.app.AppModel
import crate.app.play.Casting
import crate.app.play.NowPlaying

/** Nothing at all, unless casting is switched on and there is something to cast to. */
@Composable
fun CastButton(model: AppModel, now: NowPlaying) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    if (!choices.cast) return
    val context = LocalContext.current
    if (!remember { Casting.isPossible(context).also { if (it) Casting.start(context) } }) return
    if (!found() && !now.casting) return
    CompositionLocalProvider(LocalContentColor provides Paper) { MediaRouteButton(Modifier.testTag("cast")) }
}

/** Looks for speakers while it is on screen. */
@Composable
private fun found(): Boolean {
    val router = MediaRouter.getInstance(LocalContext.current)
    fun any() = router.isRouteAvailable(Casting.selector, MediaRouter.AVAILABILITY_FLAG_IGNORE_DEFAULT_ROUTE)
    var found by remember { mutableStateOf(any()) }
    DisposableEffect(router) {
        val callback = object : MediaRouter.Callback() {
            override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) { found = any() }
            override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) { found = any() }
            override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) { found = any() }
        }
        router.addCallback(Casting.selector, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
        found = any()
        onDispose { router.removeCallback(callback) }
    }
    return found
}

/** "On Kitchen speaker" while it plays there. */
@Composable
fun speaker(now: NowPlaying): String? =
    if (now.casting) "On ${MediaRouter.getInstance(LocalContext.current).selectedRoute.name}" else null
