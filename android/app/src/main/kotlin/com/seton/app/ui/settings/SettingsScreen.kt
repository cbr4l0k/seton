package com.seton.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.seton.app.R
import com.seton.app.ui.assistant.AssistantSetup
import com.seton.app.ui.assistant.AssistantViewModel
import com.seton.app.ui.media.MediaSessionSetup
import com.seton.app.ui.media.MediaSessionViewModel
import com.seton.app.ui.sync.SyncSetup
import com.seton.app.ui.sync.SyncViewModel

/** Each setting is a card in the column. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onClose: () -> Unit,
    onPair: () -> Unit,
    onOpenSync: () -> Unit,
    assistant: AssistantViewModel = viewModel(factory = AssistantViewModel.Factory),
    media: MediaSessionViewModel = viewModel(factory = MediaSessionViewModel.Factory),
    sync: SyncViewModel = viewModel(factory = SyncViewModel.Factory),
) {
    val assistantActive by assistant.active.collectAsStateWithLifecycle()
    val batteryUnrestricted by assistant.batteryUnrestricted.collectAsStateWithLifecycle()
    val mediaEnabled by media.enabled.collectAsStateWithLifecycle()
    val syncState by sync.state.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        assistant.refresh()
        media.refresh()
        sync.refresh()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClose) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back)) }
                },
            )
        },
    ) { insets ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(insets)
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AssistantSetup(assistantActive, batteryUnrestricted)
            // Closer to the card it is about than to the next one.
            Supporting(R.string.assistant_without, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp))
            SyncSetup(syncState, onPair, onOpenSync)
            MediaSessionSetup(mediaEnabled)
        }
    }
}
