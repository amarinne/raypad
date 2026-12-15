package com.ez.flipperremote.nfc

import android.app.Activity
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.MifareUltralight
import android.nfc.tech.NfcA
import android.nfc.tech.NfcB
import android.nfc.tech.NfcF
import android.nfc.tech.NfcV
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "FlipperHceProbe"
private const val MAX_ULTRALIGHT_PAGES = 231
private const val PAGES_PER_READ = 4
private const val BYTES_PER_PAGE = 4
private const val CC_MAGIC_NDEF = 0xE1
private const val CC_PAGE_INDEX = 3
private const val HEADER_PAGES = 4
private const val EXTRA_CONFIG_PAGES = 8
private const val READER_FLAGS = NfcAdapter.FLAG_READER_NFC_A or
    NfcAdapter.FLAG_READER_NFC_B or
    NfcAdapter.FLAG_READER_NFC_F or
    NfcAdapter.FLAG_READER_NFC_V or
    NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK

data class ScannedNfcCard(
    val suggestedName: String,
    val deviceType: String,
    val uidHex: String,
    val flipperFileContent: String,
    /** Set when the tag is another phone emulating a card through RayPad. */
    val hceProbe: HceProbeResult? = null,
)

class PhoneNfcTagScanner {
    private val handledCurrentSession = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)

    fun startScanning(
        activity: Activity,
        onScanned: (ScannedNfcCard) -> Unit,
        onError: (String) -> Unit,
    ): Boolean {
        val adapter = NfcAdapter.getDefaultAdapter(activity)
        if (adapter == null) {
            onError("No NFC hardware on this device")
            return false
        }
        if (!adapter.isEnabled) {
            onError("NFC is turned off")
            return false
        }
        val gen = sessionGeneration.incrementAndGet()
        handledCurrentSession.set(false)
        return runCatching {
            adapter.enableReaderMode(
                activity,
                { tag ->
                    if (sessionGeneration.get() != gen) return@enableReaderMode
                    if (!handledCurrentSession.compareAndSet(false, true)) return@enableReaderMode
                    handleTag(
                        tag = tag,
                        onScanned = { card ->
                            activity.runOnUiThread {
                                if (sessionGeneration.get() == gen) onScanned(card)
                            }
                        },
                        onError = { err ->
                            if (sessionGeneration.get() == gen) {
                                handledCurrentSession.set(false)
                                activity.runOnUiThread {
                                    if (sessionGeneration.get() == gen) onError(err)
                                }
                            }
                        },
                    )
                },
                READER_FLAGS,
                null,
            )
            true
        }.getOrElse { err ->
            onError(err.message ?: "Could not start NFC reader mode")
            false
        }
    }

    fun stopScanning(activity: Activity?) {
        sessionGeneration.incrementAndGet()
        handledCurrentSession.set(true)
        val target = activity ?: return
        val adapter = NfcAdapter.getDefaultAdapter(target) ?: return
        runCatching { adapter.disableReaderMode(target) }
    }

    private fun handleTag(
        tag: Tag,
        onScanned: (ScannedNfcCard) -> Unit,
        onError: (String) -> Unit,
    ) {
        val uidBytes = tag.id
        if (uidBytes == null || uidBytes.isEmpty()) {
            onError("Scanned tag has no UID")
            return
        }
        val nfcA = NfcA.get(tag)
        val atqa = normalizeAndroidAtqaToFlipperV4(nfcA?.atqa)
        val sak = nfcA?.sak?.toByte()
        val deviceType = detectDeviceType(tag)
        val mifareClassicType = detectMifareClassicType(tag)
        val pages = readUltralightPages(tag)
        val fileContent = FlipperNfcCardParser.buildFlipperNfcFile(
            deviceType = deviceType,
            uidBytes = uidBytes,
            atqaBytes = atqa,
            sakByte = sak,
            pages = pages,
            mifareClassicType = mifareClassicType,
        )
        val uidCompact = FlipperNfcCardParser.bytesToCompactHex(uidBytes)
        onScanned(
            ScannedNfcCard(
                suggestedName = "Card_$uidCompact",
                deviceType = deviceType,
                uidHex = FlipperNfcCardParser.bytesToSpacedHex(uidBytes),
                flipperFileContent = fileContent,
                hceProbe = probeFlipperRemoteHce(tag),
            )
        )
    }

    private fun probeFlipperRemoteHce(tag: Tag): HceProbeResult? {
        val isoDep = IsoDep.get(tag) ?: return null
        return runCatching {
            isoDep.connect()
            HceProbe.run(isoDep::transceive)
        }.onFailure { Log.w(TAG, "HCE probe failed", it) }
            .getOrNull()
            .also {
                runCatching { isoDep.close() }
                Log.i(TAG, "HCE probe readerUid=${FlipperNfcCardParser.bytesToSpacedHex(tag.id)} result=$it")
            }
    }

    private fun detectDeviceType(tag: Tag): String {
        val ultralight = MifareUltralight.get(tag)
        val techs = buildSet {
            if (MifareClassic.get(tag) != null) add(MifareClassic::class.java.name)
            if (ultralight != null) add(MifareUltralight::class.java.name)
            if (IsoDep.get(tag) != null) add(IsoDep::class.java.name)
            if (NfcA.get(tag) != null) add(NfcA::class.java.name)
            if (NfcB.get(tag) != null) add(NfcB::class.java.name)
            if (NfcF.get(tag) != null) add(NfcF::class.java.name)
            if (NfcV.get(tag) != null) add(NfcV::class.java.name)
        }
        return detectDeviceTypeFromTechs(
            techs = techs,
            isUltralightC = ultralight?.type == MifareUltralight.TYPE_ULTRALIGHT_C,
        )
    }

    private fun detectMifareClassicType(tag: Tag): String? {
        val mc = MifareClassic.get(tag) ?: return null
        return when (mc.size) {
            MifareClassic.SIZE_MINI -> "MINI"
            MifareClassic.SIZE_1K -> "1K"
            MifareClassic.SIZE_2K -> "2K"
            MifareClassic.SIZE_4K -> "4K"
            else -> null
        }
    }

    private fun readUltralightPages(tag: Tag): List<ByteArray> {
        val ul = MifareUltralight.get(tag) ?: return emptyList()
        var pages: List<ByteArray> = emptyList()
        runCatching {
            ul.connect()
            pages = readUltralightPages { startPage ->
                runCatching { ul.readPages(startPage) }.getOrNull()
            }
        }
        runCatching { ul.close() }
        return pages
    }

    companion object {
        /** Android NfcA.atqa is ISO 14443-3A LSB-first (04 00); Flipper v4 .nfc stores ATQA MSB-first (00 04). */
        internal fun normalizeAndroidAtqaToFlipperV4(atqa: ByteArray?): ByteArray? {
            if (atqa == null || atqa.size != 2) return atqa
            return byteArrayOf(atqa[1], atqa[0])
        }

        internal fun detectDeviceTypeFromTechs(
            techs: Set<String>,
            isUltralightC: Boolean = false,
        ): String = when {
            MifareClassic::class.java.name in techs -> "Mifare Classic"
            MifareUltralight::class.java.name in techs -> if (isUltralightC) "Mifare Ultralight C" else "NTAG/Ultralight"
            IsoDep::class.java.name in techs && NfcB::class.java.name in techs -> "ISO14443-4B"
            IsoDep::class.java.name in techs -> "ISO14443-4"
            NfcB::class.java.name in techs -> "ISO14443-3B"
            NfcF::class.java.name in techs -> "FeliCa"
            NfcV::class.java.name in techs -> "ISO15693"
            NfcA::class.java.name in techs -> "ISO14443-3A"
            else -> "Unknown"
        }

        internal fun resolveUltralightPageLimit(page3: ByteArray?): Int {
            if (page3 == null || page3.size < BYTES_PER_PAGE) return MAX_ULTRALIGHT_PAGES
            if ((page3[0].toInt() and 0xFF) != CC_MAGIC_NDEF) return MAX_ULTRALIGHT_PAGES
            val mlen = page3[2].toInt() and 0xFF
            if (mlen == 0) return MAX_ULTRALIGHT_PAGES
            val mapped = when (mlen) {
                0x06 -> 16 // MIFARE Ultralight (48B user data)
                0x12 -> 45 // NTAG213 (144B user data + 5 cfg pages)
                0x3E -> 135 // NTAG215 (504B user data + 5 cfg pages)
                0x6D -> 231 // NTAG216 (888B user data + 5 cfg pages)
                else -> HEADER_PAGES + mlen * 2 + EXTRA_CONFIG_PAGES
            }
            return mapped.coerceIn(HEADER_PAGES, MAX_ULTRALIGHT_PAGES)
        }

        internal fun readUltralightPages(readFourPages: (Int) -> ByteArray?): List<ByteArray> {
            val pages = mutableListOf<ByteArray>()
            var pageLimit = MAX_ULTRALIGHT_PAGES
            var pageIdx = 0
            while (pageIdx < pageLimit) {
                val chunk = readFourPages(pageIdx) ?: break
                if (chunk.size < BYTES_PER_PAGE) break
                var wrapped = false
                for (i in 0 until PAGES_PER_READ) {
                    val start = i * BYTES_PER_PAGE
                    if (start + BYTES_PER_PAGE > chunk.size || pages.size >= pageLimit) break
                    val page = chunk.copyOfRange(start, start + BYTES_PER_PAGE)
                    if (pages.isNotEmpty() && hasNonZeroByte(pages[0]) && page.contentEquals(pages[0])) {
                        // Guard against wrap-around back to Page 0 when reading past end of tag memory.
                        val nextMatchesPage1 = if (i + 1 < PAGES_PER_READ && start + 2 * BYTES_PER_PAGE <= chunk.size && pages.size >= 2) {
                            chunk.copyOfRange(start + BYTES_PER_PAGE, start + 2 * BYTES_PER_PAGE).contentEquals(pages[1])
                        } else {
                            true
                        }
                        if (nextMatchesPage1) {
                            wrapped = true
                            break
                        }
                    }
                    pages.add(page)
                    if (pages.size == CC_PAGE_INDEX + 1) {
                        pageLimit = resolveUltralightPageLimit(pages[CC_PAGE_INDEX])
                    }
                }
                if (wrapped) break
                pageIdx += PAGES_PER_READ
            }
            return pages
        }

        private fun hasNonZeroByte(bytes: ByteArray): Boolean = bytes.any { it != 0.toByte() }
    }
}
