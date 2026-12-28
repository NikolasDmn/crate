package crate.app

import android.os.Bundle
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
