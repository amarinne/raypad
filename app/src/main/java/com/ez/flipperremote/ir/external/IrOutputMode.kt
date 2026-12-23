package com.ez.flipperremote.ir.external

import androidx.compose.runtime.Immutable

enum class IrOutputMode(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    BUILT_IN("built_in", "Phone IR"),
    FLIPPER_BLE("flipper_ble", "Flipper Bluetooth"),
    FLIPPER_USB("flipper_usb", "Flipper USB"),
    USB_DONGLE("usb_dongle", "USB-C IR"),
    WIFI_HUB("wifi_hub", "Wi-Fi Hub"),
    AUDIO_JACK("audio_jack", "Audio IR"),
    ;

    companion object {
        fun fromId(id: String?): IrOutputMode = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class WifiHubType(val id: String, val label: String) {
    BROADLINK("broadlink", "BroadLink"),
    TASMOTA("tasmota", "Tasmota"),
    ESPHOME("esphome", "ESPHome"),
    ;

    companion object {
        fun fromId(id: String?): WifiHubType = entries.firstOrNull { it.id == id } ?: BROADLINK
    }
}

@Immutable
data class WifiHubConfig(
    val type: WifiHubType = WifiHubType.BROADLINK,
    val host: String = "",
    val macHex: String = "",
    val deviceTypeHex: String = "",
) {
    val isConfigured: Boolean get() = host.isNotBlank()
}

@Immutable
data class IrTransportStatus(
    val selectedMode: IrOutputMode = IrOutputMode.AUTO,
    val resolvedMode: IrOutputMode? = null,
    val builtInAvailable: Boolean = false,
    val flipperBleName: String? = null,
    val flipperBleAddress: String? = null,
    val flipperBleConnected: Boolean = false,
    val flipperBleHasPermission: Boolean = true,
    val bluetoothEnabled: Boolean = false,
    val flipperUsbName: String? = null,
    val flipperUsbHasPermission: Boolean = false,
    val usbDongleName: String? = null,
    val usbDongleKind: String? = null,
    val usbDongleHasPermission: Boolean = false,
    val wifiHub: WifiHubConfig = WifiHubConfig(),
    val wiredAudioReady: Boolean = false,
    val isLoaded: Boolean = true,
) {
    /**
     * True when a transport is ready, or while the initial async probe is still in flight
     * (`!isLoaded`) so cold-start screens do not flash a false "No IR output" state.
     */
    val hasAnyReady: Boolean get() = resolvedMode != null || !isLoaded

    val activeSummary: String
        get() {
            if (!isLoaded) return "Checking"
            return when (selectedMode) {
            IrOutputMode.AUTO -> when (resolvedMode) {
                IrOutputMode.BUILT_IN -> "Auto · Phone IR"
                IrOutputMode.FLIPPER_BLE -> "Auto · ${flipperBleName ?: "Flipper Bluetooth"}"
                IrOutputMode.FLIPPER_USB -> "Auto · ${flipperUsbName ?: "Flipper USB"}"
                IrOutputMode.USB_DONGLE -> "Auto · ${usbDongleName ?: "USB-C IR"}"
                IrOutputMode.WIFI_HUB -> "Auto · ${wifiHub.type.label} (${wifiHub.host})"
                IrOutputMode.AUDIO_JACK -> "Auto · Audio IR"
                IrOutputMode.AUTO, null -> "Auto · No IR output"
            }

            IrOutputMode.BUILT_IN -> if (builtInAvailable) "Phone IR" else "Phone IR unavailable"
            IrOutputMode.FLIPPER_BLE -> flipperBleName ?: when {
                !flipperBleHasPermission -> "Bluetooth permission needed"
                !bluetoothEnabled -> "Turn on Bluetooth"
                else -> "Pair Flipper in Bluetooth"
            }
            IrOutputMode.FLIPPER_USB -> flipperUsbName ?: "Flipper USB not connected"
            IrOutputMode.USB_DONGLE -> usbDongleName ?: "USB-C IR not connected"
            IrOutputMode.WIFI_HUB -> if (wifiHub.isConfigured) "${wifiHub.type.label} · ${wifiHub.host}" else "Enter hub IP"
            IrOutputMode.AUDIO_JACK -> if (wiredAudioReady) "Audio IR · Wired output" else "Audio IR · Plug in dongle"
            }
        }

    fun isModeDetected(mode: IrOutputMode): Boolean = when (mode) {
        IrOutputMode.AUTO -> resolvedMode != null
        IrOutputMode.BUILT_IN -> builtInAvailable
        IrOutputMode.FLIPPER_BLE -> flipperBleAddress != null
        IrOutputMode.FLIPPER_USB -> flipperUsbName != null
        IrOutputMode.USB_DONGLE -> usbDongleName != null
        IrOutputMode.WIFI_HUB -> wifiHub.isConfigured
        IrOutputMode.AUDIO_JACK -> wiredAudioReady
    }
}
