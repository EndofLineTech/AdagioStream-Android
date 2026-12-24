package com.adagiostream.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.ui.screens.m3us.TextInputDialog
import com.adagiostream.android.ui.theme.AdagioStreamTheme
import com.adagiostream.android.util.UrlSanitizer
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

@AndroidEntryPoint
class ShareReceiverActivity : ComponentActivity() {

    @Inject lateinit var playlistManager: CustomPlaylistManager

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val text = sharedText(intent)
        val url = UrlSanitizer.sharedStreamUrl(text)
        val several = UrlSanitizer.sharedStreamUrls(text).size > 1
        setContent {
            AdagioStreamTheme {
                if (several) {
                    NothingToSaveDialog(onDismiss = ::finish)
                } else {
                    // No link: the screen with nothing to save and a hint, as iOS disables Post (parity-2gs).
                    ShareReceiverScreen(
                        url = url,
                        playlistManager = playlistManager,
                        onDone = ::finish,
                        name = url?.let { sharedStreamName(text, it) }.orEmpty(),
                    )
                }
            }
        }
    }
}

/** A share's text, or "" for anything else. Read as a CharSequence, as rich text (a Spanned) is null to getStringExtra. */
internal fun sharedText(intent: Intent?): String =
    if (intent?.action == Intent.ACTION_SEND) intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty() else ""

/** iOS's share extension alert, word for word (uxb.6), for a share with more than one link (parity-2gs). */
@Composable
internal fun NothingToSaveDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nothing to Save") },
        text = { Text("Couldn't find a link in what you shared.") },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
    )
}

/** Shown on the share screen when the share has no stream link; iOS has no copy for this yet (parity-2gs). */
internal const val NO_LINK_HINT = "No stream link found. Share a link to a stream to save it."

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShareReceiverScreen(
    url: String?,
    playlistManager: CustomPlaylistManager,
    onDone: () -> Unit,
    name: String = url?.let(::defaultStreamName).orEmpty(),
) {
    val playlists by playlistManager.playlists.collectAsStateWithLifecycle()
    // Saveable, so a rotation keeps the screen as it was (b9s8). The playlist by id, read from the stored list.
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedPlaylist = playlists.find { it.id == selectedId }
    var streamName by rememberSaveable { mutableStateOf(name) }
    var showCreatePlaylist by rememberSaveable { mutableStateOf(false) }
    var showCreateGroup by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    // ponytail: a local save takes milliseconds, so taps are only blocked, with no spinner; the answer is awaited in
    // this screen's scope, so a rotation mid-save drops it and the screen stays open. Hoist it into a ViewModel if
    // that is ever seen.
    var busy by remember { mutableStateOf(false) }
    // No link, nothing to save: every pick is off (parity-2gs).
    val locked = busy || url == null
    val scope = rememberCoroutineScope()
    /** Goes on only once [save] is stored; else says so and stays (b9s8, deuc.2). */
    fun whenSaved(save: () -> Deferred<String?>, then: () -> Unit) {
        // Two taps in one frame, before the list is redrawn as disabled (z1na).
        if (busy || url == null) return
        busy = true
        error = null
        scope.launch {
            // The manager's reason for this save: also why, when the stored playlists can't be read (deuc.1).
            error = save().await()
            busy = false
            if (error == null) then()
        }
    }
    fun entry() = CustomPlaylistEntry(name = sharedEntryName(streamName, url!!), streamURL = url)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Add to Playlist") },
                actions = {
                    TextButton(onClick = onDone) { Text("Cancel") }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(padding)
                .padding(16.dp),
        ) {
            OutlinedTextField(
                value = streamName,
                onValueChange = { streamName = it.take(MAX_STREAM_NAME_LENGTH) },
                label = { Text("Stream name") },
                singleLine = true,
                enabled = url != null,
                modifier = Modifier.fillMaxWidth(),
            )
            if (url == null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(NO_LINK_HINT, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // The host alone: a login can be anywhere else in the address (tkxx).
            UrlSanitizer.host(url)?.let { host ->
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = host,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                )
            }
            // While a dialog that saves is open, its failure shows in it alone (z1na).
            error?.takeIf { !showCreatePlaylist && !showCreateGroup }?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Spacer(modifier = Modifier.height(16.dp))

            val playlist = selectedPlaylist
            if (playlist == null) {
                Text("Select playlist:", style = MaterialTheme.typography.labelMedium)
                LazyColumn {
                    items(playlists) { p ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !locked) { selectedId = p.id }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.AutoMirrored.Filled.PlaylistPlay, contentDescription = null)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(p.name)
                        }
                    }
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !locked) { showCreatePlaylist = true }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text("New Playlist", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            } else {
                Text("Select group in \"${playlist.name}\":", style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = { selectedId = null }, enabled = !locked) {
                    Text("< Back", modifier = Modifier.semantics { contentDescription = "Back to playlists" })
                }
                LazyColumn {
                    items(playlist.groups) { group ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !locked) {
                                    whenSaved({ playlistManager.addEntry(entry(), group.id, playlist.id) }, onDone)
                                }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Folder, contentDescription = null)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(group.name)
                        }
                    }
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !locked) { showCreateGroup = true }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text("New Group", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
    }

    if (showCreatePlaylist) {
        TextInputDialog(
            title = "New Playlist",
            label = "Playlist name",
            confirmText = "Create",
            // Waits for the save, so a failure keeps the typed name in the dialog (z1na).
            onConfirm = { name ->
                val created = CustomPlaylist(name = name)
                playlistManager.addPlaylist(created).await().also {
                    // Not once closed: the screen may have moved on (70sd).
                    if (it == null && !closed) {
                        selectedId = created.id
                        error = null
                    }
                }
            },
            onDismiss = { showCreatePlaylist = false },
            onLateFailure = { error = it },
        )
    }

    if (showCreateGroup) {
        val playlist = selectedPlaylist
        if (playlist != null) {
            TextInputDialog(
                title = "New Group",
                label = "Group name",
                confirmText = "Create",
                // The group first, so a failure keeps the typed name in the dialog. Once it is stored the dialog
                // closes and the stream is added as from the list, so a retry can't add the group twice (z1na).
                onConfirm = { name ->
                    val group = CustomPlaylistGroup(name = name)
                    val failure = playlistManager.addGroup(group, playlist.id).await()
                    // Not once closed: the add was given up with it (70sd).
                    if (failure == null && !closed) whenSaved({ playlistManager.addEntry(entry(), group.id, playlist.id) }, onDone)
                    failure
                },
                onDismiss = { showCreateGroup = false },
                onLateFailure = { error = it },
            )
        }
    }
}

/** The longest stream name: the name is kept in saved state, which a huge one would crash (PR #117). */
internal const val MAX_STREAM_NAME_LENGTH = 200

/** The name a shared stream starts with: its host alone, as a login can be anywhere else in the address (tkxx). */
internal fun defaultStreamName(url: String): String = (UrlSanitizer.host(url) ?: "Shared Stream").take(MAX_STREAM_NAME_LENGTH)

/**
 * The name a shared stream starts with: the words shared around [url], without it, else as [defaultStreamName]. As
 * iOS contentText (parity-2gs). Words holding any piece of the link's address or login (Xtream's is in its path or
 * query) count as none, and any other login in them is hidden.
 * ponytail: every piece of 4+ characters counts, so `live` from an Xtream path sends `live jazz` to the host; safe side.
 */
internal fun sharedStreamName(text: String, url: String): String {
    val words = UrlSanitizer.sharedWords(text).filter { it != url }.joinToString(" ")
    val pieces = url.substringAfter("://", "").split('/', '?', '&', '=', '#', ':', '@') +
        CustomPlaylistManager.logins(url).flatMap { listOf(it.substringBefore(':'), it.substringAfter(':', "")) }
    val clean = UrlSanitizer.logCleaner(pieces + pieces.map(CustomPlaylistManager::decoded))
    return words.takeIf { clean(it) == it }?.let { usableName(it, url) }?.let(UrlSanitizer::redact)
        ?.take(MAX_STREAM_NAME_LENGTH) ?: defaultStreamName(url)
}

/**
 * The name a shared stream is saved with: the typed name, trimmed, else its host, else "Shared Stream" (l5g). Typed
 * text that could hold the login counts as no name. As iOS ProviderFormValidation.sharedEntryName.
 */
internal fun sharedEntryName(typed: String?, url: String): String = usableName(typed, url) ?: defaultStreamName(url)

/**
 * [text] trimmed, or null when empty or when it could hold a login, ignoring case: `://`, `@`, [url] whole, or, raw
 * or decoded, its user name, password (of any of [CustomPlaylistManager.logins]), query or path (other than `/`). As
 * iOS ShareURLValidation.usableName.
 * ponytail: a very short user name or path (`a`) sends most typed names to the host; safe side of the trade.
 */
internal fun usableName(text: String?, url: String): String? {
    val name = text?.trim().orEmpty()
    if (name.isEmpty()) return null
    val rest = url.substringAfter("://", "")
    val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
    val path = rest.removePrefix(authority).substringBefore('?').substringBefore('#').takeIf { it != "/" }.orEmpty()
    val query = rest.substringAfter('?', "").substringBefore('#')
    val logins = CustomPlaylistManager.logins(url).flatMap { listOf(it.substringBefore(':'), it.substringAfter(':', "")) }
    val parts = logins + listOf(query, path)
    val pieces = listOf("://", "@", url) + parts + parts.map { CustomPlaylistManager.decoded(it) }
    return name.takeUnless { pieces.any { it.isNotEmpty() && name.contains(it, ignoreCase = true) } }
}
