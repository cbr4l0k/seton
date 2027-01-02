package com.seton.app.ui.sync

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.seton.app.core.SetonCoreException
import com.seton.app.core.SyncState
import com.seton.app.core.SyncStatusInfo
import com.seton.app.core.WebDavAuth
import com.seton.app.sync.PrivateCa
import com.seton.app.sync.SyncManager
import com.seton.app.ui.container
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Why sync isn't working, as far as it changes what to do about it. */
enum class SyncTrouble { Unreachable, Refused, Broken, MustPairAgain }

sealed interface SyncUiState {
    data object Loading : SyncUiState

    data object Unpaired : SyncUiState

    data class Paired(
        val status: SyncStatusInfo,
        val syncing: Boolean = false,
        val trouble: SyncTrouble? = null,
        /** What seton-core said about [trouble]. */
        val detail: String? = null,
        val username: String? = null,
        /** The name of the private certificate authority, if one is trusted. */
        val privateCa: String? = null,
        val pinned: Boolean = false,
        val unlinking: Boolean = false,
    ) : SyncUiState {
        val lastSynced: Instant? = status.lastSyncedAt?.let {
            try {
                OffsetDateTime.parse(it).toInstant()
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }
}

/** Only reads what is stored on the phone, until the phone is paired. */
class SyncViewModel(private val sync: SyncManager) : ViewModel() {
    private val _state = MutableStateFlow<SyncUiState>(SyncUiState.Loading)
    val state: StateFlow<SyncUiState> = _state.asStateFlow()

    private val loading = Mutex()

    init {
        // Also follows syncs that run in the background.
        viewModelScope.launch { sync.activity.collect { load() } }
    }

    fun refresh() {
        viewModelScope.launch { load() }
    }

    fun syncNow() {
        viewModelScope.launch {
            try {
                sync.syncNow()
            } catch (_: SetonCoreException) {
                // SyncManager.activity has it.
            }
            load()
        }
    }

    /** Syncs right after pairing, so that a wrong password or address shows at once. */
    fun syncFirstTime() {
        viewModelScope.launch {
            load()
            val paired = _state.value as? SyncUiState.Paired ?: return@launch
            if (paired.lastSynced == null && paired.trouble == null && !paired.syncing) syncNow()
        }
    }

    fun unlink() {
        updatePaired { it.copy(unlinking = true) }
        viewModelScope.launch {
            try {
                sync.unpair()
            } catch (e: SetonCoreException) {
                // The keys are already gone by then, and pairing again clears what is left.
                Log.w("SyncViewModel", "could not reset sync state", e)
            }
            load()
        }
    }

    /** One at a time, so that an older answer never replaces a newer one. */
    private suspend fun load() = loading.withLock {
        if (!sync.isPaired()) {
            _state.value = SyncUiState.Unpaired
            return@withLock
        }
        val next = try {
            val status = sync.status()
            val config = sync.savedConfig()
            val activity = sync.activity.value
            SyncUiState.Paired(
                status = status,
                syncing = activity.syncing,
                trouble = if (status.paired) activity.failure?.trouble() else SyncTrouble.MustPairAgain,
                detail = activity.failure?.let { status.lastError ?: it.message },
                username = (config?.webDavAuth as? WebDavAuth.Basic)?.username,
                privateCa = config?.customRootCaPem?.let { PrivateCa.parse(it.toByteArray())?.name },
                pinned = config?.spkiPinB64u != null,
            )
        } catch (e: SetonCoreException) {
            SyncUiState.Paired(NO_STATUS, trouble = SyncTrouble.MustPairAgain, detail = e.message)
        }
        _state.update { old ->
            next.copy(unlinking = (old as? SyncUiState.Paired)?.unlinking == true && sync.isPaired())
        }
    }

    private fun updatePaired(change: (SyncUiState.Paired) -> SyncUiState) =
        _state.update { if (it is SyncUiState.Paired) change(it) else it }

    private fun SetonCoreException.trouble() = when (this) {
        is SetonCoreException.SyncTransient -> SyncTrouble.Unreachable
        is SetonCoreException.SyncUnauthorized -> SyncTrouble.Refused
        else -> SyncTrouble.Broken
    }

    companion object {
        private val NO_STATUS = SyncStatusInfo(
            state = SyncState.Stopped,
            paired = false,
            enabled = false,
            deviceId = "",
            mailboxId = null,
            backend = null,
            serverUrl = null,
            pendingOutboxCount = 0,
            unresolvedConflictCount = 0,
            lastSyncedAt = null,
            lastError = null,
        )

        val Factory = viewModelFactory {
            initializer { SyncViewModel(container.syncManager) }
        }
    }
}
