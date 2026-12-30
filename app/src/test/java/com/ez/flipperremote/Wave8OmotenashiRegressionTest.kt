package com.ez.flipperremote

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.hardware.usb.UsbManager
import com.ez.flipperremote.ac.AcProtocolFamily
import com.ez.flipperremote.ac.AcState
import com.ez.flipperremote.flipper.UsbCaptureState
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrOutputBackend
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.PhoneIrTransmitter
import com.ez.flipperremote.ir.external.ExternalIrRouter
import com.ez.flipperremote.ir.external.FlipperBleIrTransmitter
import com.ez.flipperremote.nfc.BroadcastNotificationMode
import com.ez.flipperremote.nfc.NfcBroadcastNotificationSpec
import com.ez.flipperremote.nfc.NfcBroadcastNotifier
import com.ez.flipperremote.nfc.NfcBroadcastService
import com.ez.flipperremote.nfc.NfcCardProfile
import com.ez.flipperremote.nfc.PhoneNfcCapabilities
import com.ez.flipperremote.nfc.PhoneNfcState
import com.ez.flipperremote.recovery.IrScanProtocol
import com.ez.flipperremote.ui.CatalogCoordinator
import com.ez.flipperremote.ui.CoalescingAcTestRunner
import com.ez.flipperremote.ui.DeviceSessionCoordinator
import com.ez.flipperremote.ui.HoldPressCoordinator
import com.ez.flipperremote.ui.MatchRecoveryCoordinator
import com.ez.flipperremote.ui.RecoveryAutoScanDriver
import com.ez.flipperremote.ui.RecoveryUiState
import com.ez.flipperremote.ui.shouldShowNfcDisabledBanner
import com.ez.flipperremote.ui.shouldShowNfcHardwareAbsentBanner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wave 8 Omotenashi UX & anti-naive-mistake regression tests.
 * Each test locks down a confirmed defect across the 5 omotenashi lenses.
 */
class Wave8OmotenashiRegressionTest {

    // Defect 1 (Lens 1): Manual recovery scanner controls stop auto-scan immediately.
    @Test
    fun recoveryAutoScanStopsOnManualCommandStepAddressAndBlast() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ui = MutableStateFlow(
                RecoveryUiState(
                    protocol = IrScanProtocol.NEC,
                    addressInput = "00 00 00 00",
                    currentCommand = 0x05,
                ),
            )
            val sent = Collections.synchronizedList(mutableListOf<IrSignal>())
            val firstTxDone = CompletableDeferred<Unit>()
            val driver = RecoveryAutoScanDriver(
                scope = scope,
                recoveryUi = ui,
                transmitOnce = { sig, _ ->
                    sent.add(sig)
                    firstTxDone.complete(Unit)
                    Result.success(Unit)
                },
                onRefreshSiblings = {},
                onError = {},
                stepDelayMs = 60L,
            )

            // 1a. Slider / direct command selection stops auto-scan and preserves chosen command.
            driver.toggle()
            withTimeout(2_000L) { firstTxDone.await() }
            assertTrue(ui.value.isAutoScanning)
            driver.setCommand(0x2A, blastNow = false)
            assertFalse("Manual command selection must stop auto-scan", ui.value.isAutoScanning)
            assertEquals(0x2A, ui.value.currentCommand)
            val countAfterSet = sent.size
            delay(150L)
            assertEquals("Auto-scan must not advance past manually chosen command", 0x2A, ui.value.currentCommand)
            assertEquals("Auto-scan must not transmit after manual stop", countAfterSet, sent.size)

            // 1b. Prev/Next step stops auto-scan.
            driver.toggle()
            assertTrue(ui.value.isAutoScanning)
            driver.stepCommand(+1, blastNow = false)
            assertFalse("Manual step must stop auto-scan", ui.value.isAutoScanning)
            assertEquals(0x2B, ui.value.currentCommand)

            // 1c. Editing address stops auto-scan so half-typed addresses are never blasted.
            driver.toggle()
            assertTrue(ui.value.isAutoScanning)
            driver.setAddress("04 00 00 00")
            assertFalse("Manual address edit must stop auto-scan", ui.value.isAutoScanning)
            assertEquals("04 00 00 00", ui.value.addressInput)

            // 1d. Manual Blast stops auto-scan.
            driver.toggle()
            assertTrue(ui.value.isAutoScanning)
            driver.blastCurrent()
            assertFalse("Manual blast must stop auto-scan", ui.value.isAutoScanning)
        } finally {
            scope.cancel()
        }
    }

    // Defect 2 (Lens 1 + Lens 3): Releasing an earlier finger never cancels a newer button's hold.
    @Test
    fun overlappingHoldPressReleaseDoesNotCancelNewerButtonHold() = runBlocking {
        val coordinator = HoldPressCoordinator()
        val repeatedSignals = Collections.synchronizedList(mutableListOf<String>())
        val volDownRepeated = CompletableDeferred<Unit>()

        val backend = object : IrOutputBackend {
            override val isExternalAvailable = true
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean) = true
            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> = Result.success(Unit)
            override suspend fun transmitRepeat(burst: IrBurst, fullCodeSignal: IrSignal?): Result<Unit> {
                val name = fullCodeSignal?.name.orEmpty()
                repeatedSignals.add(name)
                if (name == "Vol_dn") volDownRepeated.complete(Unit)
                return Result.success(Unit)
            }
        }
        val tx = PhoneIrTransmitter.createForTesting(externalBackend = backend)
        val volUp = IrSignal.Parsed("Vol_up", "Samsung32", "07 00 00 00", "07 00 00 00")
        val volDown = IrSignal.Parsed("Vol_dn", "Samsung32", "07 00 00 00", "0B 00 00 00")

        val pressA = coordinator.beginPress()
        tx.startContinuous(this, volUp)

        // Finger 2 presses Vol_dn before Finger 1 lifts from Vol_up.
        val pressB = coordinator.beginPress()
        val holdB = tx.startContinuous(this, volDown)

        // Finger 1 releases: must NOT stop Vol_dn's hold.
        val stoppedByA = coordinator.endPress(pressA)
        assertFalse(stoppedByA)
        if (stoppedByA) tx.stopContinuous()

        // Vol_dn must keep repeating while Finger 2 stays held.
        withTimeout(3_000L) { volDownRepeated.await() }
        assertTrue("Vol_dn should have repeated after Vol_up released", "Vol_dn" in repeatedSignals)

        // Finger 2 releases: stops Vol_dn once and subsequent duplicate release is a no-op.
        assertTrue(coordinator.endPress(pressB))
        tx.stopContinuous()
        assertFalse(coordinator.endPress(pressB))
        holdB.join()

        // ABA sequence: A down -> B down -> B up (active resets to 0) -> C down -> A up.
        // Monotonic IDs guarantee C never reuses A's ID, so A lifting cannot cancel C's hold.
        val aba = HoldPressCoordinator()
        val a = aba.beginPress()
        val b = aba.beginPress()
        assertTrue(aba.endPress(b))
        val c = aba.beginPress()
        assertNotEquals("New press must not reuse an earlier press ID after release", a, c)
        assertFalse("Stale release of A must not cancel newer press C", aba.endPress(a))
        assertTrue("Releasing C cancels C's active hold", aba.endPress(c))
    }

    // Defect 3 (Lens 3): Duplicate widget NFC toggles while in flight coalesce instead of bouncing Start -> Stop.
    @Test
    fun widgetNfcToggleDeduplicatesInFlightDoubleTapWhileAllowingStopAndOtherCards() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val queue = NfcBroadcastService.SerializedActionQueue(scope)
            val events = Collections.synchronizedList(mutableListOf<String>())
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val drained = CompletableDeferred<Unit>()

            val firstAccepted = queue.enqueue(
                dedupeKey = "${NfcBroadcastService.ACTION_DEDUPE_WIDGET_PREFIX}nfc/office.nfc",
                runAction = {
                    events.add("cardA:1")
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                },
                onQueueDrained = {},
            )
            assertTrue(firstAccepted)
            withTimeout(2_000L) { firstStarted.await() }

            // Second rapid tap on the same card while first toggle is still mounting must be dropped.
            val duplicateAccepted = queue.enqueue(
                dedupeKey = "${NfcBroadcastService.ACTION_DEDUPE_WIDGET_PREFIX}nfc/office.nfc",
                runAction = { events.add("cardA:duplicate") },
                onQueueDrained = {},
            )
            assertFalse("Duplicate same-card widget toggle while in flight must be ignored", duplicateAccepted)

            // A different card or an explicit Stop action must still be accepted.
            val otherCardAccepted = queue.enqueue(
                dedupeKey = "${NfcBroadcastService.ACTION_DEDUPE_WIDGET_PREFIX}nfc/home.nfc",
                runAction = { events.add("cardB:1") },
                onQueueDrained = {},
            )
            assertTrue(otherCardAccepted)

            val stopAccepted = queue.enqueue(
                dedupeKey = NfcBroadcastService.ACTION_DEDUPE_STOP,
                runAction = { events.add("stop:1") },
                onQueueDrained = { drained.complete(Unit) },
            )
            assertTrue(stopAccepted)

            val dupStopAccepted = queue.enqueue(
                dedupeKey = NfcBroadcastService.ACTION_DEDUPE_STOP,
                runAction = { events.add("stop:duplicate") },
                onQueueDrained = {},
            )
            assertFalse("Duplicate Stop while Stop is already queued must be ignored", dupStopAccepted)

            releaseFirst.complete(Unit)
            withTimeout(2_000L) { drained.await() }
            assertEquals(listOf("cardA:1", "cardB:1", "stop:1"), events.toList())

            // After completion, toggling the same card again is accepted normally.
            val secondDrained = CompletableDeferred<Unit>()
            val reaccepted = queue.enqueue(
                dedupeKey = "${NfcBroadcastService.ACTION_DEDUPE_WIDGET_PREFIX}nfc/office.nfc",
                runAction = { events.add("cardA:2") },
                onQueueDrained = { secondDrained.complete(Unit) },
            )
            assertTrue(reaccepted)
            withTimeout(2_000L) { secondDrained.await() }
            assertEquals(listOf("cardA:1", "cardB:1", "stop:1", "cardA:2"), events.toList())
        } finally {
            scope.cancel()
        }
    }

    // Defect 4a (Lens 1 + Lens 4): Catalog AC preview coalesces burst temp taps and skips invalidated/backgrounded transmits.
    @Test
    fun catalogAcTestRunnerCoalescesRapidTapsAndSkipsInvalidatedQueue() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val transmittedTemps = Collections.synchronizedList(mutableListOf<Int>())
            val allDone = CompletableDeferred<Unit>()
            var txCount = 0

            val runner = CoalescingAcTestRunner(
                scope = scope,
                isTargetCurrent = { it == "ac:daikin" },
                transmit = {
                    val idx = ++txCount
                    if (idx == 1) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    Result.success(Unit)
                },
                onSuccess = { _, _, state, isLatest ->
                    transmittedTemps.add(state.tempC)
                    if (isLatest && state.tempC == 29) allDone.complete(Unit)
                },
                onFailure = { _, _, _ -> },
            )

            runner.submit(AcProtocolFamily.DAIKIN, AcState(power = true, tempC = 25), "ac:daikin")
            withTimeout(2_000L) { firstStarted.await() }

            // Rapidly step 26 -> 27 -> 28 -> 29 while 25 is transmitting.
            for (temp in 26..29) {
                runner.submit(AcProtocolFamily.DAIKIN, AcState(power = true, tempC = temp), "ac:daikin")
            }
            releaseFirst.complete(Unit)
            withTimeout(2_000L) { allDone.await() }
            assertEquals("Only in-flight 25 and final 29 should transmit", listOf(25, 29), transmittedTemps.toList())

            // Invalidation (close / background) prevents queued requests from ever transmitting.
            val gate2Started = CompletableDeferred<Unit>()
            val releaseGate2 = CompletableDeferred<Unit>()
            val blockedTx = AtomicInteger(0)
            val runner2 = CoalescingAcTestRunner(
                scope = scope,
                isTargetCurrent = { true },
                transmit = {
                    if (blockedTx.incrementAndGet() == 1) {
                        gate2Started.complete(Unit)
                        releaseGate2.await()
                    }
                    Result.success(Unit)
                },
                onSuccess = { _, _, _, _ -> },
                onFailure = { _, _, _ -> },
            )
            runner2.submit(AcProtocolFamily.DAIKIN, AcState(power = true, tempC = 24), "ac:daikin")
            withTimeout(2_000L) { gate2Started.await() }
            val queued = runner2.submit(AcProtocolFamily.DAIKIN, AcState(power = true, tempC = 23), "ac:daikin")
            runner2.invalidate()
            releaseGate2.complete(Unit)
            queued.join()
            assertEquals("Invalidated queued AC test must not transmit", 1, blockedTx.get())
        } finally {
            scope.cancel()
        }
    }

    // Defect 4b (Lens 2): Auto-blast suppressed on background; USB capture stops on onStop only when Listening.
    @Test
    fun backgroundSuppressesPendingAutoBlastAndStopsLiveUsbCaptureOnlyWhenListening() {
        assertTrue(
            CatalogCoordinator.shouldRunCatalogAutoBlast(
                autoBlastRequested = true,
                capturedBlastGen = 3L,
                currentBlastGen = 3L,
                capturedPreviewSeq = 7L,
                currentPreviewSeq = 7L,
                currentPreviewKey = "0:TVs/Samsung.ir",
                entryKey = "0:TVs/Samsung.ir",
            ),
        )
        assertFalse(
            "Backgrounding increments blastGen and must suppress pending auto-blast",
            CatalogCoordinator.shouldRunCatalogAutoBlast(
                autoBlastRequested = true,
                capturedBlastGen = 3L,
                currentBlastGen = 4L,
                capturedPreviewSeq = 7L,
                currentPreviewSeq = 7L,
                currentPreviewKey = "0:TVs/Samsung.ir",
                entryKey = "0:TVs/Samsung.ir",
            ),
        )

        assertTrue(MatchRecoveryCoordinator.shouldStopUsbCaptureOnStop(UsbCaptureState.Listening("Flipper Zero")))
        assertFalse(
            "USB permission dialog must not be cancelled during onStop",
            MatchRecoveryCoordinator.shouldStopUsbCaptureOnStop(UsbCaptureState.RequestingPermission),
        )
        assertFalse(MatchRecoveryCoordinator.shouldStopUsbCaptureOnStop(UsbCaptureState.Idle))
        assertFalse(MatchRecoveryCoordinator.shouldStopUsbCaptureOnStop(UsbCaptureState.Error("disconnected")))
    }

    // Defect 5 (Lens 1 + Lens 5): External URI imports never consume pending Sub-GHz slot import, and leaving Fob clears it.
    @Test
    fun externalImportIsIsolatedFromSubGhzSlotImportAndFobLeaveClearsPendingSlot() {
        val vmSrc = File("src/main/java/com/ez/flipperremote/ui/MainViewModel.kt").readText()
        val importExtBody = vmSrc.substringAfter("fun importExternalUri(uri: Uri)").substringBefore("fun importUriForSubGhzSlot(")
        assertFalse(
            "importExternalUri must never consume pendingSubGhzSlotImport",
            importExtBody.contains("consumePendingSubGhzSlotImport"),
        )
        val slotImportBody = vmSrc.substringAfter("fun importUriForSubGhzSlot(uri: Uri)").substringBefore("private fun importUriInternal(")
        assertTrue(
            "importUriForSubGhzSlot must consume pendingSubGhzSlotImport",
            slotImportBody.contains("consumePendingSubGhzSlotImport"),
        )
        val stopHwBody = vmSrc.substringAfter("private fun stopHardwareForRoute(route: AppRoute)").substringBefore("private fun pushRouteInternal(")
        assertTrue(
            "Leaving AppRoute.Fob must clear pendingSubGhzSlotImport",
            stopHwBody.contains("is AppRoute.Fob -> devices.clearPendingSubGhzSlotImport()"),
        )
        val scaffoldSrc = File("src/main/java/com/ez/flipperremote/ui/AppScaffold.kt").readText()
        assertTrue(
            "Fob slot picker must invoke importUriForSubGhzSlot",
            scaffoldSrc.contains("viewModel.importUriForSubGhzSlot(uri)"),
        )
    }

    // Defect 6 (Lens 4): Unloaded cold-start PhoneNfcCapabilities never flashes absent/off banners and resolves root after load.
    @Test
    fun coldStartUnloadedNfcCapabilitiesSuppressesFalseBannersAndResolvesRootWhenLoaded() {
        val unloaded = PhoneNfcCapabilities(isLoaded = false)
        assertFalse(shouldShowNfcHardwareAbsentBanner(unloaded, busy = false))
        assertFalse(shouldShowNfcDisabledBanner(unloaded, busy = false))

        val noHardware = PhoneNfcCapabilities(hasNfcHardware = false, isNfcEnabled = false, isLoaded = true)
        assertTrue(shouldShowNfcHardwareAbsentBanner(noHardware, busy = false))
        assertFalse(shouldShowNfcDisabledBanner(noHardware, busy = false))

        val disabled = PhoneNfcCapabilities(hasNfcHardware = true, isNfcEnabled = false, isLoaded = true)
        assertFalse(shouldShowNfcHardwareAbsentBanner(disabled, busy = false))
        assertTrue(shouldShowNfcDisabledBanner(disabled, busy = false))
        assertFalse(shouldShowNfcDisabledBanner(disabled, busy = true))

        val loadedRoot = PhoneNfcCapabilities(
            hasNfcHardware = true,
            isNfcEnabled = true,
            hasHceSupport = true,
            hasSuBinary = true,
            isLoaded = true,
        )
        assertEquals(
            DeviceSessionCoordinator.QuickNfcAction.START_ROOT_UID,
            DeviceSessionCoordinator.resolveQuickNfcAction(
                nfcState = PhoneNfcState.Idle(),
                capabilities = loadedRoot,
                activeRootOverrideCardId = null,
                hasOfficialSu = false,
                itemId = "nfc/office.nfc",
            ),
        )
        val activeCard = NfcCardProfile(id = "nfc/office.nfc", title = "Office", deviceType = "Mifare", uidHex = "01 02 03 04")
        assertEquals(
            DeviceSessionCoordinator.QuickNfcAction.STOP,
            DeviceSessionCoordinator.resolveQuickNfcAction(
                nfcState = PhoneNfcState.EmulatingRootUid(activeCard, keepIsoDepSak = false, targetConfigPath = "/vendor/etc/libnfc-nxp.conf"),
                capabilities = loadedRoot,
                activeRootOverrideCardId = null,
                hasOfficialSu = false,
                itemId = "nfc/office.nfc",
            ),
        )
    }

    // Defect 7a (Lens 2): NfcBroadcastNotifier skips redundant idle cancel() and unchanged active notify() IPC.
    @Test
    fun nfcBroadcastNotifierSkipsRedundantIdleCancelAndUnchangedActiveRepost() {
        val activeSpec = NfcBroadcastNotificationSpec(
            mode = BroadcastNotificationMode.HCE,
            title = "Broadcasting · Office",
            text = "Hold to reader",
            cardId = "nfc/office.nfc",
            accentColorArgb = NfcBroadcastNotifier.ACCENT_HCE_ARGB,
        )
        // First idle sync sweeps any stale pre-crash notification.
        assertEquals(
            NfcBroadcastNotifier.SyncDispatchAction.CANCEL_ONLY,
            NfcBroadcastNotifier.decideSyncAction(
                spec = null,
                prevActiveSpec = null,
                lastPostedSpec = null,
                isServiceRunning = false,
                serviceStartRequested = false,
                stopRequested = false,
                hasPostedNotification = false,
                idleClearedOnce = false,
                notificationsAllowed = true,
            ),
        )
        // Subsequent idle onResume() syncs perform zero Binder IPC.
        assertEquals(
            NfcBroadcastNotifier.SyncDispatchAction.SKIP,
            NfcBroadcastNotifier.decideSyncAction(
                spec = null,
                prevActiveSpec = null,
                lastPostedSpec = null,
                isServiceRunning = false,
                serviceStartRequested = false,
                stopRequested = false,
                hasPostedNotification = false,
                idleClearedOnce = true,
                notificationsAllowed = true,
            ),
        )
        // Unchanged active spec while FGS is running skips duplicate notify().
        assertEquals(
            NfcBroadcastNotifier.SyncDispatchAction.SKIP,
            NfcBroadcastNotifier.decideSyncAction(
                spec = activeSpec,
                prevActiveSpec = activeSpec,
                lastPostedSpec = activeSpec,
                isServiceRunning = true,
                serviceStartRequested = true,
                stopRequested = false,
                hasPostedNotification = true,
                idleClearedOnce = false,
                notificationsAllowed = true,
            ),
        )
        // Changed active spec (e.g. tap count updated) posts immediately.
        val tappedSpec = activeSpec.copy(text = "Hold to reader · 1 tap")
        assertEquals(
            NfcBroadcastNotifier.SyncDispatchAction.POST_DIRECT,
            NfcBroadcastNotifier.decideSyncAction(
                spec = tappedSpec,
                prevActiveSpec = activeSpec,
                lastPostedSpec = activeSpec,
                isServiceRunning = true,
                serviceStartRequested = true,
                stopRequested = false,
                hasPostedNotification = true,
                idleClearedOnce = false,
                notificationsAllowed = true,
            ),
        )
        // Once notification permission becomes granted after starting without it, sync posts immediately.
        assertEquals(
            NfcBroadcastNotifier.SyncDispatchAction.POST_DIRECT,
            NfcBroadcastNotifier.decideSyncAction(
                spec = activeSpec,
                prevActiveSpec = activeSpec,
                lastPostedSpec = null,
                isServiceRunning = true,
                serviceStartRequested = true,
                stopRequested = false,
                hasPostedNotification = false,
                idleClearedOnce = false,
                notificationsAllowed = true,
            ),
        )
    }

    // Defect 7b (Lens 2 + Lens 5): ExternalIrRouter strictly filters broadcasts and ignores unrelated Bluetooth devices.
    @Test
    fun externalIrRouterBroadcastFilterRejectsUnknownActionsAndUnrelatedBluetoothDevices() {
        val permAction = "com.ez.raypad.ACTION_USB_IR_PERMISSION"
        assertEquals(
            ExternalIrRouter.BroadcastReaction.IGNORE,
            ExternalIrRouter.classifyBroadcastIntent("android.intent.action.BATTERY_CHANGED", permAction),
        )
        assertEquals(
            ExternalIrRouter.BroadcastReaction.IGNORE,
            ExternalIrRouter.classifyBroadcastIntent(null, permAction),
        )
        assertEquals(
            ExternalIrRouter.BroadcastReaction.REFRESH,
            ExternalIrRouter.classifyBroadcastIntent(UsbManager.ACTION_USB_DEVICE_ATTACHED, permAction),
        )
        assertEquals(
            ExternalIrRouter.BroadcastReaction.REFRESH,
            ExternalIrRouter.classifyBroadcastIntent(permAction, permAction),
        )
        assertEquals(
            ExternalIrRouter.BroadcastReaction.RELEASE_BLE_AND_REFRESH,
            ExternalIrRouter.classifyBroadcastIntent(
                action = BluetoothAdapter.ACTION_STATE_CHANGED,
                expectedUsbPermissionAction = permAction,
                bluetoothState = BluetoothAdapter.STATE_TURNING_OFF,
            ),
        )
        assertEquals(
            ExternalIrRouter.BroadcastReaction.IGNORE,
            ExternalIrRouter.classifyBroadcastIntent(
                action = BluetoothAdapter.ACTION_STATE_CHANGED,
                expectedUsbPermissionAction = permAction,
                bluetoothState = BluetoothAdapter.STATE_TURNING_ON,
            ),
        )
        assertEquals(
            ExternalIrRouter.BroadcastReaction.IGNORE,
            ExternalIrRouter.classifyBroadcastIntent(
                action = BluetoothDevice.ACTION_ACL_CONNECTED,
                expectedUsbPermissionAction = permAction,
                bluetoothDeviceName = "Xiaomi Watch S4",
                bluetoothDeviceAddress = "AA:BB:CC:DD:EE:01",
                trackedFlipperAddress = "11:22:33:44:55:66",
                hasBluetoothPermission = true,
            ),
        )
        assertEquals(
            ExternalIrRouter.BroadcastReaction.REFRESH,
            ExternalIrRouter.classifyBroadcastIntent(
                action = BluetoothDevice.ACTION_ACL_CONNECTED,
                expectedUsbPermissionAction = permAction,
                bluetoothDeviceName = "Flipper Ray",
                bluetoothDeviceAddress = "AA:BB:CC:DD:EE:02",
                trackedFlipperAddress = null,
                hasBluetoothPermission = true,
            ),
        )
        assertEquals(
            ExternalIrRouter.BroadcastReaction.REFRESH,
            ExternalIrRouter.classifyBroadcastIntent(
                action = BluetoothDevice.ACTION_ACL_DISCONNECTED,
                expectedUsbPermissionAction = permAction,
                bluetoothDeviceName = "CustomRenamedDevice",
                bluetoothDeviceAddress = "11:22:33:44:55:66",
                trackedFlipperAddress = "11:22:33:44:55:66",
                hasBluetoothPermission = true,
            ),
        )
        assertEquals(
            ExternalIrRouter.BroadcastReaction.REFRESH,
            ExternalIrRouter.classifyBroadcastIntent(
                action = BluetoothDevice.ACTION_BOND_STATE_CHANGED,
                expectedUsbPermissionAction = permAction,
                bluetoothDeviceName = null,
                bluetoothDeviceAddress = "AA:BB:CC:DD:EE:03",
                trackedFlipperAddress = null,
                hasBluetoothPermission = true,
            ),
        )
    }

    // Defect 8 (Lens 4): Monotonic deadlines handle nanoTime wraparound; stale BLE release epoch never closes active session.
    @Test
    fun monotonicDeadlinesHandleWraparoundAndStaleBleReleaseIsIgnored() {
        val nearWrap = Long.MAX_VALUE - 50_000_000L // 50 ms before Long.MAX_VALUE
        val deadline = monotonicDeadlineNs(timeoutMs = 200L, nowNs = nearWrap)
        assertEquals(200L, remainingMonotonicMs(deadline, nowNs = nearWrap))
        assertEquals(100L, remainingMonotonicMs(deadline, nowNs = nearWrap + 100_000_000L))
        assertEquals(0L, remainingMonotonicMs(deadline, nowNs = nearWrap + 200_000_000L))
        assertEquals(0L, remainingMonotonicMs(deadline, nowNs = nearWrap + 250_000_000L))

        assertTrue(FlipperBleIrTransmitter.shouldReleaseSessionForEpoch(scheduledEpoch = 4L, currentEpoch = 4L))
        assertFalse(
            "A newer transmit advances sessionEpoch and must block stale background/idle close",
            FlipperBleIrTransmitter.shouldReleaseSessionForEpoch(scheduledEpoch = 4L, currentEpoch = 5L),
        )
    }
}
