package com.seton.app.ui.sync

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.seton.app.core.SetonCoreException
import com.seton.app.sync.PairingField
import com.seton.app.sync.PairingForm
import com.seton.app.sync.PairingProblem
import com.seton.app.sync.PrivateCa
import com.seton.app.sync.SyncManager
import com.seton.app.ui.EDIT_SERVER
import com.seton.app.ui.container
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class PairStep { Scan, Code, Details }

data class PairUiState(
    val step: PairStep = PairStep.Scan,
    val code: String = "",
    /** The last thing scanned or pasted wasn't a Seton pairing code. */
    val codeRefused: Boolean = false,
    val form: PairingForm = PairingForm(),
    /** Shown once the user has tried to pair, so that empty fields aren't errors from the start. */
    val problems: Map<PairingField, PairingProblem> = emptyMap(),
    val pairing: Boolean = false,
    /** What seton-core said when it refused the details. */
    val refused: String? = null,
    val done: Boolean = false,
) {
    override fun toString() = "PairUiState(step=$step, form=$form)"
}

/**
 * Nothing here uses the network, or is kept if Android closes the app: the state holds the
 * sync key. The server is first contacted after the user has confirmed it.
 */
class PairViewModel(private val sync: SyncManager, editServer: Boolean) : ViewModel() {
    private val _state = MutableStateFlow(
        PairUiState(step = if (editServer) PairStep.Details else PairStep.Scan),
    )
    val state: StateFlow<PairUiState> = _state.asStateFlow()

    /** The camera sees the same code many times a second. */
    private var lastScanned: String? = null

    init {
        if (editServer) {
            viewModelScope.launch {
                val saved = sync.savedConfig()
                _state.update {
                    if (saved != null) it.copy(form = PairingForm.from(saved)) else it.copy(step = PairStep.Scan)
                }
            }
        }
    }

    fun onScanned(raw: String) {
        if (raw == lastScanned || _state.value.step != PairStep.Scan) return
        lastScanned = raw
        read(raw)
    }

    fun onCodeChange(code: String) = _state.update { it.copy(code = code, codeRefused = false) }

    fun submitCode() = read(_state.value.code)

    fun enterCode() = go(PairStep.Code)

    fun enterDetails() = _state.update {
        it.copy(
            step = PairStep.Details,
            form = if (it.form.scanned) PairingForm() else it.form,
            problems = emptyMap(),
            refused = null,
        )
    }

    fun scan() = go(PairStep.Scan)

    /** Problems shown for a field go away as it is edited. */
    fun edit(change: (PairingForm) -> PairingForm) = _state.update {
        val form = change(it.form)
        val remaining = form.problems()
        it.copy(form = form, problems = it.problems.filterKeys(remaining::containsKey), refused = null)
    }

    fun importCertificate(resolver: ContentResolver, file: Uri) {
        viewModelScope.launch {
            val ca = withContext(Dispatchers.IO) {
                try {
                    resolver.openInputStream(file)?.use { it.readUpTo(MAX_CERTIFICATE) }?.let(PrivateCa::parse)
                } catch (_: IOException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
            }
            if (ca != null) {
                edit { it.copy(certificate = ca.pem) }
            } else {
                _state.update {
                    it.copy(problems = it.problems + (PairingField.Certificate to PairingProblem.Invalid))
                }
            }
        }
    }

    fun pair() {
        val form = _state.value.form
        val problems = form.problems()
        if (_state.value.pairing) return
        _state.update { it.copy(problems = problems, refused = null, pairing = problems.isEmpty()) }
        if (problems.isNotEmpty()) return
        viewModelScope.launch {
            try {
                sync.pair(form.toConfig())
                _state.update { it.copy(pairing = false, done = true) }
            } catch (e: SetonCoreException) {
                _state.update { it.copy(pairing = false, refused = e.message.orEmpty()) }
            }
        }
    }

    private fun go(step: PairStep) {
        lastScanned = null
        _state.update { it.copy(step = step, codeRefused = false, refused = null) }
    }

    private fun read(raw: String) {
        viewModelScope.launch {
            try {
                val form = PairingForm.from(sync.parsePairingPayload(raw.trim()))
                _state.update {
                    it.copy(
                        step = PairStep.Details,
                        code = "",
                        codeRefused = false,
                        form = form,
                        problems = emptyMap(),
                        refused = null,
                    )
                }
            } catch (_: SetonCoreException) {
                _state.update { it.copy(codeRefused = true) }
            }
        }
    }

    /** Null if there is more, as when a video is picked by mistake. */
    private fun InputStream.readUpTo(limit: Int): ByteArray? {
        val buffer = ByteArray(limit + 1)
        var size = 0
        while (size < buffer.size) {
            val count = read(buffer, size, buffer.size - size)
            if (count < 0) return buffer.copyOf(size)
            size += count
        }
        return null
    }

    companion object {
        /** Far more than a chain of certificates needs. */
        private const val MAX_CERTIFICATE = 256 * 1024

        val Factory = viewModelFactory {
            initializer {
                val arguments: SavedStateHandle = createSavedStateHandle()
                PairViewModel(container.syncManager, arguments[EDIT_SERVER] ?: false)
            }
        }
    }
}
