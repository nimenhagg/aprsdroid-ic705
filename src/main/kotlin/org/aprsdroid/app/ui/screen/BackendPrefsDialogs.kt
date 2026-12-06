package org.aprsdroid.app.ui.screen

import android.media.AudioManager
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.aprsdroid.app.R
import org.aprsdroid.app.radio.RadioAudioDevice
import org.aprsdroid.app.radio.WlanRadioModel
import org.aprsdroid.app.ui.component.PasscodeDialogCompose
import org.aprsdroid.app.ui.component.PreferenceEditDialog
import org.aprsdroid.app.ui.component.PreferenceSelectDialog
import org.aprsdroid.app.ui.component.RadioSelectDialog
import org.aprsdroid.app.ui.viewmodel.BackendDialog
import org.aprsdroid.app.ui.viewmodel.BackendPrefsIntent
import org.aprsdroid.app.ui.viewmodel.BackendPrefsUiState

@Composable
internal fun BackendPrefsDialogs(
    state: BackendPrefsUiState,
    onIntent: (BackendPrefsIntent) -> Unit,
    protoOptions: List<Pair<String, String>>,
    aprsIsLinkOptions: List<Pair<String, String>>,
    tncLinkOptions: List<Pair<String, String>>,
    baudRateOptions: List<Pair<String, String>>,
    afskOutputOptions: List<Pair<String, String>>,
    bondedBluetoothDevices: List<Pair<String, String>>,
    audioManager: AudioManager?,
    initialCallsign: String,
    initialPasscode: String,
) {
    when (val dialog = state.activeDialog) {
        BackendDialog.Protocol -> {
            PreferenceSelectDialog(
                title = stringResource(R.string.setting_connection_mode),
                options = protoOptions,
                selected = state.proto,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { selected -> onIntent(BackendPrefsIntent.SelectProtocol(selected)) },
            )
        }

        BackendDialog.AprsIsLink -> {
            PreferenceSelectDialog(
                title = stringResource(R.string.setting_aprsis_transport),
                options = aprsIsLinkOptions,
                selected = state.aprsisLink,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { selected -> onIntent(BackendPrefsIntent.SelectAprsIsLink(selected)) },
            )
        }

        BackendDialog.TncLink -> {
            PreferenceSelectDialog(
                title = stringResource(R.string.setting_tnc_transport),
                options = tncLinkOptions,
                selected = state.tncLink,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { selected -> onIntent(BackendPrefsIntent.SelectTncLink(selected)) },
            )
        }

        BackendDialog.BluetoothDevice -> {
            PreferenceSelectDialog(
                title = stringResource(R.string.p_bt_tnc_device_entry),
                options = bondedBluetoothDevices,
                selected = state.btMac,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { address -> onIntent(BackendPrefsIntent.SelectBluetoothDevice(address)) },
            )
        }

        BackendDialog.BaudRate -> {
            PreferenceSelectDialog(
                title = stringResource(R.string.p_serial_baudrate),
                options = baudRateOptions,
                selected = state.baudRate,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { baud -> onIntent(BackendPrefsIntent.SelectBaudRate(baud)) },
            )
        }

        BackendDialog.AfskOutput -> {
            PreferenceSelectDialog(
                title = stringResource(R.string.p_afsk_output),
                options = afskOutputOptions,
                selected = state.afskOutput,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { output -> onIntent(BackendPrefsIntent.SelectAfskOutput(output)) },
            )
        }

        BackendDialog.Passcode -> {
            PasscodeDialogCompose(
                initialCallsign = initialCallsign,
                initialPasscode = initialPasscode,
                firstRun = false,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSave = { call, pass ->
                    onIntent(BackendPrefsIntent.SavePasscode(call, pass))
                },
            )
        }

        BackendDialog.RadioModel -> {
            RadioSelectDialog(
                selectedModelId = state.radioModelId,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { profile ->
                    onIntent(BackendPrefsIntent.SelectRadioModel(profile))
                },
            )
        }

        BackendDialog.RadioBaudRate -> {
            PreferenceSelectDialog(
                title = stringResource(R.string.setting_usbradio_baudrate),
                options = baudRateOptions,
                selected = state.radioBaudRate,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { baud -> onIntent(BackendPrefsIntent.SelectRadioBaudRate(baud)) },
            )
        }

        BackendDialog.RadioAudioDevice -> {
            val usbOutputs = audioManager?.let { RadioAudioDevice.listUsbDevices(it, isInput = false) }.orEmpty()
            val audioOptions = buildList {
                add("-1" to stringResource(R.string.setting_usbradio_audio_auto))
                usbOutputs.forEach { dev ->
                    add(dev.id.toString() to (dev.productName.ifEmpty { "USB Audio" } + " (ID: ${dev.id})"))
                }
            }
            PreferenceSelectDialog(
                title = stringResource(R.string.setting_usbradio_audio_device),
                options = audioOptions,
                selected = state.radioAudioDeviceOut,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { devId -> onIntent(BackendPrefsIntent.SelectRadioAudioDevice(devId)) },
            )
        }

        BackendDialog.RadioTxVolume -> {
            val volumeOptions = listOf(
                "100" to "100%",
                "90" to "90%",
                "80" to "80%",
                "70" to "70%",
                "60" to "60%",
                "50" to "50%",
            )
            PreferenceSelectDialog(
                title = stringResource(R.string.setting_usbradio_tx_volume),
                options = volumeOptions,
                selected = state.radioTxVolume,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { vol -> onIntent(BackendPrefsIntent.SelectRadioTxVolume(vol)) },
            )
        }

        BackendDialog.WlanModel -> {
            val modelOptions = WlanRadioModel.ALL.map { model ->
                model.id to "${model.modelName} (CI-V: ${model.defaultCivHex}h)"
            }
            PreferenceSelectDialog(
                title = stringResource(R.string.setting_wlan_radio_model),
                options = modelOptions,
                selected = state.ic705Model,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSelect = { selectedId -> onIntent(BackendPrefsIntent.SelectWlanModel(selectedId)) },
            )
        }

        is BackendDialog.EditValue -> {
            PreferenceEditDialog(
                title = stringResource(R.string.setting_edit_value),
                initialValue = dialog.initialValue,
                onDismiss = { onIntent(BackendPrefsIntent.DismissDialog) },
                onSave = { newValue -> onIntent(BackendPrefsIntent.SaveEditValue(dialog.key, newValue)) },
            )
        }

        null -> {}
    }
}
