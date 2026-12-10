package com.lifelink.app.feature.updates

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.lifelink.app.data.repository.UpdatesRepository
import com.lifelink.app.domain.UpdateItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val NOTIFICATION_SYNC_INTERVAL_MILLIS = 60_000L

data class UpdatesUiState(
    val isRefreshing: Boolean = false,
    val actionInProgress: Boolean = false,
    val errorMessage: String? = null,
    val lastSyncedAtEpochMillis: Long? = null,
)

class UpdatesViewModel(private val repository: UpdatesRepository) : ViewModel() {
    val updates: StateFlow<List<UpdateItem>> = repository.observe()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _state = MutableStateFlow(UpdatesUiState())
    val state: StateFlow<UpdatesUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            while (isActive) {
                try {
                    repository.sync()
                    _state.value = _state.value.copy(
                        errorMessage = null,
                        lastSyncedAtEpochMillis = System.currentTimeMillis(),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep cached activity available and expose that it may be stale.
                    _state.value = _state.value.copy(
                        errorMessage = _state.value.errorMessage
                            ?: "Updates may be out of date. Check your connection and retry.",
                    )
                }
                delay(NOTIFICATION_SYNC_INTERVAL_MILLIS)
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            _state.value = _state.value.copy(isRefreshing = true, errorMessage = null)
            try {
                repository.sync()
                _state.value = _state.value.copy(
                    isRefreshing = false,
                    errorMessage = null,
                    lastSyncedAtEpochMillis = System.currentTimeMillis(),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.value = _state.value.copy(
                    isRefreshing = false,
                    errorMessage = "Updates could not be refreshed. Check your connection and try again.",
                )
            }
        }
    }

    fun markRead(id: String) {
        viewModelScope.launch {
            _state.value = _state.value.copy(actionInProgress = true, errorMessage = null)
            try {
                repository.markRead(id)
                _state.value = _state.value.copy(actionInProgress = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.value = _state.value.copy(
                    actionInProgress = false,
                    errorMessage = "This update could not be marked as read. Please retry.",
                )
            }
        }
    }

    fun markAllRead() {
        viewModelScope.launch {
            _state.value = _state.value.copy(actionInProgress = true, errorMessage = null)
            try {
                repository.markAllRead()
                _state.value = _state.value.copy(actionInProgress = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.value = _state.value.copy(
                    actionInProgress = false,
                    errorMessage = "Updates could not be marked as read. Please retry.",
                )
            }
        }
    }
}

class UpdatesViewModelFactory(private val repository: UpdatesRepository) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = UpdatesViewModel(repository) as T
}
