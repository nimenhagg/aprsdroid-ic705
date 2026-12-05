package org.aprsdroid.app.ui.viewmodel

import android.content.ContentValues
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.aprsdroid.app.StorageDatabase
import org.aprsdroid.app.data.repository.LatestQuery
import org.aprsdroid.app.data.repository.MessageSource
import org.aprsdroid.app.model.MessageItem
import org.aprsdroid.app.service.ServiceEventBus

data class MessageChatUiState(
    val targetCall: String = "",
    val messages: List<MessageItem> = emptyList(),
)

class MessageChatViewModel(
    private val repository: MessageSource,
    private val bus: ServiceEventBus,
) : ViewModel() {

    private val _uiState = MutableStateFlow(MessageChatUiState())
    val uiState: StateFlow<MessageChatUiState> = _uiState.asStateFlow()

    private val target = MutableStateFlow("")
    private val refreshQueue = LatestQuery(
        scope = viewModelScope,
        initialRequest = "",
        query = { call -> repository.getMessages(call) },
        onResult = { list, call ->
            _uiState.update { if (it.targetCall == call) it.copy(messages = list) else it }
        },
        onFailure = { Log.e("APRSdroid.MessageChat", "Chat query failed", it) },
    )

    init {
        viewModelScope.launch {
            target.collectLatest { call ->
                if (call.isNotEmpty()) {
                    bus.conversationChanges(call).collect {
                        if (target.value == call) refreshQueue.refresh(call)
                    }
                }
            }
        }
    }

    fun refresh(call: String) {
        if (call.isEmpty()) return
        if (target.value == call) {
            refreshQueue.refresh(call)
        } else {
            _uiState.value = MessageChatUiState(targetCall = call)
            target.value = call
        }
    }

    private fun refreshAfterMutation(call: String) {
        bus.invalidateConversation(call)
        if (target.value.isEmpty()) refresh(call)
    }

    fun deleteMessage(id: Long, call: String) {
        viewModelScope.launch {
            repository.deleteMessage(id)
            refreshAfterMutation(call)
        }
    }

    fun restartMessage(item: MessageItem, call: String, onRestartTriggered: () -> Unit) {
        viewModelScope.launch {
            val cv = ContentValues().apply {
                put(StorageDatabase.Companion.Message.TYPE, StorageDatabase.Companion.Message.TYPE_OUT_NEW)
                put(StorageDatabase.Companion.Message.RETRYCNT, 0)
                put(StorageDatabase.Companion.Message.TS, System.currentTimeMillis())
            }
            repository.updateMessage(item.id, cv)
            onRestartTriggered()
            refreshAfterMutation(call)
        }
    }

    fun abortMessage(item: MessageItem, call: String, onAbortTriggered: () -> Unit) {
        viewModelScope.launch {
            repository.updateMessageType(item.id, StorageDatabase.Companion.Message.TYPE_OUT_ABORTED)
            onAbortTriggered()
            refreshAfterMutation(call)
        }
    }

    fun deleteAll(call: String) {
        viewModelScope.launch {
            repository.deleteMessages(call)
            refreshAfterMutation(call)
        }
    }
}
