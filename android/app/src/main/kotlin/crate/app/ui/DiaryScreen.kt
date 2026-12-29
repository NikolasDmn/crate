package crate.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.data.Diaries.Connected
import crate.app.data.Diaries.Kind
import crate.core.ServerError
import kotlinx.coroutines.launch

/** Sending plays to ListenBrainz and Last.fm. */
@Composable
fun DiaryScreen(model: AppModel) {
    val diaries = model.graph.diaries
    val connected by diaries.connected.collectAsStateWithLifecycle()
    var leaving by remember { mutableStateOf<Kind?>(null) }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState())) {
        TopBar("Share what you play", model::back)
        Label(
            "Keeps a diary of your listening on a service you choose. If your server already passes plays on to one, leave that one off here, or each play counts twice.",
            Modifier.padding(horizontal = 16.dp), color = Muted, lines = 8,
        )
        Kind.entries.forEach { kind ->
            Heading(kind.label)
            val one = connected[kind]
            if (one != null) Choice(if (one.refused) "Signed out by ${kind.label}" else "Connected as ${one.diary.userName}", about(one)) { leaving = kind }
            else if (kind == Kind.LISTENBRAINZ) ListenBrainzForm(model) else LastFmForm(model)
        }
    }
    leaving?.let { kind ->
        val waiting = connected[kind]?.waiting?.size ?: 0
        Confirm(
            "Disconnect ${kind.label}?",
            "Plays it already has stay there." + if (waiting > 0) " ${plays(waiting)} not sent yet will be dropped." else "",
            "Disconnect", "Stay connected",
        ) { yes ->
            leaving = null
            if (yes) diaries.disconnect(kind)
        }
    }
}

private fun plays(count: Int) = if (count == 1) "1 play" else "$count plays"

private fun about(one: Connected) = when {
    one.refused -> "Disconnect and connect again to go on"
    one.waiting.isNotEmpty() -> "${plays(one.waiting.size)} waiting to be sent"
    else -> "Up to date"
}

@Composable
private fun ListenBrainzForm(model: AppModel) {
    var token by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    Form(model, "Connect ListenBrainz", token.isNotBlank(), "ListenBrainz didn’t accept that token.", { model.graph.diaries.connectListenBrainz(address, token) }) { go ->
        Label("Your token is on listenbrainz.org, under Settings.", color = Muted, lines = 3)
        Field("ListenBrainz token", token, { token = it }, KeyboardType.Password)
        Field("Another address", address, { address = it }, KeyboardType.Uri, hint = "Only for your own server, such as Maloja", last = true, onDone = go)
    }
}

@Composable
private fun LastFmForm(model: AppModel) {
    val asking by model.graph.diaries.asking.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val wrong = "Last.fm didn’t accept that key and secret."

    fun browse(page: String) = try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page)))
    } catch (e: ActivityNotFoundException) {
        model.say("There’s no browser on this phone")
    }

    val link = asking
    if (link != null) Form(model, "I allowed it", true, wrong, {
        if (!model.graph.diaries.finishLastFm()) throw ServerError.Failed("Last.fm says it isn’t allowed yet.")
    }) {
        Label("Allow crate on the Last.fm page in your browser, then come back here.", color = Muted, lines = 3)
        Choice("Open the page again", "last.fm") { browse(link.allowPage) }
        Choice("Start over", "With another key", model.graph.diaries::stopAsking)
    } else {
        var key by remember { mutableStateOf("") }
        var secret by remember { mutableStateOf("") }
        Form(model, "Continue on Last.fm", key.isNotBlank() && secret.isNotBlank(), wrong, { browse(model.graph.diaries.askLastFm(key, secret)) }) { go ->
            Label("Needs an API key of your own, free at last.fm/api/account/create.", color = Muted, lines = 3)
            Field("API key", key, { key = it }, KeyboardType.Password)
            Field("Shared secret", secret, { secret = it }, KeyboardType.Password, last = true, onDone = go)
        }
    }
}

/** Fields with one button below them, which waits for [act] and shows what went wrong. */
@Composable
private fun Form(model: AppModel, button: String, filled: Boolean, wrong: String, act: suspend () -> Unit, fields: @Composable (go: () -> Unit) -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val ready = filled && !busy
    val go: () -> Unit = {
        if (ready) {
            busy = true
            problem = null
            scope.launch {
                try {
                    act()
                } catch (e: ServerError.WrongLogin) {
                    problem = wrong
                } catch (e: ServerError.Unreachable) {
                    problem = "Can’t reach it. Check your connection."
                } catch (e: ServerError) {
                    problem = model.explain(e)
                } finally {
                    busy = false
                }
            }
        }
    }
    Column(Modifier.padding(horizontal = 16.dp)) {
        fields(go)
        problem?.let { Notice(it, Modifier.fillMaxWidth().padding(top = 18.dp)) }
        Box(
            Modifier.padding(vertical = 20.dp).fillMaxWidth().height(54.dp).clip(RoundedCornerShape(27.dp))
                .background(if (ready) Paper else Track)
                .clickable(enabled = ready, role = Role.Button, onClick = go).testTag(button),
            contentAlignment = Alignment.Center,
        ) {
            Label(if (busy) "One moment" else button, size = 17.sp, weight = FontWeight.Bold, color = if (ready) Ground else Muted)
        }
    }
}
