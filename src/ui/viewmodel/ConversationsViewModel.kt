package org.aprsdroid.app.ui.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.aprsdroid.app.data.repository.LatestQuery
import org.aprsdroid.app.data.repository.MessageSource
import org.aprsdroid.app.model.ConversationItem
import org.aprsdroid.app.service.ServiceEventBus

data class ConversationsUiState(
    val conversations: List<ConversationItem> = emptyList()
)

class ConversationsViewModel(
    private val repository: MessageSource,
    private val bus: ServiceEventBus,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ConversationsUiState())
    val uiState: StateFlow<ConversationsUiState> = _uiState.asStateFlow()

    private val refreshQueue = LatestQuery(
        scope = viewModelScope,
        initialRequest = Unit,
        query = { repository.getConversations() },
        onResult = { list, _ -> _uiState.update { it.copy(conversations = list) } },
        onFailure = { Log.e("APRSdroid.Conversations", "Conversation query failed", it) },
    )

    init {
        viewModelScope.launch {
            bus.messageVersion.collect { version ->
                if (version == 0L) return@collect
                refresh()
            }
        }
    }

    fun refresh() {
        refreshQueue.refresh(Unit)
    }

    fun deleteConversation(call: String) {
        viewModelScope.launch {
            repository.deleteMessages(call)
            bus.invalidateConversation(call)
        }
    }

    fun deleteAllConversations() {
        viewModelScope.launch {
            repository.deleteAllMessages()
            bus.invalidateAllConversations()
        }
    }
}
