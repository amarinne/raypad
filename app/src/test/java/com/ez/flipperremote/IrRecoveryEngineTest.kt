package com.ez.flipperremote

import com.ez.flipperremote.ir.IrEncodeResult
import com.ez.flipperremote.ir.IrProtocolEncoder
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.recovery.IrRecoveryEngine
import com.ez.flipperremote.recovery.IrScanProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IrRecoveryEngineTest {
    @Test
    fun extractsFingerprintsAndPrimaryProtocol() {
        val signals = listOf(
            IrSignal.Parsed("Power", "NEC", "04 00 00 00", "08 00 00 00"),
            IrSignal.Parsed("Speed", "NEC", "04 00 00 00", "09 00 00 00"),
            IrSignal.Parsed("Other", "RC5", "01 00 00 00", "0C 00 00 00"),
        )
        val fps = IrRecoveryEngine.extractFingerprints(signals)
        assertEquals(setOf("NEC:04000000", "RC5:01000000"), fps)

        val primary = IrRecoveryEngine.extractPrimaryProtocolAndAddress(signals)
        assertEquals(IrScanProtocol.NEC to "04 00 00 00", primary)
    }

    @Test
    fun normalizesAddressAndEncodesEveryScanProtocol() {
        assertEquals("04 FB 00 00", IrRecoveryEngine.normalizeAddressHex("0x04:fb"))
        for (proto in IrScanProtocol.entries) {
            val sig = IrRecoveryEngine.buildScanSignal(proto, proto.defaultAddress, 0x12)
            val encoded = IrProtocolEncoder.encode(sig)
            assertTrue("Expected valid encoding for ${proto.flipperName}", encoded is IrEncodeResult.Success)
        }

        // NECext files hold the raw 16-bit command, which on real remotes is the code plus its inverse.
        val necExt = IrRecoveryEngine.buildScanSignal(IrScanProtocol.NEC_EXT, "04 FB", 0x08) as IrSignal.Parsed
        assertEquals("08 F7 00 00", necExt.command)

        // Verify FanPWM12 raw round-trips through primary protocol/prefix and fingerprint extraction
        val fanSig = IrRecoveryEngine.buildFanPwm12Signal(0x36, 0x02, "Speed")
        val extracted = IrRecoveryEngine.extractPrimaryProtocolAndAddress(listOf(fanSig))
        assertEquals(IrScanProtocol.FAN_PWM_12 to "36", extracted)
        assertEquals(setOf("FANPWM12:36"), IrRecoveryEngine.extractFingerprints(listOf(fanSig)))
    }

    @Test
    fun rejectsMalformedOrBlankAddressesInStrictNormalizationAndFingerprints() {
        assertNull(IrRecoveryEngine.normalizeAddressHexStrict(""))
        assertNull(IrRecoveryEngine.normalizeAddressHexStrict("   "))
        assertNull(IrRecoveryEngine.normalizeAddressHexStrict("ZZ 04"))
        assertNull(IrRecoveryEngine.normalizeAddressHexStrict("04 GG"))
        assertNull(IrRecoveryEngine.normalizeAddressHexStrict("01 02 03 04 05"))
        assertEquals("04 FB 00 00", IrRecoveryEngine.normalizeAddressHexStrict("0x04:fb"))

        // Malformed addresses must not shift bytes into byte 0
        assertEquals("00 00 00 00", IrRecoveryEngine.normalizeAddressHex("ZZ 04"))

        val badSignals = listOf(
            IrSignal.Parsed("Blank", "NEC", "", "08 00 00 00"),
            IrSignal.Parsed("Malformed", "NEC", "ZZ 04", "08 00 00 00"),
        )
        assertTrue(IrRecoveryEngine.extractFingerprints(badSignals).isEmpty())
        assertNull(IrRecoveryEngine.extractPrimaryProtocolAndAddress(badSignals))
    }
}
