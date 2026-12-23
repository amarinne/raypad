package com.ez.flipperremote.ui

import com.ez.flipperremote.nfc.NfcCardProfile
import com.ez.flipperremote.nfc.PhoneNfcCapabilities
import com.ez.flipperremote.nfc.PhoneNfcState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppNavigationTest {

    @Test
    fun pushPopAndFinishSetupPreserveExactOrigin() {
        var stack = AppBackStack()
        assertEquals(AppRoute.Devices, stack.current)
        assertFalse(stack.canPop)

        // Open remote -> push Repair -> Back returns to Remote -> Back returns to Devices
        stack = stack.push(AppRoute.Remote("infrared/Fan.ir"))
        stack = stack.push(AppRoute.Repair)
        assertEquals(AppRoute.Repair, stack.current)
        assertTrue(stack.canPop)

        stack = stack.pop()
        assertEquals(AppRoute.Remote("infrared/Fan.ir"), stack.current)
        stack = stack.pop()
        assertEquals(AppRoute.Devices, stack.current)
        assertFalse(stack.canPop)

        // Setup chain collapses cleanly to Devices -> new Remote
        stack = stack.push(AppRoute.FindRemote)
        stack = stack.finishSetupTo(AppRoute.Remote("infrared/Samsung.ir"))
        assertEquals(listOf(AppRoute.Devices, AppRoute.Remote("infrared/Samsung.ir")), stack.entries)
        assertEquals(AppRoute.Devices, stack.pop().current)
    }

    @Test
    fun removeAllDropsDeletedItemFromBackStack() {
        val stack = AppBackStack()
            .push(AppRoute.Remote("infrared/Old.ir"))
            .push(AppRoute.IdentifyRemote)
            .removeAll { it is AppRoute.Remote && it.itemId == "infrared/Old.ir" }

        assertEquals(listOf(AppRoute.Devices, AppRoute.IdentifyRemote), stack.entries)
    }

    @Test
    fun persistentNfcBannerNeverHiddenByOtherScreensAndHidesOnlyOnOwnCard() {
        val card = NfcCardProfile(
            id = "nfc/office.nfc",
            title = "Office",
            deviceType = "Mifare Classic",
            uidHex = "04:A1:7C:2B",
            hasEmbeddedNdef = false,
        )
        val rootState = PhoneNfcState.EmulatingRootUid(
            card = card,
            keepIsoDepSak = false,
            targetConfigPath = "/vendor/etc/libnfc-nxp.conf",
        )
        val idle = PhoneNfcState.Idle(PhoneNfcCapabilities(rootOverrideActive = true))

        // Shown on Devices, Remote, Settings, and OTHER Card screens
        assertEquals(
            PersistentNfcBanner.ActiveRootUid(rootState),
            resolvePersistentNfcBanner(rootState, rootOverrideActive = true, currentRoute = AppRoute.Devices),
        )
        assertEquals(
            PersistentNfcBanner.ActiveRootUid(rootState),
            resolvePersistentNfcBanner(rootState, rootOverrideActive = true, currentRoute = AppRoute.Remote("infrared/TV.ir")),
        )
        assertEquals(
            PersistentNfcBanner.ActiveRootUid(rootState),
            resolvePersistentNfcBanner(rootState, rootOverrideActive = true, currentRoute = AppRoute.Card("nfc/other.nfc")),
        )
        // Hidden only on that exact card's own screen (which renders Restore inline)
        assertEquals(
            PersistentNfcBanner.None,
            resolvePersistentNfcBanner(rootState, rootOverrideActive = true, currentRoute = AppRoute.Card("nfc/office.nfc")),
        )
        // Orphan root override after process restart stays recoverable on Devices
        assertEquals(
            PersistentNfcBanner.OrphanRootOverride,
            resolvePersistentNfcBanner(idle, rootOverrideActive = true, currentRoute = AppRoute.Devices),
        )
    }

    @Test
    fun backStackRoundTripsAllRouteTypesThroughSavedStateList() {
        val allRoutes = listOf(
            AppRoute.Devices,
            AppRoute.Remote("infrared/Living Room/AC.ir"),
            AppRoute.Card("nfc/office.nfc"),
            AppRoute.RfidKey("lfrfid/gate.rfid"),
            AppRoute.Fob("explicit:Garage:North"),
            AppRoute.FlipperKey("subghz/door.sub"),
            AppRoute.FindRemote,
            AppRoute.IdentifyRemote,
            AppRoute.ScanCard,
            AppRoute.Repair,
            AppRoute.Settings,
        )
        val stack = AppBackStack(allRoutes)
        val restored = AppBackStack.fromSavedStateList(stack.toSavedStateList())
        assertEquals(allRoutes, restored.entries)

        // Missing Devices root is prepended automatically; unknown tokens are dropped safely
        val recovered = AppBackStack.fromSavedStateList(listOf("unknown:foo", "remote:infrared/TV.ir", "fob:"))
        assertEquals(listOf(AppRoute.Devices, AppRoute.Remote("infrared/TV.ir")), recovered.entries)
        assertEquals(listOf(AppRoute.Devices), AppBackStack.fromSavedStateList(null).entries)
        assertEquals(listOf(AppRoute.Devices), AppBackStack.fromSavedStateList(emptyList()).entries)
    }

    @Test
    fun popToOrFinishToAndForwardNavigationDirection() {
        val devices = AppBackStack()
        val onRemote = devices.push(AppRoute.Remote("infrared/Fan.ir"))
        assertTrue(isForwardNavigation(devices, onRemote))

        val onIdentify = onRemote.push(AppRoute.IdentifyRemote)
        assertTrue(isForwardNavigation(onRemote, onIdentify))

        val onRepair = onIdentify.push(AppRoute.Repair)
        assertTrue(isForwardNavigation(onIdentify, onRepair))

        // Back from Repair -> IdentifyRemote is backward even though destination != Devices
        val poppedToIdentify = onRepair.pop()
        assertFalse(isForwardNavigation(onRepair, poppedToIdentify))

        // Updating source remote from nested Repair pops back to Remote(Fan.ir) as a back transition
        val backToRemote = onRepair.popToOrFinishTo(AppRoute.Remote("infrared/Fan.ir"))
        assertEquals(listOf(AppRoute.Devices, AppRoute.Remote("infrared/Fan.ir")), backToRemote.entries)
        assertFalse(isForwardNavigation(onRepair, backToRemote))

        // Saving a brand-new remote collapses to Devices -> Remote(New.ir) as a forward transition
        val finishedNew = onRepair.finishSetupTo(AppRoute.Remote("infrared/New.ir"))
        assertEquals(listOf(AppRoute.Devices, AppRoute.Remote("infrared/New.ir")), finishedNew.entries)
        assertTrue(isForwardNavigation(onRepair, finishedNew))

        // popToOrFinishTo for an absent target collapses cleanly to Devices -> target
        val collapsed = onIdentify.popToOrFinishTo(AppRoute.Remote("infrared/Other.ir"))
        assertEquals(listOf(AppRoute.Devices, AppRoute.Remote("infrared/Other.ir")), collapsed.entries)
        assertTrue(isForwardNavigation(onIdentify, collapsed))

        // Removing the active top route animates backward
        val removedTop = onIdentify.removeAll { it == AppRoute.IdentifyRemote }
        assertEquals(listOf(AppRoute.Devices, AppRoute.Remote("infrared/Fan.ir")), removedTop.entries)
        assertFalse(isForwardNavigation(onIdentify, removedTop))
    }

    @Test
    fun finishSetupToReplacesPreviousRemoteAndPreservesAlreadyOpenTarget() {
        val onRemoteA = AppBackStack().push(AppRoute.Remote("infrared/TV.ir"))

        // Opening another remote externally replaces Remote(A) instead of stacking Remote(A) -> Remote(B)
        val switchedToB = onRemoteA.finishSetupTo(AppRoute.Remote("infrared/AC.ir"))
        assertEquals(listOf(AppRoute.Devices, AppRoute.Remote("infrared/AC.ir")), switchedToB.entries)
        assertEquals(AppRoute.Devices, switchedToB.pop().current)

        // Re-opening the already active remote is a no-op on the back stack
        val reopenedB = switchedToB.finishSetupTo(AppRoute.Remote("infrared/AC.ir"))
        assertEquals(switchedToB, reopenedB)
    }

    @Test
    fun remoteRouteSyncNeverHijacksActiveRemoteWhileExitingAndRetainsLastRenderedFrame() {
        // Exiting remote must never trigger syncActiveRemoteForRoute even when activeRemote switches away
        assertFalse(
            shouldSyncRemoteRoute(
                isCurrentRoute = false,
                hasBackingItem = true,
                hasMatchingActiveRemote = false,
            ),
        )
        // Active remote loads only when current, backed by a library item, and not yet matching
        assertTrue(
            shouldSyncRemoteRoute(
                isCurrentRoute = true,
                hasBackingItem = true,
                hasMatchingActiveRemote = false,
            ),
        )
        assertFalse(
            shouldSyncRemoteRoute(
                isCurrentRoute = true,
                hasBackingItem = true,
                hasMatchingActiveRemote = true,
            ),
        )
        assertFalse(
            shouldSyncRemoteRoute(
                isCurrentRoute = true,
                hasBackingItem = false,
                hasMatchingActiveRemote = false,
            ),
        )

        val itemA = com.ez.flipperremote.model.SavedItem(
            id = "infrared/TV.ir",
            kind = com.ez.flipperremote.model.ItemKind.IR,
            title = "TV",
            fileName = "TV.ir",
            absolutePath = "/tmp/infrared/TV.ir",
            subtitleDetail = "IR",
        )
        val itemB = itemA.copy(
            id = "infrared/AC.ir",
            title = "AC",
            fileName = "AC.ir",
            absolutePath = "/tmp/infrared/AC.ir",
        )
        val detailA = ActiveRemoteDetail(item = itemA, signals = emptyList())
        val detailB = ActiveRemoteDetail(item = itemB, signals = emptyList())

        // While Remote(A) exits and activeRemote becomes Remote(B), Remote(A) keeps displaying detailA
        assertEquals(detailA, resolveDisplayedRemoteDetail(itemA.id, activeRemote = detailB, lastRendered = detailA))
        // When activeRemote clears (e.g. deletion exit), Remote(A) still keeps displaying detailA
        assertEquals(detailA, resolveDisplayedRemoteDetail(itemA.id, activeRemote = null, lastRendered = detailA))
        // Live matching activeRemote takes precedence over stale cache
        val updatedA = detailA.copy(showRawList = true)
        assertEquals(updatedA, resolveDisplayedRemoteDetail(itemA.id, activeRemote = updatedA, lastRendered = detailA))
    }

    @Test
    fun pushOrPopToPreventsDuplicateCardAndSettingsBounceChains() {
        val onCardThenSettings = AppBackStack()
            .push(AppRoute.Card("nfc/office.nfc"))
            .pushOrPopTo(AppRoute.Settings)
        assertEquals(
            listOf(AppRoute.Devices, AppRoute.Card("nfc/office.nfc"), AppRoute.Settings),
            onCardThenSettings.entries,
        )
        assertTrue(isForwardNavigation(AppBackStack().push(AppRoute.Card("nfc/office.nfc")), onCardThenSettings))

        // Re-opening Card(office) from Settings pops back to existing Card instead of stacking a duplicate
        val poppedToCard = onCardThenSettings.pushOrPopTo(AppRoute.Card("nfc/office.nfc"))
        assertEquals(listOf(AppRoute.Devices, AppRoute.Card("nfc/office.nfc")), poppedToCard.entries)
        assertFalse(isForwardNavigation(onCardThenSettings, poppedToCard))

        // Tapping Settings while already on Settings is a no-op
        assertEquals(onCardThenSettings, onCardThenSettings.pushOrPopTo(AppRoute.Settings))

        // Opening an unstacked Card from a Remote pushes normally so Back returns to the Remote
        val onRemote = AppBackStack().push(AppRoute.Remote("infrared/TV.ir"))
        val pushedCard = onRemote.pushOrPopTo(AppRoute.Card("nfc/office.nfc"))
        assertEquals(
            listOf(AppRoute.Devices, AppRoute.Remote("infrared/TV.ir"), AppRoute.Card("nfc/office.nfc")),
            pushedCard.entries,
        )
        assertTrue(isForwardNavigation(onRemote, pushedCard))
    }
}
