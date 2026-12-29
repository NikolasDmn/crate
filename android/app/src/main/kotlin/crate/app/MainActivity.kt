package crate.app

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

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        setContent { CrateTheme { CrateUi(model) } }
        if (savedInstanceState == null) take(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    // "Play ... on crate", said to the phone's assistant.
    private fun take(intent: Intent?) {
        if (intent?.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            if (model.graph.session.value != null) model.player.ask(intent.getStringExtra(SearchManager.QUERY).orEmpty())
        }
    }

    override fun onStart() {
        super.onStart()
        model.graph.onScreen = true
        model.player.connect()
        model.graph.downloads.resume()
        model.sync()
    }

    override fun onStop() {
        model.graph.onScreen = false
        super.onStop()
    }
}
