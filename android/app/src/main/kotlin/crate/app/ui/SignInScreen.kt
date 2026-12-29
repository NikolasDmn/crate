package crate.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import crate.app.AppModel
import crate.app.R

@Composable
fun SignInScreen(model: AppModel, another: Boolean = false) {
    if (another) {
        Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState())) {
            TopBar("Add a server", model::back)
            Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                Label(
                    "Each server keeps its own library, playlists, downloads and queue. Switch between them in Settings.",
                    color = Muted, lines = 4,
                )
                Form(model)
            }
        }
        return
    }
    Column(
        Modifier.fillMaxSize().imePadding().systemBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp, vertical = 48.dp),
    ) {
        androidx.compose.foundation.Image(
            androidx.compose.ui.res.painterResource(R.drawable.ic_logo), null, Modifier.height(34.dp),
        )
        Label("Where’s your music?", Modifier.padding(top = 14.dp, bottom = 6.dp), 31.sp, FontWeight.ExtraBold, lines = 2)
        Label(
            "Connect Jellyfin, Navidrome or another Subsonic server. That’s all crate needs.",
            color = Muted, lines = 4,
        )
        Form(model)
    }
}

@Composable
private fun Form(model: AppModel) {
    var address by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") } // never written to saved state
    val send = { model.signIn(address, name, password) }
    Column {
        Field("Server address", address, { address = it }, KeyboardType.Uri, hint = "music.example.com")
        Field("Name", name, { name = it }, KeyboardType.Text, fill = ContentType.Username)
        Field("Password", password, { password = it }, KeyboardType.Password, fill = ContentType.Password, last = true, onDone = send)
        model.signInProblem?.let { Notice(it, Modifier.fillMaxWidth().padding(top = 18.dp)) }
        Spacer(Modifier.height(26.dp))
        val ready = address.isNotBlank() && name.isNotBlank() && !model.signingIn
        Box(
            Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(27.dp))
                .background(if (ready) Paper else Track)
                .clickable(enabled = ready, role = Role.Button, onClick = send).testTag("sign-in"),
            contentAlignment = Alignment.Center,
        ) {
            Label(
                if (model.signingIn) "Signing in" else "Sign in", size = 17.sp, weight = FontWeight.Bold,
                color = if (ready) Ground else Muted,
            )
        }
    }
}

@Composable
internal fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    keyboard: KeyboardType,
    hint: String = "",
    fill: ContentType? = null,
    last: Boolean = false,
    onDone: () -> Unit = {},
) {
    Label(label, Modifier.padding(top = 16.dp, bottom = 7.dp), 15.sp, FontWeight.SemiBold)
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = label
            if (fill != null) contentType = fill
        },
        singleLine = true,
        textStyle = TextStyle(fontFamily = Grotesk, fontSize = 17.sp),
        placeholder = { Label(hint, size = 17.sp, color = Muted) },
        shape = RoundedCornerShape(12.dp),
        visualTransformation = if (keyboard == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = keyboard,
            imeAction = if (last) ImeAction.Done else ImeAction.Next,
        ),
        keyboardActions = if (last) KeyboardActions(onDone = { onDone() }) else KeyboardActions.Default,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = Raised, unfocusedContainerColor = Raised, cursorColor = Accent,
            focusedBorderColor = Paper, unfocusedBorderColor = Muted.copy(alpha = 0.7f),
            focusedTextColor = Paper, unfocusedTextColor = Paper,
        ),
    )
}
