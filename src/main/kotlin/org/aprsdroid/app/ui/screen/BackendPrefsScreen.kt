package org.aprsdroid.app.ui.screen

import android.media.AudioManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CellTower
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.aprsdroid.app.R
import org.aprsdroid.app.ui.component.PreferenceCategoryHeader
import org.aprsdroid.app.ui.component.PreferenceGroupCard
import org.aprsdroid.app.ui.component.PreferenceValueItem
import org.aprsdroid.app.ui.component.ScreenScaffold
import org.aprsdroid.app.ui.viewmodel.BackendDialog
import org.aprsdroid.app.ui.viewmodel.BackendPrefsIntent
import org.aprsdroid.app.ui.viewmodel.BackendPrefsUiState

@Composable
fun BackendPrefsScreen(
    state: BackendPrefsUiState,
    onIntent: (BackendPrefsIntent) -> Unit,
    onNavigateBack: () -> Unit,
    bondedBluetoothDevices: List<Pair<String, String>>,
    hasBluetoothPermission: Boolean,
    onRequestBluetoothPermission: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onOpenDiagnostic: () -> Unit,
    onOpenHelpUrl: (String) -> Unit,
    audioManager: AudioManager?,
    initialCallsign: String,
    initialPasscode: String,
) {
    val protoOptions = listOf(
        "aprsis" to stringResource(R.string.setting_proto_aprsis),
        "ic705" to stringResource(R.string.setting_proto_ic705),
        "usbradio" to stringResource(R.string.setting_proto_usbradio),
        "afsk" to stringResource(R.string.setting_proto_afsk),
        "kiss" to stringResource(R.string.setting_proto_kiss),
        "kenwood" to stringResource(R.string.setting_proto_kenwood),
        "tnc2" to stringResource(R.string.setting_proto_tnc2),
    )
    val aprsIsLinkOptions = listOf(
        "tcp" to stringResource(R.string.setting_aprsis_tcp),
        "udp" to stringResource(R.string.setting_aprsis_udp),
        "http" to stringResource(R.string.setting_aprsis_http),
    )
    val tncLinkOptions = listOf(
        "bluetooth" to stringResource(R.string.setting_tnc_bluetooth),
        "tcpip" to stringResource(R.string.setting_tnc_tcp),
        "usb" to stringResource(R.string.setting_tnc_usb),
    )
    val baudRates = stringArrayResource(R.array.p_serial_baudrates)
    val baudRateOptions = baudRates.map { it to it }
    val afskOutputValues = stringArrayResource(R.array.p_afsk_out_ev)
    val afskOutputLabels = stringArrayResource(R.array.p_afsk_out_e)
    val afskOutputOptions = afskOutputValues.zip(afskOutputLabels)

    ScreenScaffold(
        title = stringResource(R.string.p__connection),
        onBack = onNavigateBack,
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState()),
        ) {
            Spacer(modifier = Modifier.height(8.dp))

            PreferenceCategoryHeader(title = stringResource(R.string.setting_connection_mode))
            PreferenceGroupCard {
                val protoTitle = protoOptions.firstOrNull { it.first == state.proto }
                    ?.second ?: state.proto
                PreferenceValueItem(
                    title = stringResource(R.string.setting_connection_mode),
                    value = protoTitle,
                    summary = stringResource(R.string.setting_connection_mode_summary),
                    icon = Icons.Default.CellTower,
                    onClick = { onIntent(BackendPrefsIntent.OpenDialog(BackendDialog.Protocol)) },
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            when (state.proto) {
                "aprsis" -> AprsIsBackendSettings(
                    state, onIntent, aprsIsLinkOptions, onOpenHelpUrl, initialPasscode,
                )
                "ic705" -> Ic705BackendSettings(
                    state,
                    onIntent,
                    onOpenDiagnostic,
                )
                "usbradio" -> UsbRadioBackendSettings(state, onIntent, audioManager)
                "afsk" -> AfskBackendSettings(state, onIntent, afskOutputOptions)
                "kiss", "kenwood", "tnc2" -> TncBackendSettings(
                    state,
                    onIntent,
                    tncLinkOptions,
                    bondedBluetoothDevices,
                    hasBluetoothPermission,
                    onRequestBluetoothPermission,
                    onOpenBluetoothSettings,
                    onOpenHelpUrl,
                )
            }

            Spacer(modifier = Modifier.height(32.dp))
        }

        BackendPrefsDialogs(
            state,
            onIntent,
            protoOptions,
            aprsIsLinkOptions,
            tncLinkOptions,
            baudRateOptions,
            afskOutputOptions,
            bondedBluetoothDevices,
            audioManager,
            initialCallsign,
            initialPasscode,
        )
    }
}
