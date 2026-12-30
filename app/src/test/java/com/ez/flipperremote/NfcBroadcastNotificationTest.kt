package com.ez.flipperremote

import com.ez.flipperremote.nfc.BroadcastNotificationCoordinator
import com.ez.flipperremote.nfc.BroadcastNotificationMode
import com.ez.flipperremote.nfc.NfcBroadcastNotificationSpec
import com.ez.flipperremote.nfc.NfcBroadcastNotifier
import com.ez.flipperremote.nfc.NfcCardProfile
import com.ez.flipperremote.nfc.PersistedOverrideCard
import com.ez.flipperremote.nfc.PhoneNfcState
import com.ez.flipperremote.nfc.RootNfcUidController
import com.ez.flipperremote.nfc.resolveBroadcastNotificationSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class NfcBroadcastNotificationTest {

    private val sampleCard = NfcCardProfile(
        id = "nfc/Office_Badge.nfc",
        title = "Office Badge",
        deviceType = "Mifare Classic",
        uidHex = "DE AD BE EF",
    )

    @Test
    fun idleWithoutRootOverrideReturnsNull() {
        val spec = resolveBroadcastNotificationSpec(
            nfcState = PhoneNfcState.Idle(),
            rootOverrideActive = false,
        )
        assertNull(spec)
    }

    @Test
    fun errorWithoutRootOverrideReturnsNull() {
        val spec = resolveBroadcastNotificationSpec(
            nfcState = PhoneNfcState.Error("NFC disabled"),
            rootOverrideActive = false,
        )
        assertNull(spec)
    }

    @Test
    fun rootUidBroadcastShowsCardTitleAndQuickControls() {
        val spec = resolveBroadcastNotificationSpec(
            nfcState = PhoneNfcState.EmulatingRootUid(
                card = sampleCard,
                keepIsoDepSak = false,
                targetConfigPath = "/vendor/etc/libnfc-nxp.conf",
            ),
            rootOverrideActive = true,
        )
        assertNotNull(spec)
        assertEquals(BroadcastNotificationMode.ROOT_UID, spec!!.mode)
        assertEquals("Broadcasting · Office Badge", spec.title)
        assertEquals("Hold to reader", spec.text)
        assertEquals(sampleCard.id, spec.cardId)
        assertEquals(NfcBroadcastNotifier.ACCENT_ROOT_ARGB, spec.accentColorArgb)
        assertFalse(spec.stopping)
        assertTrue(spec.showQuickControls)
    }

    @Test
    fun rootUidStoppingShowsProgressStateAndHidesControls() {
        val spec = resolveBroadcastNotificationSpec(
            nfcState = PhoneNfcState.EmulatingRootUid(
                card = sampleCard,
                keepIsoDepSak = false,
                targetConfigPath = "/vendor/etc/libnfc-nxp.conf",
            ),
            rootOverrideActive = true,
            stopping = true,
        )
        assertNotNull(spec)
        assertEquals("Stopping · Office Badge", spec!!.title)
        assertEquals("Restoring stock NFC", spec.text)
        assertTrue(spec.stopping)
        assertFalse(spec.showQuickControls)
    }

    @Test
    fun hceBroadcastFormatsTapCountsAndUsesTealAccent() {
        val zeroTaps = resolveBroadcastNotificationSpec(
            nfcState = PhoneNfcState.EmulatingHce(card = sampleCard, tapCount = 0),
            rootOverrideActive = false,
        )!!
        assertEquals(BroadcastNotificationMode.HCE, zeroTaps.mode)
        assertEquals("Broadcasting · Office Badge", zeroTaps.title)
        assertEquals("Hold to reader", zeroTaps.text)
        assertEquals(NfcBroadcastNotifier.ACCENT_HCE_ARGB, zeroTaps.accentColorArgb)
        assertTrue(zeroTaps.showQuickControls)

        val oneTap = resolveBroadcastNotificationSpec(
            nfcState = PhoneNfcState.EmulatingHce(card = sampleCard, tapCount = 1),
            rootOverrideActive = false,
        )!!
        assertEquals("Hold to reader · 1 tap", oneTap.text)

        val multiTaps = resolveBroadcastNotificationSpec(
            nfcState = PhoneNfcState.EmulatingHce(card = sampleCard, tapCount = 3),
            rootOverrideActive = false,
        )!!
        assertEquals("Hold to reader · 3 taps", multiTaps.text)
    }

    @Test
    fun orphanRootOverrideUsesPersistedCardAndFallsBackCleanly() {
        val withCard = resolveBroadcastNotificationSpec(
            nfcState = PhoneNfcState.Idle(),
            rootOverrideActive = true,
            persistedCard = PersistedOverrideCard(id = sampleCard.id, title = sampleCard.title),
        )!!
        assertEquals(BroadcastNotificationMode.ORPHAN_ROOT, withCard.mode)
        assertEquals("Broadcasting · Office Badge", withCard.title)
        assertEquals("Hold to reader", withCard.text)
        assertEquals(sampleCard.id, withCard.cardId)
        assertTrue(withCard.showQuickControls)

        val withoutCard = resolveBroadcastNotificationSpec(
            nfcState = PhoneNfcState.Idle(),
            rootOverrideActive = true,
            persistedCard = null,
        )!!
        assertEquals("Broadcasting", withoutCard.title)
        assertEquals("Hold to reader", withoutCard.text)
        assertNull(withoutCard.cardId)

        val stopError = resolveBroadcastNotificationSpec(
            nfcState = PhoneNfcState.Error("Could not stop broadcast"),
            rootOverrideActive = true,
            persistedCard = PersistedOverrideCard(id = sampleCard.id, title = sampleCard.title),
        )!!
        assertEquals("Broadcasting · Office Badge", stopError.title)
        assertEquals("Could not stop broadcast", stopError.text)
        assertTrue(stopError.showQuickControls)
    }

    @Test
    fun persistedOverrideCardRoundTripsAndSanitizesNewlines() {
        val card = PersistedOverrideCard(id = "nfc/Office_Badge.nfc", title = "Office\nBadge")
        val encoded = RootNfcUidController.encodeActiveOverrideCard(card)
        val decoded = RootNfcUidController.decodeActiveOverrideCard(encoded)
        assertEquals(PersistedOverrideCard("nfc/Office_Badge.nfc", "Office Badge"), decoded)
        assertNull(RootNfcUidController.decodeActiveOverrideCard("  \n  "))
    }

    @Test
    fun fastStopThenStartAlwaysRequestsForegroundServiceStart() {
        assertTrue(NfcBroadcastNotifier.shouldStartForegroundService(isServiceRunning = false, stopRequested = false))
        assertTrue(NfcBroadcastNotifier.shouldStartForegroundService(isServiceRunning = false, stopRequested = true))
        assertTrue(NfcBroadcastNotifier.shouldStartForegroundService(isServiceRunning = true, stopRequested = true))
        assertFalse(NfcBroadcastNotifier.shouldStartForegroundService(isServiceRunning = true, stopRequested = false))
    }

    @Test
    fun tapRacingWithStopNeverRepostsBroadcastingNotification() {
        val state = AtomicReference<PhoneNfcState>(PhoneNfcState.EmulatingHce(card = sampleCard, tapCount = 1))
        val delivered = AtomicReference<NfcBroadcastNotificationSpec?>(null)
        val tapEnteredResolve = CountDownLatch(1)
        val releaseTap = CountDownLatch(1)
        var blockTapOnce = true

        val coordinator = BroadcastNotificationCoordinator(
            resolveSpec = { stopping ->
                val cur = state.get()
                if (blockTapOnce && cur is PhoneNfcState.EmulatingHce && !stopping) {
                    blockTapOnce = false
                    tapEnteredResolve.countDown()
                    assertTrue(releaseTap.await(5, TimeUnit.SECONDS))
                }
                resolveBroadcastNotificationSpec(nfcState = cur, rootOverrideActive = false, stopping = stopping)
            },
            applySpec = { spec, _ -> delivered.set(spec) },
        )

        val tapThread = Thread { coordinator.sync() }.apply { start() }
        assertTrue(tapEnteredResolve.await(5, TimeUnit.SECONDS))

        // Stop transitions state to Idle and requests notification clear while tap is mid-sync.
        val stopThread = Thread {
            state.set(PhoneNfcState.Idle())
            coordinator.sync(stopping = false)
        }.apply { start() }

        // Give Stop time to contend on the shared lock, then release the stalled tap sync.
        Thread.sleep(50L)
        releaseTap.countDown()
        tapThread.join(5_000L)
        stopThread.join(5_000L)
        assertNull("Stale tap must not repost Broadcasting after Stop cleared it", delivered.get())

        // Repeat under tight concurrent churn with both tap and refresh callers.
        repeat(200) { round ->
            state.set(PhoneNfcState.EmulatingHce(card = sampleCard, tapCount = round))
            coordinator.sync(stopping = false)
            val startGate = CountDownLatch(1)
            val tTap = Thread {
                startGate.await()
                coordinator.sync()
            }
            val tRefresh = Thread {
                startGate.await()
                coordinator.sync(repostIfActive = true)
            }
            val tStop = Thread {
                startGate.await()
                coordinator.sync(stopping = true)
                state.set(PhoneNfcState.Idle())
                coordinator.sync(stopping = false)
            }
            tTap.start()
            tRefresh.start()
            tStop.start()
            startGate.countDown()
            tTap.join(5_000L)
            tRefresh.join(5_000L)
            tStop.join(5_000L)
            assertNull("Round $round: notification leaked after Stop", delivered.get())
        }
    }

    @Test
    fun tapDuringInFlightStopPreservesStoppingNotification() {
        val state = AtomicReference<PhoneNfcState>(PhoneNfcState.EmulatingHce(card = sampleCard, tapCount = 1))
        val delivered = mutableListOf<NfcBroadcastNotificationSpec?>()
        val coordinator = BroadcastNotificationCoordinator(
            resolveSpec = { stopping ->
                resolveBroadcastNotificationSpec(nfcState = state.get(), rootOverrideActive = false, stopping = stopping)
            },
            applySpec = { spec, _ -> delivered.add(spec) },
        )

        coordinator.sync(stopping = true)
        // A late HCE tap or permission refresh arrives before Stop finishes moving state to Idle.
        state.set(PhoneNfcState.EmulatingHce(card = sampleCard, tapCount = 2))
        coordinator.sync()
        coordinator.sync(repostIfActive = true)

        assertTrue(delivered.all { it != null && it.stopping && it.title.startsWith("Stopping") })

        state.set(PhoneNfcState.Idle())
        coordinator.sync(stopping = false)
        assertNull(delivered.last())
    }
}
