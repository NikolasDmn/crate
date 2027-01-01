package crate.app

import crate.app.ui.pureBlack
import crate.app.ui.Tint
import crate.app.ui.tint
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.SideEffect
import android.app.SearchManager
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import crate.app.ui.CrateTheme
import crate.app.ui.CrateUi

private const val RANDOM_ALBUM = "crate.app.RANDOM_ALBUM"
private const val RESUME = "crate.app.RESUME"
private const val SHUFFLE_ALL = "crate.app.SHUFFLE_ALL"
private const val SHUFFLE_FAVOURITES = "crate.app.SHUFFLE_FAVOURITES"

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        setContent {
            val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
            SideEffect {
                pureBlack = choices.black
                tint = Tint.entries.firstOrNull { it.name == choices.accent } ?: Tint.CORAL
            }
            CrateTheme { CrateUi(model) }
        }
        if (savedInstanceState == null) take(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    // The link behind the code a crate server shows. It only fills in the form:
    // any web page can open a link, so connecting is left to the person.
    private fun take(intent: Intent?) {
        if (intent?.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            if (model.graph.session.value != null) model.player.ask(intent.getStringExtra(SearchManager.QUERY).orEmpty())
            return
        }
        // Opened again from the list of recent apps, a shortcut must not start the music over.
        val fresh = intent != null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        when (intent?.action) {
            RESUME -> return run { if (fresh && model.graph.session.value != null) model.player.resume() }
            Pins.PLAY -> return run {
                if (fresh) model.playPinned(intent.getStringExtra(Pins.KIND).orEmpty(), intent.getStringExtra(Pins.ID).orEmpty())
            }
            RANDOM_ALBUM -> return run { if (fresh) model.playRandomAlbum() }
            SHUFFLE_ALL -> return run { if (fresh) model.shuffleEverything(favourites = false) }
            SHUFFLE_FAVOURITES -> return run { if (fresh) model.shuffleEverything(favourites = true) }
        }
        val link = intent?.data?.takeIf { it.scheme == "crate" && it.host == "connect" } ?: return
        model.offerCrate(link.getQueryParameter("server").orEmpty(), link.getQueryParameter("code").orEmpty())
    }

    override fun onStart() {
        super.onStart()
        model.graph.onScreen = true
        model.player.connect()
        model.graph.downloads.resume()
        model.sync()
        model.refreshCrate()
        model.graph.updates.lookNowAndThen()
    }

    override fun onStop() {
        model.graph.onScreen = false
        super.onStop()
    }
}
