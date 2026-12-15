package com.ez.flipperremote.nfc

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "FlipperHostApdu"
private const val BYTE_MASK = 0xFF
private const val INS_SELECT = 0xA4
private const val P1_SELECT_BY_NAME = 0x04

internal object PhoneNfcRuntimeBridge {
    @Volatile
    var activeProcessor: Type4NdefApduProcessor? = null

    @Volatile
    var onApduProcessed: ((apduHex: String, isNewSessionTap: Boolean) -> Unit)? = null

    private val sessionTapRecorded = AtomicBoolean(false)

    fun resetSessionTap() {
        sessionTapRecorded.set(false)
    }

    fun dispatchCommandApdu(commandApdu: ByteArray?): ByteArray {
        val processor = activeProcessor ?: return Type4NdefApduProcessor.SW_FILE_NOT_FOUND
        if (commandApdu == null || commandApdu.isEmpty()) {
            return Type4NdefApduProcessor.SW_WRONG_LENGTH
        }
        val cmdHex = FlipperNfcCardParser.bytesToCompactHex(commandApdu)
        val response = processor.processCommandApdu(commandApdu)
        runCatching { Log.d(TAG, "APDU RX=$cmdHex TX=${FlipperNfcCardParser.bytesToCompactHex(response)}") }
        val isNewSessionTap = isSuccessfulAidSelect(commandApdu, response) &&
            sessionTapRecorded.compareAndSet(false, true)
        onApduProcessed?.invoke(cmdHex, isNewSessionTap)
        return response
    }

    fun handleDeactivated() {
        sessionTapRecorded.set(false)
        activeProcessor?.resetSession()
    }

    internal fun isSuccessfulAidSelect(commandApdu: ByteArray, response: ByteArray): Boolean {
        if (commandApdu.size < 4 || response.size < 2) return false
        val ins = commandApdu[1].toInt() and BYTE_MASK
        val p1 = commandApdu[2].toInt() and BYTE_MASK
        val sw1 = response[response.size - 2].toInt() and BYTE_MASK
        val sw2 = response[response.size - 1].toInt() and BYTE_MASK
        return ins == INS_SELECT && p1 == P1_SELECT_BY_NAME && sw1 == 0x90 && sw2 == 0x00
    }
}

class FlipperHostApduService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray =
        PhoneNfcRuntimeBridge.dispatchCommandApdu(commandApdu)

    override fun onDeactivated(reason: Int) {
        runCatching { Log.d(TAG, "Deactivated reason=$reason") }
        PhoneNfcRuntimeBridge.handleDeactivated()
    }
}
