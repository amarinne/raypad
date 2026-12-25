package com.ez.flipperremote

import android.app.Application
import com.ez.flipperremote.catalog.IrdbRepository
import com.ez.flipperremote.flipper.FlipperUsbIrReceiver
import com.ez.flipperremote.flipper.MiRemoteImporter
import com.ez.flipperremote.flipper.OfficialFlipperBridge
import com.ez.flipperremote.ir.PhoneIrTransmitter
import com.ez.flipperremote.ir.external.ExternalIrRouter
import com.ez.flipperremote.nfc.PhoneNfcController
import com.ez.flipperremote.storage.LibraryRepository
import com.ez.flipperremote.ui.theme.AppThemePreferences

class FlipperRemoteApp : Application() {
    val themePreferences: AppThemePreferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AppThemePreferences(this)
    }
    val libraryRepository: LibraryRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LibraryRepository(this)
    }
    val haptics: HapticFeedbackController by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        HapticFeedbackController(this)
    }
    val externalIrRouter: ExternalIrRouter by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ExternalIrRouter(this)
    }
    val irTransmitter: PhoneIrTransmitter by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PhoneIrTransmitter(this, externalIrRouter, haptics)
    }
    val irdbRepository: IrdbRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        IrdbRepository(this)
    }
    val nfcController: PhoneNfcController by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PhoneNfcController(this)
    }
    val officialFlipperBridge: OfficialFlipperBridge by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OfficialFlipperBridge(this)
    }
    val flipperUsbIrReceiver: FlipperUsbIrReceiver by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        FlipperUsbIrReceiver(this)
    }
    val miRemoteImporter: MiRemoteImporter by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MiRemoteImporter(this)
    }
}
