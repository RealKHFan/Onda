package io.github.realkhfan.onda.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.realkhfan.onda.data.Server
import io.github.realkhfan.onda.data.Subsonic
import kotlinx.coroutines.launch

/** Settings section for your music server: Onda Server (your Proton Drive), Navidrome or another OpenSubsonic server. */
@Composable
internal fun ServerSection(onProblems: () -> Unit = {}) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg by Server.config.collectAsState()
    val songs by Server.songs.collectAsState()
    val syncing by Server.syncing.collectAsState()
    val problem by Server.problem.collectAsState()
    val kbps by Server.kbps.collectAsState()
    val onda by Server.onda.collectAsState()
    val scanning by Server.scanning.collectAsState()
    val version by Server.version.collectAsState()
    val problems by Server.problems.collectAsState()
    val problemsSeen by Server.problemsSeen.collectAsState()
    val links = androidx.compose.ui.platform.LocalUriHandler.current

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionLabel("Music server", Modifier.padding(0.dp))
        val c = cfg
        if (c == null) {
            var url by rememberSaveable { mutableStateOf("") }
            var user by rememberSaveable { mutableStateOf("") }
            var pass by remember { mutableStateOf("") } // plain remember: never written to saved state
            var connecting by remember { mutableStateOf(false) }
            var error by remember { mutableStateOf<String?>(null) }
            Text(
                "Stream your whole library in full from your own server, at home or anywhere through WireGuard: Onda Server " +
                    "(your Proton Drive music, without your PC on), Navidrome or another OpenSubsonic server.",
                color = TextDim, fontSize = 13.sp,
            )
            OutlinedTextField(
                url, { url = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text("Server address") }, placeholder = { Text("192.168.1.20:4747") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            OutlinedTextField(user, { user = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("Username") })
            OutlinedTextField(
                pass, { pass = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("Password") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            Button(
                onClick = {
                    connecting = true; error = null
                    scope.launch {
                        error = Server.connect(ctx, url, user, pass)
                        if (error == null) pass = ""
                        connecting = false
                    }
                },
                enabled = !connecting && url.isNotBlank() && user.isNotBlank() && pass.isNotEmpty(),
            ) { Text(if (connecting) "Connecting…" else "Connect") }
            error?.let { Text(it, color = ErrorRed, fontSize = 13.sp) }
            Text("Onda keeps a login token, not your password.", color = TextDim, fontSize = 12.sp)
        } else {
            Text("Connected to ${if (onda) "Onda Server" + version.takeIf { it.isNotEmpty() }?.let { " $it" }.orEmpty() else c.url} as ${c.user}", color = TextMain)
            Text(
                when {
                    scanning -> "Onda Server is looking through your Proton Drive…"
                    syncing -> "Syncing your library…"
                    problem != null -> problem!!
                    else -> "${songCount(songs.size)} on the server"
                },
                color = if (problem != null && !syncing) ErrorRed else TextDim, fontSize = 13.sp,
            )
            if (c.url.startsWith("http://") && !Subsonic.isPrivateHost(c.url)) {
                Text(
                    "This address is outside your home network and uses plain http, so your login token travels " +
                        "unencrypted. Use https, or your WireGuard/LAN address.",
                    color = ErrorRed, fontSize = 12.sp,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { Server.sync() }, enabled = !syncing) { Text("Sync now") }
                OutlinedButton(onClick = { Server.disconnect(ctx) }) { Text("Disconnect") }
            }
            if (onda && Subsonic.atLeast(version, Subsonic.PROBLEMS)) OutlinedButton(onClick = onProblems) {
                val new = problems.count { it.at > problemsSeen }
                Text("Server problems" + if (new > 0) " ($new new)" else "")
            }
            if (onda) {
                // The server looks through Drive on its own every few hours; this asks it to now (0.1.3 and newer).
                if (Subsonic.atLeast(version, Subsonic.SCAN_AND_RENAME)) OutlinedButton(onClick = { Server.scanNow() }, enabled = !scanning) {
                    Text(if (scanning) "Checking Proton Drive…" else "Check Proton Drive now")
                }
                if (version.isNotEmpty() && !Subsonic.atLeast(version, Subsonic.LISTS)) Text(
                    "Update Onda Server to ${Subsonic.LISTS} or newer: it renames your Drive files and writes your edits and covers into them in " +
                        "the background (also when Onda is closed), evens out their loudness, finds their lyrics and tells songs by their sound. " +
                        "In CasaOS, pull " +
                        "ghcr.io/realkhfan/onda-server:latest and recreate the app.",
                    color = TextDim, fontSize = 12.sp,
                )
                Text(
                    "Connect your Proton Drive, choose your music folders and manage who listens on the server's page. " +
                        "Songs play in their original quality.",
                    color = TextDim, fontSize = 12.sp,
                )
                val changed by io.github.realkhfan.onda.data.Prefs.changed.collectAsState() // your PC may change it with a sync
                var page by remember(changed) { mutableStateOf(io.github.realkhfan.onda.data.Prefs.serverPage(ctx)) }
                val address = Subsonic.pageUrl(page, c.url)
                OutlinedButton(onClick = { address?.let { runCatching { links.openUri(it) } } }, enabled = address != null) { Text("Open the server page") }
                OutlinedTextField(page, { page = it; io.github.realkhfan.onda.data.Prefs.setServerPage(ctx, it) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Server page address (optional)") }, placeholder = { Text(c.url) }, isError = address == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                Text(if (address == null) "That isn't a web address." else "Only for the button above, when the page is at another address than Onda connects to. Your login never goes there.",
                    color = if (address == null) ErrorRed else TextDim, fontSize = 12.sp)
            } else {
                Text("Streaming quality", color = TextMain)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "Original", 320 to "320 kbps", 128 to "128 kbps").forEach { (k, label) ->
                        Chip(label, kbps == k) { Server.setKbps(ctx, k) }
                    }
                }
                Text(
                    "Lower uses less mobile data; your server converts on the fly. Applies to songs you start after changing it.",
                    color = TextDim, fontSize = 12.sp,
                )
            }
        }
    }
}
