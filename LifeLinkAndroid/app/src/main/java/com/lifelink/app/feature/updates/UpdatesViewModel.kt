package com.lifelink.app.feature.updates

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.lifelink.app.data.repository.UpdatesRepository
import com.lifelink.app.domain.UpdateItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val NOTIFICATION_SYNC_INTERVAL_MILLIS = 60_000L

class UpdatesViewModel(private val repository: UpdatesRepository) : ViewModel() {
    val updates: StateFlow<List<UpdateItem>> = repository.observe()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            while (isActive) {
                try {
                    repository.sync()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep the local inbox available while offline; retry on the next interval.
                }
                delay(NOTIFICATION_SYNC_INTERVAL_MILLIS)
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            runCatching { repository.sync() }
        }
    }

    fun markRead(id: String) {
        viewModelScope.launch {
            runCatching { repository.markRead(id) }
        }
    }

    fun markAllRead() {
        viewModelScope.launch {
            runCatching { repository.markAllRead() }
        }
    }
}

class UpdatesViewModelFactory(private val repository: UpdatesRepository) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = UpdatesViewModel(repository) as T
}
