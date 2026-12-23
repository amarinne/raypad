package com.ez.flipperremote.ui

import androidx.compose.runtime.Immutable
import com.ez.flipperremote.nfc.PhoneNfcState

@Immutable
sealed interface AppRoute {
    data object Devices : AppRoute
    data class Remote(val itemId: String) : AppRoute
    data class Card(val itemId: String) : AppRoute
    data class RfidKey(val itemId: String) : AppRoute
    data class Fob(val groupKey: String) : AppRoute
    data class FlipperKey(val itemId: String) : AppRoute
    data object FindRemote : AppRoute
    data object IdentifyRemote : AppRoute
    data object ScanCard : AppRoute
    data object Repair : AppRoute
    data object Settings : AppRoute
}

@Immutable
data class AppBackStack(
    val entries: List<AppRoute> = listOf(AppRoute.Devices),
    val lastTransitionWasPop: Boolean = false,
) {
    val current: AppRoute get() = entries.lastOrNull() ?: AppRoute.Devices
    val canPop: Boolean get() = entries.size > 1

    fun push(route: AppRoute): AppBackStack {
        val base = entries.ifEmpty { listOf(AppRoute.Devices) }
        if (base.last() == route) return AppBackStack(base, lastTransitionWasPop = false)
        return AppBackStack(base + route, lastTransitionWasPop = false)
    }

    fun pop(): AppBackStack {
        if (entries.size <= 1) return AppBackStack(listOf(AppRoute.Devices), lastTransitionWasPop = true)
        return AppBackStack(entries.dropLast(1), lastTransitionWasPop = true)
    }

    fun replaceTop(route: AppRoute): AppBackStack {
        if (entries.size <= 1) return AppBackStack(listOf(AppRoute.Devices, route), lastTransitionWasPop = false)
        return AppBackStack(entries.dropLast(1) + route, lastTransitionWasPop = false)
    }

    /**
     * Replaces an active Add / Setup or stale detail chain with `Devices → target` so Back from
     * a newly created or externally launched item lands cleanly on Devices.
     */
    fun finishSetupTo(target: AppRoute): AppBackStack {
        val desired = listOf(AppRoute.Devices, target)
        if (entries == desired) return this
        return AppBackStack(desired, lastTransitionWasPop = false)
    }

    /**
     * Pops back to the most recent occurrence of [target] if it already exists on the stack,
     * otherwise collapses cleanly to `Devices → target`.
     */
    fun popToOrFinishTo(target: AppRoute): AppBackStack {
        val idx = entries.lastIndexOf(target)
        return if (idx >= 0) {
            AppBackStack(entries.subList(0, idx + 1), lastTransitionWasPop = true)
        } else {
            finishSetupTo(target)
        }
    }

    /**
     * Pops back to the most recent occurrence of [target] if it is already on the stack,
     * otherwise pushes [target] on top. Prevents bouncing chains such as `Card → Settings → Card`.
     */
    fun pushOrPopTo(target: AppRoute): AppBackStack {
        val idx = entries.lastIndexOf(target)
        return if (idx >= 0) {
            if (idx == entries.lastIndex) {
                this
            } else {
                AppBackStack(entries.subList(0, idx + 1), lastTransitionWasPop = true)
            }
        } else {
            push(target)
        }
    }

    /** Removes every occurrence of a deleted item/group route so Back never returns to a dead screen. */
    fun removeAll(predicate: (AppRoute) -> Boolean): AppBackStack {
        val kept = entries.filterNot(predicate).ifEmpty { listOf(AppRoute.Devices) }
        val changedTop = kept.last() != current
        return AppBackStack(
            entries = kept,
            lastTransitionWasPop = if (changedTop) true else lastTransitionWasPop,
        )
    }

    fun toSavedStateList(): ArrayList<String> =
        ArrayList(entries.map { it.encodeToStateString() })

    companion object {
        fun fromSavedStateList(encoded: List<String>?): AppBackStack {
            if (encoded.isNullOrEmpty()) return AppBackStack()
            val decoded = encoded.mapNotNull(::decodeAppRouteFromStateString)
            if (decoded.isEmpty()) return AppBackStack()
            val normalized = if (decoded.first() == AppRoute.Devices) decoded else listOf(AppRoute.Devices) + decoded
            return AppBackStack(entries = normalized, lastTransitionWasPop = false)
        }
    }
}

internal fun isForwardNavigation(from: AppBackStack, to: AppBackStack): Boolean {
    if (to.current == AppRoute.Devices) return false
    if (to.lastTransitionWasPop) return false
    if (from.entries.size > to.entries.size && to.current in from.entries) return false
    return true
}

internal fun AppRoute.encodeToStateString(): String = when (this) {
    AppRoute.Devices -> "devices"
    is AppRoute.Remote -> "remote:$itemId"
    is AppRoute.Card -> "card:$itemId"
    is AppRoute.RfidKey -> "rfid:$itemId"
    is AppRoute.Fob -> "fob:$groupKey"
    is AppRoute.FlipperKey -> "flipper:$itemId"
    AppRoute.FindRemote -> "find_remote"
    AppRoute.IdentifyRemote -> "identify_remote"
    AppRoute.ScanCard -> "scan_card"
    AppRoute.Repair -> "repair"
    AppRoute.Settings -> "settings"
}

internal fun decodeAppRouteFromStateString(raw: String): AppRoute? = when {
    raw == "devices" -> AppRoute.Devices
    raw.startsWith("remote:") -> raw.removePrefix("remote:").takeIf { it.isNotEmpty() }?.let(AppRoute::Remote)
    raw.startsWith("card:") -> raw.removePrefix("card:").takeIf { it.isNotEmpty() }?.let(AppRoute::Card)
    raw.startsWith("rfid:") -> raw.removePrefix("rfid:").takeIf { it.isNotEmpty() }?.let(AppRoute::RfidKey)
    raw.startsWith("fob:") -> raw.removePrefix("fob:").takeIf { it.isNotEmpty() }?.let(AppRoute::Fob)
    raw.startsWith("flipper:") -> raw.removePrefix("flipper:").takeIf { it.isNotEmpty() }?.let(AppRoute::FlipperKey)
    raw == "find_remote" -> AppRoute.FindRemote
    raw == "identify_remote" -> AppRoute.IdentifyRemote
    raw == "scan_card" -> AppRoute.ScanCard
    raw == "repair" -> AppRoute.Repair
    raw == "settings" -> AppRoute.Settings
    else -> null
}

@Immutable
sealed interface PersistentNfcBanner {
    data object None : PersistentNfcBanner
    data class ActiveHce(val state: PhoneNfcState.EmulatingHce) : PersistentNfcBanner
    data class ActiveRootUid(val state: PhoneNfcState.EmulatingRootUid) : PersistentNfcBanner
    data object OrphanRootOverride : PersistentNfcBanner
}

fun resolvePersistentNfcBanner(
    nfcState: PhoneNfcState,
    rootOverrideActive: Boolean,
    currentRoute: AppRoute,
): PersistentNfcBanner = when (nfcState) {
    is PhoneNfcState.EmulatingRootUid -> {
        if (currentRoute is AppRoute.Card && currentRoute.itemId == nfcState.card.id) {
            PersistentNfcBanner.None
        } else {
            PersistentNfcBanner.ActiveRootUid(nfcState)
        }
    }

    is PhoneNfcState.EmulatingHce -> {
        if (currentRoute is AppRoute.Card && currentRoute.itemId == nfcState.card.id) {
            PersistentNfcBanner.None
        } else {
            PersistentNfcBanner.ActiveHce(nfcState)
        }
    }

    else -> {
        if (rootOverrideActive && currentRoute !is AppRoute.Settings) {
            PersistentNfcBanner.OrphanRootOverride
        } else {
            PersistentNfcBanner.None
        }
    }
}
