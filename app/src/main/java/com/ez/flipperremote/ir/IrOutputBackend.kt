package com.ez.flipperremote.ir

/**
 * Pure offline plug-in seam for optional external IR transmitters (USB-C, BLE, local LAN hub,
 * or passive audio-jack IR LED). Implementations live outside the offline core package so
 * [PhoneIrTransmitter] stays independent of network, USB, and Bluetooth stacks.
 */
interface IrOutputBackend {
    /** True when at least one external transport is ready to transmit in the current mode. */
    val isExternalAvailable: Boolean

    /**
     * Returns true when this backend should handle transmission instead of built-in
     * [android.hardware.ConsumerIrManager] (for example, when the phone lacks built-in IR
     * or the user explicitly selected an external output mode).
     */
    fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean

    /**
     * Suspends until the backend finishes its initial transport probe (or a short timeout),
     * so cold-process transmissions never evaluate a stale placeholder status.
     */
    suspend fun awaitReady() {}

    /** Sends an encoded IR burst (and optional original parsed signal) over the active external transport. */
    suspend fun transmit(burst: IrBurst, signal: IrSignal? = null): Result<Unit>

    /**
     * Sends the next burst of a held key. [fullCodeSignal] is set when [burst] is the same complete code as the first
     * press, so a transport that keeps that code loaded can send it again without another upload.
     */
    suspend fun transmitRepeat(burst: IrBurst, fullCodeSignal: IrSignal?): Result<Unit> = transmit(burst, null)
}
