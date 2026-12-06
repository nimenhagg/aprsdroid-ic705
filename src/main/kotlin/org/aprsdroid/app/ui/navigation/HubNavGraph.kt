package org.aprsdroid.app.ui.navigation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable

@Composable
internal fun HubNavGraph(
    navController: NavHostController,
    stations: @Composable () -> Unit,
    map: @Composable () -> Unit,
    messages: @Composable () -> Unit,
    packets: @Composable () -> Unit,
) {
    val stationsContent by rememberUpdatedState(stations)
    val mapContent by rememberUpdatedState(map)
    val messagesContent by rememberUpdatedState(messages)
    val packetsContent by rememberUpdatedState(packets)
    NavHost(
        navController = navController,
        startDestination = MainRoutes.STATIONS,
        // Only the navigation bar indicator animates between these top-level destinations.
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
        popEnterTransition = { EnterTransition.None },
        popExitTransition = { ExitTransition.None },
    ) {
        composable(MainRoutes.STATIONS) { stationsContent() }
        composable(MainRoutes.MAP) { mapContent() }
        composable(MainRoutes.MESSAGES) { messagesContent() }
        composable(MainRoutes.PACKETS) { packetsContent() }
    }
}
