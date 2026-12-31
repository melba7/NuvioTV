@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.links

import android.os.SystemClock
import android.text.format.DateUtils
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.cloud.CloudLibraryPlaybackInfo
import com.nuvio.tv.core.links.FoundLink
import com.nuvio.tv.ui.components.EmptyScreenState
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.library.CloudFilePickerDialog
import com.nuvio.tv.ui.screens.library.formatCloudSize
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.ImeTeardownKeyBypass
import com.nuvio.tv.ui.util.dpadRepeatThrottle
import com.nuvio.tv.ui.util.imeTeardownKeyBypass

/** A search for links with the viewer's own words, on their own search server. */
@Composable
fun LinkSearchScreen(viewModel: LinkSearchViewModel = hiltViewModel(), onPlay: (CloudLibraryPlaybackInfo) -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var typed by rememberSaveable { mutableStateOf(state.words) }
    var isServerDialogOpen by rememberSaveable { mutableStateOf(false) }
    /** The link that was opened last, to which the focus comes back from the player. */
    var openedKey by rememberSaveable { mutableStateOf<String?>(null) }
    /** Until the viewer moves, the focus stays on the best link, whichever that becomes while sites still answer. */
    var hasMoved by rememberSaveable { mutableStateOf(false) }
    var isFieldFocused by remember { mutableStateOf(false) }
    val fieldFocus = remember { FocusRequester() }
    val linkFocus = remember { FocusRequester() }
    val list = rememberLazyListState()
    val keyboard = LocalSoftwareKeyboardController.current
    val keyBypass = remember { ImeTeardownKeyBypass() }

    LaunchedEffect(Unit) { viewModel.playbacks.collect { onPlay(it) } }

    LaunchedEffect(Unit) {
        repeat(2) { withFrameNanos { } }
        val opened = state.links.indexOfFirst { it.key == openedKey }
        if (opened >= 0) list.scrollToItem(opened)
        if (state.links.isEmpty()) runCatching { fieldFocus.requestFocus() } else runCatching { linkFocus.requestFocus() }
        if (typed.isNotEmpty()) keyboard?.hide()
    }

    val bestKey = state.links.firstOrNull()?.key
    LaunchedEffect(bestKey, hasMoved) {
        // Whoever is typing new words is left alone.
        if (bestKey == null || hasMoved || isFieldFocused && typed.trim() != state.words) return@LaunchedEffect
        list.scrollToItem(0)
        repeat(2) { withFrameNanos { } }
        runCatching { linkFocus.requestFocus() }
        keyboard?.hide()
    }

    fun submit() {
        hasMoved = false
        openedKey = null
        keyboard?.hide()
        viewModel.search(typed)
    }

    Box(
        Modifier.fillMaxSize().imeTeardownKeyBypass(keyBypass).background(NuvioTheme.colors.Background)
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = NuvioTheme.spacing.xxxl).padding(top = NuvioTheme.spacing.lg)) {
            Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
            ) {
                WordsField(
                    words = typed, onChange = { typed = it }, onSubmit = ::submit,
                    modifier = Modifier.weight(1f).focusRequester(fieldFocus).onFocusChanged {
                        isFieldFocused = it.isFocused
                        keyBypass.onTextFieldFocusChanged(it.isFocused)
                    },
                )
                ServerButton(onClick = { isServerDialogOpen = true })
            }
            Text(
                text = statusOf(state), style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary, maxLines = 1,
                modifier = Modifier.padding(vertical = NuvioTheme.spacing.md),
            )
            Links(
                state, list, focusKey = openedKey?.takeIf { key -> state.links.any { it.key == key } } ?: bestKey, linkFocus = linkFocus,
                onMove = { hasMoved = true },
                onOpen = { link ->
                    openedKey = link.key
                    hasMoved = true
                    viewModel.open(link)
                },
                onServer = { isServerDialogOpen = true },
                onFindServer = viewModel::findServer,
                onRetry = { if (typed.isBlank()) viewModel.findServer() else submit() },
            )
        }
    }

    state.opening?.let { opening -> OpeningDialog(opening, viewModel) }
    if (isServerDialogOpen) {
        SearchServerDialog(
            address = state.serverAddress.orEmpty(),
            onFind = { isServerDialogOpen = false; viewModel.findServer() },
            onSave = { address, key -> isServerDialogOpen = false; viewModel.setServer(address, key) },
            onDismiss = { isServerDialogOpen = false },
        )
    }
}

@Composable
private fun statusOf(state: LinkSearchUiState): String = when {
    state.isLookingForServer -> stringResource(R.string.link_search_looking_for_server)
    state.isSearching && state.sites == 0 -> stringResource(R.string.link_search_starting)
    state.isSearching -> stringResource(R.string.link_search_progress, linksOf(state), state.answered, state.sites)
    state.sites > 0 && state.failed > 0 -> stringResource(R.string.link_search_done_with_failures, linksOf(state), state.failed, state.sites)
    state.sites > 0 -> stringResource(R.string.link_search_done, linksOf(state), pluralStringResource(R.plurals.link_search_sites, state.sites, state.sites))
    else -> ""
}

@Composable
private fun linksOf(state: LinkSearchUiState): String = pluralStringResource(R.plurals.link_search_links, state.links.size, state.links.size)

@Composable
private fun WordsField(words: String, onChange: (String) -> Unit, onSubmit: () -> Unit, modifier: Modifier) {
    // The keyboard of some TVs reports an empty text of its own when the field gets the focus or is selected again.
    var touchedAtMs by remember { mutableLongStateOf(Long.MIN_VALUE) }
    var value by remember { mutableStateOf(TextFieldValue(words, TextRange(words.length))) }
    if (value.text != words) value = TextFieldValue(words, TextRange(words.length))
    OutlinedTextField(
        value = value,
        onValueChange = { new ->
            val isOfKeyboard = new.text.isEmpty() && value.text.isNotEmpty() && SystemClock.uptimeMillis() - touchedAtMs < 500
            if (!isOfKeyboard) {
                value = new
                if (new.text != words) onChange(new.text)
            }
        },
        modifier = modifier
            .onFocusChanged { if (it.isFocused) touchedAtMs = SystemClock.uptimeMillis() }
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                if (key.keyCode == KeyEvent.KEYCODE_DPAD_CENTER && key.action == KeyEvent.ACTION_DOWN) touchedAtMs = SystemClock.uptimeMillis()
                val isEnter = key.keyCode == KeyEvent.KEYCODE_ENTER || key.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                if (isEnter && key.action == KeyEvent.ACTION_DOWN) onSubmit()
                isEnter
            },
        placeholder = { Text(stringResource(R.string.link_search_placeholder), color = NuvioTheme.colors.TextTertiary) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
        shape = RoundedCornerShape(NuvioTheme.radii.md),
        textStyle = TextStyle(textDirection = TextDirection.Content),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = NuvioTheme.colors.BackgroundCard, unfocusedContainerColor = NuvioTheme.colors.BackgroundCard,
            focusedIndicatorColor = NuvioTheme.colors.FocusRing, unfocusedIndicatorColor = NuvioTheme.colors.Border,
            focusedTextColor = NuvioTheme.colors.TextPrimary, unfocusedTextColor = NuvioTheme.colors.TextPrimary,
            cursorColor = NuvioTheme.colors.FocusRing,
        ),
    )
}

@Composable
private fun ServerButton(onClick: () -> Unit) {
    var isFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(NuvioTheme.radii.md)
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .onFocusChanged { isFocused = it.isFocused }
            .size(NuvioTheme.spacing.huge)
            .border(
                if (isFocused) NuvioTheme.spacing.xxs else NuvioTheme.spacing.hairline,
                if (isFocused) NuvioTheme.colors.FocusRing else NuvioTheme.colors.Border, shape,
            )
            .background(NuvioTheme.colors.BackgroundCard, shape),
    ) {
        Icon(Icons.Default.Dns, contentDescription = stringResource(R.string.link_search_server), tint = NuvioTheme.colors.TextPrimary)
    }
}

@Composable
private fun Links(
    state: LinkSearchUiState,
    list: LazyListState,
    focusKey: String?,
    linkFocus: FocusRequester,
    onMove: () -> Unit,
    onOpen: (FoundLink) -> Unit,
    onServer: () -> Unit,
    onFindServer: () -> Unit,
    onRetry: () -> Unit,
) {
    val problem = state.problem
    when {
        state.links.isNotEmpty() -> LazyColumn(
            state = list,
            modifier = Modifier.fillMaxSize().dpadRepeatThrottle().onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                if (key.action == KeyEvent.ACTION_DOWN && key.keyCode in ARROWS) onMove()
                false
            },
            // The frame of the first link needs some room too.
            contentPadding = PaddingValues(top = NuvioTheme.spacing.xs, bottom = NuvioTheme.spacing.xxxl),
            verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
        ) {
            itemsIndexed(state.links, key = { _, link -> link.key }) { _, link ->
                LinkRow(
                    link, isReady = link.torrent?.infoHash in state.ready, onClick = { onOpen(link) },
                    modifier = if (link.key == focusKey) Modifier.focusRequester(linkFocus) else Modifier,
                )
            }
        }
        state.isSearching || state.isLookingForServer -> Box(Modifier.fillMaxSize(), Alignment.Center) { LoadingIndicator() }
        problem != null -> ProblemNote(problem, state.serverAddress, onServer, onFindServer, onRetry)
        state.words.isNotEmpty() && state.sites > 0 -> EmptyScreenState(
            title = stringResource(R.string.link_search_nothing_title), subtitle = stringResource(R.string.link_search_nothing_subtitle),
            icon = Icons.Default.Search,
        )
        else -> EmptyScreenState(
            title = stringResource(R.string.link_search_start_title), subtitle = stringResource(R.string.link_search_start_subtitle),
            icon = Icons.Default.Search,
        )
    }
}

@Composable
private fun LinkRow(link: FoundLink, isReady: Boolean, onClick: () -> Unit, modifier: Modifier) {
    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.colors(containerColor = NuvioTheme.colors.BackgroundCard, focusedContainerColor = NuvioTheme.colors.FocusBackground),
        shape = CardDefaults.shape(RoundedCornerShape(10.dp)),
        scale = CardDefaults.scale(focusedScale = 1f),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xxs)) {
                Text(
                    link.title, style = MaterialTheme.typography.bodyLarge, color = NuvioTheme.colors.TextPrimary,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(factsOf(link), style = MaterialTheme.typography.bodySmall, color = NuvioTheme.colors.TextSecondary, maxLines = 1)
            }
            if (isReady) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xs)) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, tint = NuvioTheme.colors.TextPrimary, modifier = Modifier.size(20.dp))
                    Text(stringResource(R.string.link_search_ready), style = MaterialTheme.typography.labelMedium, color = NuvioTheme.colors.TextPrimary)
                }
            }
        }
    }
}

@Composable
private fun factsOf(link: FoundLink): String = listOfNotNull(
    formatCloudSize(link.sizeBytes),
    link.seeds?.let { pluralStringResource(R.plurals.link_search_seeds, it, it) },
    link.site.takeIf { it.isNotBlank() },
    link.publishedAtMs.takeIf { it > 0 }?.let {
        DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS).toString()
    },
).joinToString("  \u00B7  ")

@Composable
private fun ProblemNote(
    problem: LinkSearchUiState.Problem,
    address: String?,
    onServer: () -> Unit,
    onFindServer: () -> Unit,
    onRetry: () -> Unit,
) {
    val isAddressKnown = problem != LinkSearchUiState.Problem.NO_SERVER
    Column(
        Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg, Alignment.CenterVertically),
    ) {
        Text(
            when (problem) {
                LinkSearchUiState.Problem.NO_SERVER -> stringResource(R.string.link_search_no_server)
                LinkSearchUiState.Problem.SERVER_SILENT -> stringResource(R.string.link_search_server_silent, address.orEmpty())
                LinkSearchUiState.Problem.NEEDS_KEY -> stringResource(R.string.link_search_needs_key, address.orEmpty())
                LinkSearchUiState.Problem.NOT_A_SERVER -> stringResource(R.string.link_search_not_a_server)
                LinkSearchUiState.Problem.NO_SITES -> stringResource(R.string.link_search_no_sites)
            },
            style = MaterialTheme.typography.bodyLarge, color = NuvioTheme.colors.TextSecondary,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
            if (isAddressKnown) TextButton(stringResource(R.string.action_retry), onRetry)
            TextButton(stringResource(R.string.link_search_find_server), onFindServer)
            TextButton(stringResource(R.string.link_search_enter_server), onServer)
        }
    }
}

@Composable
private fun OpeningDialog(opening: LinkSearchUiState.Opening, viewModel: LinkSearchViewModel) {
    if (opening is LinkSearchUiState.Opening.Choosing) {
        CloudFilePickerDialog(
            item = opening.item, resolvingFileKey = null, onPlay = { viewModel.play(opening.item, it) }, onDismiss = viewModel::closeOpening,
        )
        return
    }
    val close = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { close.requestFocus() } }
    NuvioDialog(onDismiss = viewModel::closeOpening, title = opening.link.title, width = 640.dp) {
        Text(
            when (opening) {
                is LinkSearchUiState.Opening.Downloading ->
                    if (opening.isStuck) stringResource(R.string.link_search_download_stuck)
                    else stringResource(R.string.link_search_downloading, opening.percent)
                is LinkSearchUiState.Opening.Failed -> when (opening.reason) {
                    LinkSearchUiState.Reason.NOT_CONNECTED -> stringResource(R.string.link_search_not_connected)
                    LinkSearchUiState.Reason.NO_TORRENT -> stringResource(R.string.link_search_no_torrent)
                    LinkSearchUiState.Reason.NO_VIDEO -> stringResource(R.string.link_search_no_video)
                    LinkSearchUiState.Reason.REFUSED -> stringResource(R.string.link_search_refused, opening.message)
                }
                else -> stringResource(R.string.link_search_opening)
            },
            style = MaterialTheme.typography.bodyLarge, color = NuvioTheme.colors.TextSecondary,
        )
        TextButton(stringResource(R.string.action_close), viewModel::closeOpening, Modifier.focusRequester(close))
    }
}

@Composable
private fun SearchServerDialog(address: String, onFind: () -> Unit, onSave: (String, String) -> Unit, onDismiss: () -> Unit) {
    var newAddress by remember { mutableStateOf(address) }
    var key by remember { mutableStateOf("") }
    NuvioDialog(
        onDismiss = onDismiss, title = stringResource(R.string.link_search_server), subtitle = stringResource(R.string.link_search_server_help),
        width = 700.dp,
    ) {
        ServerField(newAddress, { newAddress = it }, stringResource(R.string.link_search_server_address))
        ServerField(key, { key = it }, stringResource(R.string.link_search_server_key))
        Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
            TextButton(stringResource(R.string.link_search_find_server), onFind)
            TextButton(stringResource(R.string.action_save), { onSave(newAddress, key) })
            TextButton(stringResource(R.string.action_cancel), onDismiss)
        }
    }
}

@Composable
private fun ServerField(value: String, onChange: (String) -> Unit, placeholder: String) {
    OutlinedTextField(
        value = value, onValueChange = onChange, modifier = Modifier.fillMaxWidth(), singleLine = true,
        placeholder = { Text(placeholder, color = NuvioTheme.colors.TextTertiary) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next, autoCorrectEnabled = false),
        shape = RoundedCornerShape(NuvioTheme.radii.md),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = NuvioTheme.colors.BackgroundCard, unfocusedContainerColor = NuvioTheme.colors.BackgroundCard,
            focusedIndicatorColor = NuvioTheme.colors.FocusRing, unfocusedIndicatorColor = NuvioTheme.colors.Border,
            focusedTextColor = NuvioTheme.colors.TextPrimary, unfocusedTextColor = NuvioTheme.colors.TextPrimary,
            cursorColor = NuvioTheme.colors.FocusRing,
        ),
    )
}

@Composable
private fun TextButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick, modifier = modifier, shape = ButtonDefaults.shape(RoundedCornerShape(NuvioTheme.radii.md)),
        colors = ButtonDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard, contentColor = NuvioTheme.colors.TextPrimary,
            focusedContainerColor = NuvioTheme.colors.FocusBackground, focusedContentColor = NuvioTheme.colors.Primary,
        ),
    ) { Text(text) }
}

private val ARROWS = setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)
