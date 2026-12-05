package org.aprsdroid.app.ui.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.aprsdroid.app.data.repository.LatestQuery
import org.aprsdroid.app.data.repository.StationDetailsSource
import org.aprsdroid.app.model.LogPostItem
import org.aprsdroid.app.model.StationItem
import org.aprsdroid.app.service.ServiceEventBus

/**
 * Immutable UI state for Station details screen.
 */
data class StationUiState(
    val targetCall: String = "",
    val stationItem: StationItem? = null,
    val ssidList: List<StationItem> = emptyList(),
    val postList: List<LogPostItem> = emptyList(),
    val myLat: Int = 0,
    val myLon: Int = 0,
)

/**
 * ViewModel managing station detail data, SSID alternates, and post history.
 * Batches refreshes to prevent UI jank during high-throughput packet bursts.
 */
class StationViewModel(
    private val repository: StationDetailsSource,
    private val bus: ServiceEventBus,
) : ViewModel() {

    private val _uiState = MutableStateFlow(StationUiState())
    val uiState: StateFlow<StationUiState> = _uiState.asStateFlow()

    private data class Request(val targetCall: String, val myCall: String)

    private val selected = MutableStateFlow(Request("", ""))
    private val refreshQueue = LatestQuery(
        scope = viewModelScope,
        initialRequest = selected.value,
        query = { request -> repository.getStationDetails(request.targetCall, request.myCall) },
        onResult = { details, request ->
            if (selected.value == request) {
                _uiState.value = StationUiState(
                    targetCall = request.targetCall,
                    stationItem = details.stationItem,
                    ssidList = details.ssidList,
                    postList = details.postList,
                    myLat = details.myLat,
                    myLon = details.myLon,
                )
            }
        },
        onFailure = { Log.e("APRSdroid.Station", "Station query failed", it) },
    )

    init {
        viewModelScope.launch {
            selected.collectLatest { request ->
                if (request.targetCall.isNotEmpty()) {
                    bus.stationChanges(request.targetCall).collect {
                        if (selected.value == request) refreshQueue.refresh(request)
                    }
                }
            }
        }
    }

    fun requestRefresh(targetCall: String, myCall: String) {
        if (targetCall.isBlank()) return
        val request = Request(targetCall, myCall)
        if (selected.value == request) {
            refreshQueue.refresh(request)
        } else {
            if (selected.value.targetCall != targetCall) _uiState.value = StationUiState(targetCall = targetCall)
            selected.value = request
        }
    }
}
