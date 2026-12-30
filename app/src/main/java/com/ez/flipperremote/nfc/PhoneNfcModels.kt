package com.ez.flipperremote.nfc

import androidx.compose.runtime.Immutable

@Immutable
data class NfcCardProfile(
    val id: String,
    val title: String,
    val deviceType: String,
    val uidHex: String,
    val atqaHex: String? = null,
    val sakHex: String? = null,
    val ndefHex: String? = null,
    val hasEmbeddedNdef: Boolean = false,
    val needsStaticUidWarning: Boolean = false,
    val customAids: List<String> = emptyList(),
)

@Immutable
data class RfidKeyProfile(
    val id: String,
    val title: String,
    val keyType: String,
    val dataHex: String,
    val compactHex: String,
    val decimalReference: String? = null,
)

@Immutable
data class PersistedOverrideCard(
    val id: String,
    val title: String,
    val keepIsoDepSak: Boolean = false,
    val targetConfigPath: String = "",
)

@Immutable
data class PhoneNfcCapabilities(
    val hasNfcHardware: Boolean = false,
    val isNfcEnabled: Boolean = false,
    val hasHceSupport: Boolean = false,
    val hasSuBinary: Boolean = false,
    val rootOverrideActive: Boolean = false,
    val offHostWalletBlockingHce: String? = null,
    val isLoaded: Boolean = true,
)

@Immutable
sealed interface PhoneNfcState {
    data class Idle(
        val capabilities: PhoneNfcCapabilities = PhoneNfcCapabilities(),
        val statusMessage: String? = null,
    ) : PhoneNfcState

    data class EmulatingHce(
        val card: NfcCardProfile,
        val tapCount: Int = 0,
        val lastApduHex: String? = null,
    ) : PhoneNfcState

    data class EmulatingRootUid(
        val card: NfcCardProfile,
        val keepIsoDepSak: Boolean,
        val targetConfigPath: String,
    ) : PhoneNfcState

    data class Error(
        val message: String,
    ) : PhoneNfcState
}
