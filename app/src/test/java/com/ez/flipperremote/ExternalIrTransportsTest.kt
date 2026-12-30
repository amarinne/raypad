package com.ez.flipperremote

import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrOutputBackend
import com.ez.flipperremote.ir.IrSignal
import com.ez.flipperremote.ir.PhoneIrTransmitter
import com.ez.flipperremote.ir.external.AudioIrSynthesizer
import com.ez.flipperremote.ir.external.BroadLinkProtocol
import com.ez.flipperremote.ir.external.ElkSmartIrCodec
import com.ez.flipperremote.ir.external.ExternalIrRouter
import com.ez.flipperremote.ir.external.FlipperBleIrTransmitter
import com.ez.flipperremote.ir.external.FlipperBleRpcCodec
import com.ez.flipperremote.ir.external.FlipperRpcFrameDecoder
import com.ez.flipperremote.ir.external.FlipperUsbIrTransmitter
import com.ez.flipperremote.ir.external.IrOutputMode
import com.ez.flipperremote.ir.external.IrTransportStatus
import com.ez.flipperremote.ir.external.TiqiaaIrCodec
import com.ez.flipperremote.ir.external.UsbIrDongleKind
import com.ez.flipperremote.ir.external.UsbIrDongleTransmitter
import com.ez.flipperremote.ir.external.WifiHubConfig
import com.ez.flipperremote.ir.external.WifiHubType
import com.ez.flipperremote.ir.external.WifiIrHubTransmitter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class ExternalIrTransportsTest {

    @Test
    fun autoModeResolutionFollowsPriorityAndNeverAutoSelectsAudio() {
        assertEquals(
            IrOutputMode.BUILT_IN,
            ExternalIrRouter.resolveActiveMode(
                selected = IrOutputMode.AUTO,
                builtInAvailable = true,
                flipperBleAvailable = true,
                flipperUsbConnected = true,
                usbDongleConnected = true,
                wifiHubConfigured = true,
                wiredAudioReady = true,
            ),
        )
        // Flipper Bluetooth takes priority over Flipper USB when available.
        assertEquals(
            IrOutputMode.FLIPPER_BLE,
            ExternalIrRouter.resolveActiveMode(
                selected = IrOutputMode.AUTO,
                builtInAvailable = false,
                flipperBleAvailable = true,
                flipperUsbConnected = true,
                usbDongleConnected = true,
                wifiHubConfigured = true,
                wiredAudioReady = true,
            ),
        )
        assertEquals(
            IrOutputMode.FLIPPER_USB,
            ExternalIrRouter.resolveActiveMode(
                selected = IrOutputMode.AUTO,
                builtInAvailable = false,
                flipperBleAvailable = false,
                flipperUsbConnected = true,
                usbDongleConnected = true,
                wifiHubConfigured = true,
                wiredAudioReady = true,
            ),
        )
        assertEquals(
            IrOutputMode.USB_DONGLE,
            ExternalIrRouter.resolveActiveMode(
                selected = IrOutputMode.AUTO,
                builtInAvailable = false,
                flipperBleAvailable = false,
                flipperUsbConnected = false,
                usbDongleConnected = true,
                wifiHubConfigured = true,
                wiredAudioReady = true,
            ),
        )
        assertEquals(
            IrOutputMode.WIFI_HUB,
            ExternalIrRouter.resolveActiveMode(
                selected = IrOutputMode.AUTO,
                builtInAvailable = false,
                flipperBleAvailable = false,
                flipperUsbConnected = false,
                usbDongleConnected = false,
                wifiHubConfigured = true,
                wiredAudioReady = true,
            ),
        )
        // Safety invariant: Audio IR must NEVER be auto-selected even when wired headphones/dongle are plugged in.
        assertNull(
            ExternalIrRouter.resolveActiveMode(
                selected = IrOutputMode.AUTO,
                builtInAvailable = false,
                flipperBleAvailable = false,
                flipperUsbConnected = false,
                usbDongleConnected = false,
                wifiHubConfigured = false,
                wiredAudioReady = true,
            ),
        )
        // Explicit opt-in enables Audio IR when wired audio is present.
        assertEquals(
            IrOutputMode.AUDIO_JACK,
            ExternalIrRouter.resolveActiveMode(
                selected = IrOutputMode.AUDIO_JACK,
                builtInAvailable = false,
                flipperBleAvailable = false,
                flipperUsbConnected = false,
                usbDongleConnected = false,
                wifiHubConfigured = false,
                wiredAudioReady = true,
            ),
        )
        assertEquals(IrOutputMode.FLIPPER_BLE, IrOutputMode.fromId("flipper_ble"))
        assertTrue(
            "Flipper Bluetooth must appear before Flipper USB in mode picker order",
            IrOutputMode.entries.indexOf(IrOutputMode.FLIPPER_BLE) < IrOutputMode.entries.indexOf(IrOutputMode.FLIPPER_USB),
        )
    }

    @Test
    fun flipperCliFormatsParsedAndRawCommands() {
        val dummyBurst = IrBurst(38_000, intArrayOf(9000, 4500, 560, 560))
        val parsedNec = IrSignal.Parsed(
            name = "Power",
            protocol = "NECext",
            address = "04 FB 00 00",
            command = "08 F7 00 00",
        )
        assertEquals(
            "ir tx NECext 0xFB04 0xF708",
            FlipperUsbIrTransmitter.formatCliCommand(dummyBurst, parsedNec),
        )

        val unknownProto = IrSignal.Parsed(
            name = "AC",
            protocol = "CustomAC",
            address = "00",
            command = "01",
        )
        assertEquals(
            "ir tx RAW F:38000 DC:33 9000 4500 560 560",
            FlipperUsbIrTransmitter.formatCliCommand(dummyBurst, unknownProto),
        )
        assertEquals(
            "ir tx RAW F:38000 DC:33 9000 4500 560 560",
            FlipperUsbIrTransmitter.formatCliCommand(dummyBurst, null),
        )
    }

    @Test
    fun usbDongleClassifierIdentifiesElkSmartAndTiqiaa() {
        assertEquals(UsbIrDongleKind.ELKSMART, UsbIrDongleTransmitter.classifyDevice(0x045C, 0x0195))
        assertEquals(UsbIrDongleKind.TIQIAA, UsbIrDongleTransmitter.classifyDevice(0x10C4, 0x8468))
        assertEquals(UsbIrDongleKind.TIQIAA, UsbIrDongleTransmitter.classifyDevice(0x045E, 0x8468))
        assertNull(UsbIrDongleTransmitter.classifyDevice(0x0483, 0x5740))
    }

    @Test
    fun elkSmartCodecBitManglesOverflowsAndFramesWithChecksums() {
        // 0x00 reversed = 0x00, inverted = 0xFF
        assertEquals(0xFF, ElkSmartIrCodec.mangleByte(0x00))
        // 0xFF reversed = 0xFF, inverted = 0x00
        assertEquals(0x00, ElkSmartIrCodec.mangleByte(0xFF))
        // 0x80 (1000_0000) reversed = 0x01, inverted = 0xFE
        assertEquals(0xFE, ElkSmartIrCodec.mangleByte(0x80))

        // 9000 us = 2 * 4080 (0xFF, 0xFF) + 840 us (~53 ticks = 0x35)
        val encoded = ElkSmartIrCodec.encodeTimings(intArrayOf(9000, 560))
        assertEquals(0xFF, encoded[0].toInt() and 0xFF)
        assertEquals(0xFF, encoded[1].toInt() and 0xFF)
        assertEquals(53, encoded[2].toInt() and 0xFF)
        assertEquals(35, encoded[3].toInt() and 0xFF)

        // Generate >62 bytes so first frame is 63B (62 data + 1 checksum) and tail is <62B (no checksum).
        val longPattern = IntArray(80) { 560 }
        val frames = ElkSmartIrCodec.encodeFrames(38_000, longPattern)
        assertEquals(2, frames.size)
        assertEquals(63, frames[0].size)
        assertEquals(0xFF, frames[0][0].toInt() and 0xFF)
        assertEquals(0xFF, frames[0][3].toInt() and 0xFF)
        assertEquals(
            ElkSmartIrCodec.chunkChecksum(frames[0], 0, 62),
            frames[0][62],
        )
        assertTrue(frames[1].size < 62)
    }

    @Test
    fun tiqiaaCodecEncodesMarkSpaceRleAndFragments() {
        assertEquals(0, TiqiaaIrCodec.frequencyIndex(38_000))
        assertEquals(30, TiqiaaIrCodec.frequencyIndex(56_000))

        // 9000 us mark = 563 ticks -> 127+127+127+127+55 with MSB=1; 560 us space = 35 ticks with MSB=0
        val pulses = TiqiaaIrCodec.encodePulses(intArrayOf(9000, 560))
        assertEquals(6, pulses.size)
        for (i in 0 until 4) {
            assertEquals(0xFF, pulses[i].toInt() and 0xFF)
        }
        assertEquals(0x80 or 55, pulses[4].toInt() and 0xFF)
        assertEquals(35, pulses[5].toInt() and 0xFF)

        val reports = TiqiaaIrCodec.encodeReports(38_000, IntArray(70) { 560 }, packetId = 7)
        assertTrue(reports.size >= 2)
        assertEquals(0x02, reports[0][0].toInt() and 0xFF)
        assertEquals(7, reports[0][2].toInt() and 0xFF)
        assertEquals(reports.size, reports[0][3].toInt() and 0xFF)
        assertEquals(1, reports[0][4].toInt() and 0xFF)
        assertEquals('S'.code, reports[0][5].toInt() and 0xFF)
        assertEquals('T'.code, reports[0][6].toInt() and 0xFF)
        val last = reports.last()
        assertEquals('E'.code, last[last.size - 2].toInt() and 0xFF)
        assertEquals('N'.code, last[last.size - 1].toInt() and 0xFF)
    }

    @Test
    fun broadLinkProtocolEncodesIrPacketsCryptoAndDiscovery() {
        val ir = BroadLinkProtocol.encodeIrData(intArrayOf(9000, 4500, 560, 560))
        assertEquals(0x26, ir[0].toInt() and 0xFF)
        assertEquals(0x00, ir[1].toInt() and 0xFF)
        val bodyLen = (ir[2].toInt() and 0xFF) or ((ir[3].toInt() and 0xFF) shl 8)
        assertEquals(ir.size - 4, bodyLen)
        // 9000 * 269 / 8192 = 295.5 -> 296 (>255) -> 0x00, 0x01, 0x28
        assertEquals(0x00, ir[4].toInt() and 0xFF)
        assertEquals(0x01, ir[5].toInt() and 0xFF)
        assertEquals(0x28, ir[6].toInt() and 0xFF)
        assertEquals("The last space ends the packet", 18, ir[ir.size - 1].toInt() and 0xFF)

        val rm4Cmd = BroadLinkProtocol.wrapSendCommand(ir, isRm4 = true)
        val rm3Cmd = BroadLinkProtocol.wrapSendCommand(ir, isRm4 = false)
        assertEquals(rm3Cmd.size + 2, rm4Cmd.size)
        assertEquals(0x02, rm4Cmd[2].toInt() and 0xFF)
        assertEquals(0x02, rm3Cmd[0].toInt() and 0xFF)
        assertTrue(BroadLinkProtocol.isRm4DeviceType(0x51DA))
        assertFalse(BroadLinkProtocol.isRm4DeviceType(0x2737))

        // Synthetic auth response round-trip with INITIAL_AES_KEY
        val fakePlain = ByteArray(32)
        byteArrayOf(0x11, 0x22, 0x33, 0x44).copyInto(fakePlain, 0)
        val fakeSessionKey = ByteArray(16) { (0xA0 + it).toByte() }
        fakeSessionKey.copyInto(fakePlain, 4)
        val encrypted = BroadLinkProtocol.aesCbc(fakePlain, BroadLinkProtocol.INITIAL_AES_KEY, encrypt = true)
        val fakeResp = ByteArray(56 + encrypted.size)
        encrypted.copyInto(fakeResp, 56)
        val parsedAuth = BroadLinkProtocol.parseAuthResponse(fakeResp)
        assertNotNull(parsedAuth)
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33, 0x44), parsedAuth!!.first)
        assertArrayEquals(fakeSessionKey, parsedAuth.second)

        // Discovery packet & response parsing
        val probe = BroadLinkProtocol.buildDiscoveryPacket(byteArrayOf(192.toByte(), 168.toByte(), 1, 10), 12345)
        assertEquals(0x30, probe.size)
        assertEquals(0x06, probe[0x26].toInt() and 0xFF)

        val reply = ByteArray(0x44)
        reply[0x26] = 0x07
        reply[0x34] = 0xDA.toByte()
        reply[0x35] = 0x51.toByte()
        // Reversed MAC AA:BB:CC:DD:EE:FF at 0x3A..0x3F
        byteArrayOf(0xFF.toByte(), 0xEE.toByte(), 0xDD.toByte(), 0xCC.toByte(), 0xBB.toByte(), 0xAA.toByte())
            .copyInto(reply, 0x3A)
        val hub = BroadLinkProtocol.parseDiscoveryResponse("192.168.1.50", reply, reply.size)
        assertNotNull(hub)
        assertEquals("AA:BB:CC:DD:EE:FF", hub!!.macHex)
        assertEquals("0x51DA", hub.deviceTypeHex)
        assertTrue(hub.isRm4)
    }

    @Test
    fun tasmotaAndEspHomeFormatPayloads() {
        val burst = IrBurst(38_000, intArrayOf(9000, 4500, 560, 1690))
        val tasmotaUrl = WifiIrHubTransmitter.buildTasmotaRawUrl("192.168.1.40", burst)
        assertEquals(
            "http://192.168.1.40/cm?cmnd=IRSend+38000%2C9000%2C4500%2C560%2C1690",
            tasmotaUrl,
        )
        val burst56k = IrBurst(56_000, intArrayOf(4000, 4000, 500, 2000))
        assertEquals(
            "http://192.168.1.40/cm?cmnd=IRSend+56000%2C4000%2C4000%2C500%2C2000",
            WifiIrHubTransmitter.buildTasmotaRawUrl("192.168.1.40", burst56k),
        )
        assertEquals("http://192.168.1.41/esphome/ir_tx", WifiIrHubTransmitter.buildEspHomeUrl("192.168.1.41"))
        assertEquals(
            "http://192.168.1.41:8080/custom/tx",
            WifiIrHubTransmitter.buildEspHomeUrl("http://192.168.1.41:8080/custom/tx"),
        )
        assertEquals(
            """{"frequency":38000,"raw":[9000,-4500,560,-1690]}""",
            WifiIrHubTransmitter.buildEspHomeJsonBody(burst),
        )

        assertNull(WifiIrHubTransmitter.parseTasmotaError("""{"IRSend":"Done"}"""))
        assertNotNull(WifiIrHubTransmitter.parseTasmotaError("""{"Command":"Error"}"""))
        assertNotNull(WifiIrHubTransmitter.parseTasmotaError("""{"IRSend":"Error"}"""))
        assertNotNull(WifiIrHubTransmitter.parseTasmotaError("""{"Error":"Invalid raw data"}"""))
    }

    @Test
    fun manifestConfiguresCleartextNetworkSecurityForLanHubs() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "Manifest must reference @xml/network_security_config",
            manifest.contains("""android:networkSecurityConfig="@xml/network_security_config""""),
        )
        val netSecFile = File("src/main/res/xml/network_security_config.xml")
        assertTrue("network_security_config.xml must exist", netSecFile.isFile)
        val xml = netSecFile.readText()
        assertTrue(
            "network_security_config.xml must permit cleartext for LAN hubs",
            xml.contains("""cleartextTrafficPermitted="true""""),
        )
    }

    @Test
    fun broadLinkSelectsSiteLocalIpv4AndHandlesSessionKeyAndReplyErrors() = runBlocking {
        val selectedIp = WifiIrHubTransmitter.selectLocalIpv4Address(
            listOf(
                InetAddress.getByName("127.0.0.1"),
                InetAddress.getByName("::1"),
                InetAddress.getByName("169.254.1.5"),
                InetAddress.getByName("192.168.1.25"),
            )
        )
        assertArrayEquals(byteArrayOf(192.toByte(), 168.toByte(), 1, 25), selectedIp)
        val probe = BroadLinkProtocol.buildDiscoveryPacket(selectedIp, 12345)
        // BroadLink expects little-endian IPv4 bytes at 0x18..0x1B.
        assertEquals(25, probe[0x18].toInt() and 0xFF)
        assertEquals(1, probe[0x19].toInt() and 0xFF)
        assertEquals(168, probe[0x1A].toInt() and 0xFF)
        assertEquals(192, probe[0x1B].toInt() and 0xFF)

        assertNull(BroadLinkProtocol.parseReplyErrorCode(ByteArray(0x23)))
        val errReply = ByteArray(0x38).apply {
            this[0x22] = 0xFD.toByte()
            this[0x23] = 0xFF.toByte()
        }
        assertEquals(0xFFFD, BroadLinkProtocol.parseReplyErrorCode(errReply))

        fun buildAuthReply(): ByteArray {
            val plain = ByteArray(32)
            byteArrayOf(0x01, 0x02, 0x03, 0x04).copyInto(plain, 0)
            ByteArray(16) { (0xB0 + it).toByte() }.copyInto(plain, 4)
            val enc = BroadLinkProtocol.aesCbc(plain, BroadLinkProtocol.INITIAL_AES_KEY, encrypt = true)
            return ByteArray(56 + enc.size).also { enc.copyInto(it, 56) }
        }

        val authCount = AtomicInteger(0)
        val dataCount = AtomicInteger(0)
        var failNextDataOnce = false
        val hub = WifiIrHubTransmitter { _, packet, _ ->
            val cmd = (packet[0x26].toInt() and 0xFF) or ((packet[0x27].toInt() and 0xFF) shl 8)
            if (cmd == BroadLinkProtocol.CMD_AUTH) {
                authCount.incrementAndGet()
                buildAuthReply()
            } else {
                dataCount.incrementAndGet()
                if (failNextDataOnce) {
                    failNextDataOnce = false
                    errReply
                } else {
                    ByteArray(0x38)
                }
            }
        }
        val burst = IrBurst(38_000, intArrayOf(9000, 4500, 560, 560))
        val cfgA = WifiHubConfig(WifiHubType.BROADLINK, "192.168.1.50", "AA:BB:CC:DD:EE:01", "0x51DA")
        assertTrue(hub.transmit(cfgA, burst).isSuccess)
        assertEquals(1, authCount.get())

        // Cached session reused for same (host, mac, deviceType)
        assertTrue(hub.transmit(cfgA, burst).isSuccess)
        assertEquals(1, authCount.get())

        // Changing MAC or deviceType invalidates session cache key
        val cfgDifferentMac = cfgA.copy(macHex = "AA:BB:CC:DD:EE:02")
        assertTrue(hub.transmit(cfgDifferentMac, burst).isSuccess)
        assertEquals(2, authCount.get())

        // Non-zero error on cached session clears cache and re-authenticates once
        failNextDataOnce = true
        assertTrue(hub.transmit(cfgDifferentMac, burst).isSuccess)
        assertEquals(3, authCount.get())
    }

    @Test
    fun elkSmartAndTiqiaaValidateLimitsAndMonotonicPacketIds() {
        // Oversized ElkSmart payload (> 0xFFFF encoded bytes) must fail cleanly rather than truncating header length
        val hugeElkPattern = IntArray(70_000) { 560 }
        val elkFailed = runCatching { ElkSmartIrCodec.encodeFrames(38_000, hugeElkPattern) }.isFailure
        assertTrue("Oversized ElkSmart payload must throw instead of truncating", elkFailed)

        // Tiqiaa initReport packetId must be allocated strictly before data frames
        val counter = AtomicInteger(10)
        val (initReport, dataReports) = TiqiaaIrCodec.buildSessionReports(
            frequencyHz = 38_000,
            patternUs = intArrayOf(9000, 4500, 560, 560),
            allocatePacketId = { counter.getAndIncrement() },
        )
        assertEquals(10, initReport[2].toInt() and 0xFF)
        assertEquals(11, dataReports.first()[2].toInt() and 0xFF)

        // Tiqiaa payload exceeding 255 fragments must fail cleanly
        val hugeTiqiaaPattern = IntArray(15_000) { 560 }
        val tiqiaaFailed = runCatching { TiqiaaIrCodec.encodeReports(38_000, hugeTiqiaaPattern) }.isFailure
        assertTrue("Tiqiaa >255 fragments must throw cleanly", tiqiaaFailed)
    }

    @Test
    fun flipperUsbValidatesDescriptorRawLimitCliErrorsAndStrictHex() {
        assertTrue(FlipperUsbIrTransmitter.isFlipperDevice(0x0483, 0x5740, "Flipper Zero", "Flipper Devices Inc."))
        assertTrue(FlipperUsbIrTransmitter.isFlipperDevice(0x0483, 0x5740, "Virtual COM", "Flipper Devices"))
        assertFalse(FlipperUsbIrTransmitter.isFlipperDevice(0x0483, 0x5740, "STM32 Virtual ComPort", "STMicroelectronics"))
        assertFalse(FlipperUsbIrTransmitter.isFlipperDevice(0x0483, 0x5740, null, null))

        val okBurst = IrBurst(38_000, IntArray(512) { 560 })
        val tooLongBurst = IrBurst(38_000, IntArray(513) { 560 })
        assertNull(FlipperUsbIrTransmitter.validateCliCommand("ir tx RAW F:38000 DC:33 560", okBurst))
        assertNotNull(FlipperUsbIrTransmitter.validateCliCommand("ir tx RAW F:38000 DC:33 560", tooLongBurst))

        // A frame sent twice fits the CLI limit as one copy. Daikin sends three different frames and has no shorter form.
        val on = com.ez.flipperremote.ac.AcState(power = true)
        val mitsubishi = com.ez.flipperremote.ac.StatefulAcEncoder.encode(com.ez.flipperremote.ac.AcProtocolFamily.MITSUBISHI, on)
        val single = FlipperUsbIrTransmitter.fitRawLimit(mitsubishi)
        assertArrayEquals(mitsubishi.patternUs.copyOf(292), single.patternUs)
        assertNull(FlipperUsbIrTransmitter.validateCliCommand("ir tx RAW F:38000 DC:33 560", single))
        val daikin = com.ez.flipperremote.ac.StatefulAcEncoder.encode(com.ez.flipperremote.ac.AcProtocolFamily.DAIKIN, on)
        assertEquals(daikin, FlipperUsbIrTransmitter.fitRawLimit(daikin))
        assertEquals(okBurst, FlipperUsbIrTransmitter.fitRawLimit(okBurst))

        assertNotNull(FlipperUsbIrTransmitter.detectCliError("Usage: ir tx <protocol> <address> <command>"))
        assertEquals(
            "Wrong arguments.",
            FlipperUsbIrTransmitter.detectCliError(">: ir tx raw F:38000 DC:0.33 560\r\nWrong arguments.\r\nUsage:\r\n"),
        )
        assertEquals(
            "INFRARED is busy. Exiting.",
            FlipperUsbIrTransmitter.detectCliError("INFRARED is busy. Exiting.\r\n>: "),
        )
        assertEquals(
            "Other application is running, close it first",
            FlipperUsbIrTransmitter.detectCliError("Other application is running, close it first\r\n>: "),
        )
        assertNotNull(FlipperUsbIrTransmitter.detectCliError("Error: invalid argument"))
        assertNotNull(FlipperUsbIrTransmitter.detectCliError("IR transmit failed"))
        assertNull(FlipperUsbIrTransmitter.detectCliError(">: ir tx NEC 0x04 0x08\r\n>: "))

        // 0x-prefixed or malformed hex must NOT be mangled into invalid parsed CLI args
        val badHexSignal = IrSignal.Parsed("Power", "NEC", "0x04 00 00 00", "ZZ 00 00 00")
        val cmd = FlipperUsbIrTransmitter.formatCliCommand(IrBurst(38_000, intArrayOf(9000, 4500)), badHexSignal)
        assertTrue("Expected fallback to ir tx RAW on malformed hex, got: $cmd", cmd.startsWith("ir tx RAW "))
    }

    /**
     * The firmware reads raw sends with `sscanf(str, "RAW F:%9s DC:%9s")` and parses both values as whole decimal
     * numbers, then rejects a duty cycle of 0 (infrared_cli.c, same in 0.99.1, 1.0.1 and 1.4.3).
     */
    @Test
    fun flipperUsbRawCommandMatchesFirmwareGrammar() {
        val grammar = Regex("""ir tx RAW F:(\d{1,9}) DC:(\d{1,9})((?: \d+)+)""")
        val burst = IrBurst(38_000, intArrayOf(9000, 4500, 560, 10000))
        for ((duty, expected) in listOf("0.330000" to 33, "0.5" to 50, "0.29" to 29, "" to 33, "1.0" to 33)) {
            val cmd = FlipperUsbIrTransmitter.formatCliCommand(burst, IrSignal.Raw("Key", "38000", duty, ""))
            val match = grammar.matchEntire(cmd)
            assertNotNull("Firmware rejects: $cmd", match)
            assertEquals("38000", match!!.groupValues[1])
            assertEquals(expected, match.groupValues[2].toInt())
            assertEquals("9000 4500 560 10000", match.groupValues[3].trim())
        }
    }

    /** Models the Flipper shell: two 192-byte pipes, and it stops reading input once its echo has nowhere to go. */
    private class EchoingShell(private val pipeBytes: Int = 192) {
        val received = StringBuilder()
        private val rx = ArrayDeque<Byte>()
        private var pendingEcho = 0

        private fun run() {
            while (rx.isNotEmpty() && pendingEcho < pipeBytes) {
                received.append(rx.removeFirst().toInt().toChar())
                pendingEcho++
            }
        }

        fun write(chunk: ByteArray): Int {
            run()
            if (rx.size + chunk.size > pipeBytes) return -1
            chunk.forEach(rx::addLast)
            run()
            return chunk.size
        }

        fun readEcho(): Int {
            val echoed = pendingEcho
            pendingEcho = 0
            run()
            return echoed
        }
    }

    @Test
    fun flipperUsbDrainsShellEchoSoLongRawCommandsDoNotStall() {
        val on = com.ez.flipperremote.ac.AcState(power = true)
        val burst = com.ez.flipperremote.ac.StatefulAcEncoder.encode(com.ez.flipperremote.ac.AcProtocolFamily.PANASONIC, on)
        val command = FlipperUsbIrTransmitter.formatCliCommand(burst) + "\r\n"
        val payload = command.toByteArray()

        val undrained = EchoingShell()
        val stalledAt = FlipperUsbIrTransmitter.writeDrainingEcho(payload, 64, undrained::write) { 0 }
        assertTrue("The shell model must stall without echo reads", stalledAt.writtenBytes < payload.size)

        val shell = EchoingShell()
        val result = FlipperUsbIrTransmitter.writeDrainingEcho(payload, 64, shell::write, shell::readEcho)
        assertEquals(payload.size, result.writtenBytes)
        assertTrue("Expected echo bytes to be drained during multi-chunk write", result.drainedBytes > 0)
        do { val echoed = shell.readEcho() } while (echoed > 0)
        assertEquals(command, shell.received.toString())
    }

    @Test
    fun flipperUsbDoesNotDrainCliReplyAfterCrAndDetectsPromptWithDrainedEcho() {
        // 61-char command wrapped in "\r\n...\r\n" has length 65 (65 % 64 == 1): chunk 1 ends right on '\r'.
        val command = "ir tx RAW F:38000 DC:33 9000 4500 560 560 560 560 560 560 560"
        val payload = "\r\n$command\r\n".toByteArray()
        assertEquals(65, payload.size)

        val replyBuffer = StringBuilder()
        var drainCallsAfterCr = 0
        var crSent = false
        val result = FlipperUsbIrTransmitter.writeDrainingEcho(
            payload = payload,
            maxChunk = 64,
            write = { chunk ->
                if (!crSent && chunk.last() == '\r'.code.toByte()) {
                    crSent = true
                    replyBuffer.append("Wrong arguments.\r\nUsage:\r\n>: ")
                }
                chunk.size
            },
            drainEcho = {
                if (crSent) {
                    drainCallsAfterCr++
                    val n = replyBuffer.length
                    replyBuffer.setLength(0)
                    n
                } else {
                    0
                }
            },
        )
        assertEquals(payload.size, result.writtenBytes)
        assertEquals(0, drainCallsAfterCr)
        assertEquals("Wrong arguments.", FlipperUsbIrTransmitter.detectCliError(replyBuffer.toString()))

        // Multi-chunk prompt completion accounts for echo already drained during writeDrainingEcho.
        assertTrue(
            FlipperUsbIrTransmitter.isReplyComplete(
                reply = " 560 560\r\n>: ",
                drainedEchoBytes = 1200,
                commandLength = 1205,
            ),
        )
        // Single-chunk command must not stop on the leading prompt before the command finishes.
        assertFalse(FlipperUsbIrTransmitter.isReplyComplete("\r\n>: ", drainedEchoBytes = 0, commandLength = 17))
        assertFalse(FlipperUsbIrTransmitter.isReplyComplete("\r\n>: ir tx NEC 0x4 0x8", drainedEchoBytes = 0, commandLength = 17))
        assertTrue(FlipperUsbIrTransmitter.isReplyComplete("\r\n>: ir tx NEC 0x4 0x8\r\n>: ", drainedEchoBytes = 0, commandLength = 17))
    }

    /** Android sends Bluetooth device broadcasts from the Bluetooth app's UID, which non-exported receivers never get. */
    @Test
    fun externalRouterReceivesBluetoothBroadcasts() {
        val src = File("src/main/java/com/ez/flipperremote/ir/external/ExternalIrRouter.kt").readText()
        val body = src.substringAfter("private fun registerUsbReceiver()").substringBefore("companion object")
        val registrations = body.split("ContextCompat.registerReceiver(").drop(1).map { it.substringBefore(")") }
        assertEquals(2, registrations.size)
        val bluetooth = registrations.single { it.contains("bluetoothFilter") }
        assertTrue(bluetooth.contains("ContextCompat.RECEIVER_EXPORTED"))
        val own = registrations.single { !it.contains("bluetoothFilter") }
        assertTrue("The permission reply must stay private", own.contains("ContextCompat.RECEIVER_NOT_EXPORTED"))
        val bluetoothActions = body.substringAfter("val bluetoothFilter").substringBefore("runCatching")
        for (action in listOf("ACTION_STATE_CHANGED", "ACTION_ACL_CONNECTED", "ACTION_ACL_DISCONNECTED", "ACTION_BOND_STATE_CHANGED")) {
            assertTrue(action, bluetoothActions.contains(action))
        }
        assertFalse(bluetoothActions.contains("actionUsbIrPermission"))
        assertTrue("Partial registration failure must unregister first receiver", body.contains("if (usbRegistered)"))
        assertTrue("Partial registration failure must call unregisterReceiver", body.contains("unregisterReceiver(usbEventsReceiver)"))
    }

    @Test
    fun externalRouterAutoModeRespectsUsbPermissionAndSelectionTarget() {
        // Unpermitted Flipper USB must not shadow configured Wi-Fi hub
        assertEquals(
            IrOutputMode.WIFI_HUB,
            ExternalIrRouter.resolveActiveMode(
                selected = IrOutputMode.AUTO,
                builtInAvailable = false,
                flipperUsbConnected = true,
                usbDongleConnected = true,
                wifiHubConfigured = true,
                wiredAudioReady = false,
                flipperUsbPermitted = false,
                usbDonglePermitted = false,
            ),
        )
        assertEquals(
            IrOutputMode.USB_DONGLE,
            ExternalIrRouter.resolveActiveMode(
                selected = IrOutputMode.AUTO,
                builtInAvailable = false,
                flipperUsbConnected = true,
                usbDongleConnected = true,
                wifiHubConfigured = true,
                wiredAudioReady = false,
                flipperUsbPermitted = false,
                usbDonglePermitted = true,
            ),
        )
        // Permission target selection respects selectedMode and unpermitted fallback
        assertEquals(
            "dongle",
            ExternalIrRouter.selectUsbPermissionTarget(
                selected = IrOutputMode.USB_DONGLE,
                flipperUsb = "flipper",
                usbDongle = "dongle",
                hasPermission = { false },
            ),
        )
        assertEquals(
            "dongle",
            ExternalIrRouter.selectUsbPermissionTarget(
                selected = IrOutputMode.AUTO,
                flipperUsb = "flipper",
                usbDongle = "dongle",
                hasPermission = { it == "flipper" },
            ),
        )
    }

    @Test
    fun phoneIrStartContinuousProtectsFirstBurstAndSupportsTokenAndFailureCallback() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val completedNames = CopyOnWriteArrayList<String>()

        val backend = object : IrOutputBackend {
            override val isExternalAvailable: Boolean = true
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean = true
            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> {
                if (signal?.name == "QuickTap") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
                completedNames.add(signal?.name ?: "repeat")
                return Result.success(Unit)
            }
        }
        val tx = PhoneIrTransmitter.createForTesting(externalBackend = backend)
        val quickSig = IrSignal.Parsed("QuickTap", "NEC", "04 00 00 00", "08 00 00 00")
        val quickJob = tx.startContinuous(this, quickSig)
        firstStarted.await()
        // Cancel immediately while first burst is in-flight; NonCancellable lets first burst finish cleanly
        tx.stopContinuous(quickJob)
        releaseFirst.complete(Unit)
        quickJob.join()
        assertEquals(listOf("QuickTap"), completedNames.toList())
        assertEquals(1L, tx.txPulseCount.value)

        // Token cancellation of press1 must NOT cancel overlapping press2
        val press2Started = CompletableDeferred<Unit>()
        val press2Backend = object : IrOutputBackend {
            override val isExternalAvailable: Boolean = true
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean = true
            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> {
                if (signal?.name == "Second") press2Started.complete(Unit)
                delay(15L)
                return Result.success(Unit)
            }
        }
        val tx2 = PhoneIrTransmitter.createForTesting(externalBackend = press2Backend)
        val job1 = tx2.startContinuous(this, IrSignal.Parsed("First", "NEC", "04 00 00 00", "01 00 00 00"))
        val job2 = tx2.startContinuous(this, IrSignal.Parsed("Second", "NEC", "04 00 00 00", "02 00 00 00"))
        press2Started.await()
        tx2.stopContinuous(job1)
        assertTrue("Stopping superseded token must not cancel newer press", job2.isActive)
        tx2.stopContinuous(job2)
        job2.join()

        // First-burst failure must invoke onFailure
        val failureBackend = object : IrOutputBackend {
            override val isExternalAvailable: Boolean = true
            override fun shouldHandleTransmit(hasBuiltInIr: Boolean): Boolean = true
            override suspend fun transmit(burst: IrBurst, signal: IrSignal?): Result<Unit> =
                Result.failure(IllegalStateException("hub offline"))
        }
        val txFail = PhoneIrTransmitter.createForTesting(externalBackend = failureBackend)
        val reported = CompletableDeferred<String>()
        val failJob = txFail.startContinuous(
            scope = this,
            signal = IrSignal.Parsed("Power", "NEC", "04 00 00 00", "08 00 00 00"),
            onFailure = { reported.complete(it.message.orEmpty()) },
        )
        failJob.join()
        assertEquals("hub offline", reported.await())
    }

    @Test
    fun audioIrSynthesizerRejectsExcessiveDuration() {
        val tooLong = IntArray(60) { 100_000 } // 6 seconds > 5s cap
        val failed = runCatching {
            AudioIrSynthesizer.synthesizeStereoPcm(38_000, tooLong, sampleRateHz = 48_000)
        }.isFailure
        assertTrue("Audio synthesizer must reject >5s bursts", failed)
    }

    @Test
    fun audioIrSynthesizerGeneratesInvertedStereoMarksAndSilentSpaces() {
        val pcm = AudioIrSynthesizer.synthesizeStereoPcm(
            frequencyHz = 38_000,
            patternUs = intArrayOf(1_000, 1_000),
            sampleRateHz = 48_000,
        )
        // 2 ms at 48 kHz = 96 frames = 192 interleaved shorts
        assertEquals(192, pcm.size)

        // First half (mark): L and R must be anti-phase (L == -R) with non-zero carrier energy
        var maxMarkAmplitude = 0
        for (f in 0 until 48) {
            val l = pcm[f * 2].toInt()
            val r = pcm[f * 2 + 1].toInt()
            assertEquals(-l, r)
            if (abs(l) > maxMarkAmplitude) maxMarkAmplitude = abs(l)
        }
        assertTrue(maxMarkAmplitude > 20_000)

        // Second half (space): completely silent
        for (f in 48 until 96) {
            assertEquals(0, pcm[f * 2].toInt())
            assertEquals(0, pcm[f * 2 + 1].toInt())
        }
    }

    @Test
    fun flipperBleFallbackOrderPrefersPermittedUsbThenDongleThenWifi() {
        assertEquals(
            IrOutputMode.FLIPPER_USB,
            ExternalIrRouter.resolveAutoFallbackAfterBleFailure(
                IrTransportStatus(
                    flipperBleName = "Flipper Anon",
                    flipperBleAddress = "AA:BB:CC:DD:EE:FF",
                    flipperUsbName = "Flipper Zero",
                    flipperUsbHasPermission = true,
                    usbDongleName = "ElkSmart",
                    usbDongleHasPermission = true,
                    wifiHub = WifiHubConfig(WifiHubType.TASMOTA, "192.168.1.50"),
                ),
            ),
        )
        assertEquals(
            IrOutputMode.USB_DONGLE,
            ExternalIrRouter.resolveAutoFallbackAfterBleFailure(
                IrTransportStatus(
                    flipperUsbName = "Flipper Zero",
                    flipperUsbHasPermission = false,
                    usbDongleName = "ElkSmart",
                    usbDongleHasPermission = true,
                    wifiHub = WifiHubConfig(WifiHubType.TASMOTA, "192.168.1.50"),
                ),
            ),
        )
        assertEquals(
            IrOutputMode.WIFI_HUB,
            ExternalIrRouter.resolveAutoFallbackAfterBleFailure(
                IrTransportStatus(
                    flipperUsbName = "Flipper Zero",
                    flipperUsbHasPermission = false,
                    wifiHub = WifiHubConfig(WifiHubType.TASMOTA, "192.168.1.50"),
                ),
            ),
        )
        assertEquals(
            IrOutputMode.FLIPPER_USB,
            ExternalIrRouter.resolveAutoFallbackAfterBleFailure(
                IrTransportStatus(
                    flipperUsbName = "Flipper Zero",
                    flipperUsbHasPermission = false,
                ),
            ),
        )
        assertNull(ExternalIrRouter.resolveAutoFallbackAfterBleFailure(IrTransportStatus()))
    }

    @Test
    fun flipperBleRpcCodecFramesDecodesAndFormatsIrPayloads() {
        // Multi-chunk storage write sets has_next on all frames except the final one.
        val payload = ByteArray(1100) { (it % 251).toByte() }
        val writeFrames = FlipperBleRpcCodec.encodeStorageWriteRequests(
            commandId = 7,
            path = "/ext/infrared/.raypad_tx.ir",
            data = payload,
            chunkSize = 512,
        )
        assertEquals(3, writeFrames.size)
        val decodedFirst = FlipperBleRpcCodec.decodeResponse(writeFrames[0])!!
        val decodedLast = FlipperBleRpcCodec.decodeResponse(writeFrames[2])!!
        assertEquals(7, decodedFirst.commandId)
        assertTrue(decodedFirst.hasNext)
        assertEquals(7, decodedLast.commandId)
        assertFalse(decodedLast.hasNext)

        // App lifecycle + button press requests carry expected command_id and protobuf field tags.
        val startReq = FlipperBleRpcCodec.encodeAppStartRequest(commandId = 12, name = "Infrared", args = "RPC")
        assertEquals(12, FlipperBleRpcCodec.decodeResponse(startReq)?.commandId)
        assertTrue(String(startReq, Charsets.UTF_8).contains("Infrared"))
        assertTrue(String(startReq, Charsets.UTF_8).contains("RPC"))

        val loadReq = FlipperBleRpcCodec.encodeAppLoadFileRequest(commandId = 13, path = "/ext/infrared/.raypad_tx.ir")
        assertEquals(13, FlipperBleRpcCodec.decodeResponse(loadReq)?.commandId)
        assertTrue(String(loadReq, Charsets.UTF_8).contains("/ext/infrared/.raypad_tx.ir"))

        val pressRelReq = FlipperBleRpcCodec.encodeAppButtonPressReleaseRequest(commandId = 14, args = "Tx", index = 0)
        assertEquals(14, FlipperBleRpcCodec.decodeResponse(pressRelReq)?.commandId)
        assertTrue(String(pressRelReq, Charsets.UTF_8).contains("Tx"))

        // Decode unsolicited AppStateResponse (field 58 -> varint tag (58<<3)|2 = 466 = 0xD2 0x03, len=2, field1=1).
        val appStartedPb = byteArrayOf(0xD2.toByte(), 0x03, 0x02, 0x08, 0x01)
        val appStartedResp = FlipperBleRpcCodec.decodeResponse(appStartedPb)!!
        assertEquals(0, appStartedResp.commandId)
        assertEquals(FlipperBleRpcCodec.STATUS_OK, appStartedResp.status)
        assertEquals(FlipperBleRpcCodec.APP_STATE_STARTED, appStartedResp.appState)

        // Decode command error response: command_id=9, command_status=17 (ERROR_APP_SYSTEM_LOCKED).
        val lockedPb = byteArrayOf(0x08, 0x09, 0x10, 0x11)
        val lockedResp = FlipperBleRpcCodec.decodeResponse(lockedPb)!!
        assertEquals(9, lockedResp.commandId)
        assertEquals(FlipperBleRpcCodec.STATUS_ERROR_APP_SYSTEM_LOCKED, lockedResp.status)

        // Incremental frame decoder reassembles 1-byte fragments across multiple back-to-back frames.
        val stream = FlipperBleRpcCodec.frameMessage(appStartedPb) + FlipperBleRpcCodec.frameMessage(lockedPb)
        val decoder = FlipperRpcFrameDecoder()
        val collected = mutableListOf<ByteArray>()
        for (b in stream) {
            collected.addAll(decoder.feed(byteArrayOf(b)))
        }
        assertEquals(2, collected.size)
        assertArrayEquals(appStartedPb, collected[0])
        assertArrayEquals(lockedPb, collected[1])

        // Oversized length prefix is rejected instead of allocating unbounded memory.
        val hugePrefix = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x7F)
        assertTrue(runCatching { FlipperRpcFrameDecoder(maxFrameBytes = 1024).feed(hugePrefix) }.isFailure)

        // .ir payload formatting emits native parsed Flipper format and raw fallback.
        val dummyBurst = IrBurst(38_000, intArrayOf(9000, 4500, 560, 560))
        val parsedIr = FlipperBleRpcCodec.formatIrFilePayload(
            dummyBurst,
            IrSignal.Parsed("Power", "NECext", "04 FB 00 00", "08 F7 00 00"),
        )
        assertTrue(parsedIr.contains("Filetype: IR signals file"))
        assertTrue(parsedIr.contains("name: Tx"))
        assertTrue(parsedIr.contains("type: parsed"))
        assertTrue(parsedIr.contains("protocol: NECext"))
        assertTrue(parsedIr.contains("address: 04 FB 00 00"))
        assertTrue(parsedIr.contains("command: 08 F7 00 00"))

        val rawIr = FlipperBleRpcCodec.formatIrFilePayload(dummyBurst, null)
        assertTrue(rawIr.contains("name: Tx"))
        assertTrue(rawIr.contains("type: raw"))
        assertTrue(rawIr.contains("frequency: 38000"))
        assertTrue(rawIr.contains("data: 9000 4500 560 560"))
    }

    @Test
    fun flipperBleHelpersValidateNamesFlowControlAndTransportStatus() {
        assertTrue(FlipperBleIrTransmitter.isFlipperDeviceName("Flipper Anon"))
        assertTrue(FlipperBleIrTransmitter.isFlipperDeviceName("flipper zero"))
        assertFalse(FlipperBleIrTransmitter.isFlipperDeviceName("Control Anon"))
        assertFalse(FlipperBleIrTransmitter.isFlipperDeviceName("Pixel Buds"))
        assertFalse(FlipperBleIrTransmitter.isFlipperDeviceName(null))

        // Flipper serial_service.c writes 4-byte big-endian uint32 buffer budget (e.g. 1024 = 0x00000400).
        assertEquals(
            1024,
            FlipperBleIrTransmitter.parseOverflowBufferSize(byteArrayOf(0x00, 0x00, 0x04, 0x00)),
        )
        assertNull(FlipperBleIrTransmitter.parseOverflowBufferSize(byteArrayOf(0x04, 0x00)))
        assertNull(FlipperBleIrTransmitter.parseOverflowBufferSize(null))

        val autoBleStatus = IrTransportStatus(
            selectedMode = IrOutputMode.AUTO,
            resolvedMode = IrOutputMode.FLIPPER_BLE,
            flipperBleName = "Flipper Anon",
            flipperBleAddress = "AA:BB:CC:DD:EE:FF",
            flipperBleConnected = true,
            flipperBleHasPermission = true,
            bluetoothEnabled = true,
        )
        assertEquals("Auto · Flipper Anon", autoBleStatus.activeSummary)
        assertTrue(autoBleStatus.isModeDetected(IrOutputMode.FLIPPER_BLE))

        val noPermStatus = IrTransportStatus(
            selectedMode = IrOutputMode.FLIPPER_BLE,
            flipperBleHasPermission = false,
            bluetoothEnabled = true,
        )
        assertEquals("Bluetooth permission needed", noPermStatus.activeSummary)
        assertFalse(noPermStatus.isModeDetected(IrOutputMode.FLIPPER_BLE))
    }

    @Test
    fun initialLoadingStatusPreservesSavedSelectionAndWifiHubBeforeProbe() {
        val hub = WifiHubConfig(type = WifiHubType.TASMOTA, host = "192.168.1.42")
        val initial = ExternalIrRouter.createInitialLoadingStatus(
            selectedMode = IrOutputMode.WIFI_HUB,
            wifiHub = hub,
        )
        assertFalse(initial.isLoaded)
        assertEquals(IrOutputMode.WIFI_HUB, initial.selectedMode)
        assertEquals(hub, initial.wifiHub)
        assertNull(initial.resolvedMode)
        assertFalse(initial.isActiveReady)
        assertEquals("Checking", initial.activeSummary)
        assertEquals("Checking", com.ez.flipperremote.ui.irOutputStatusLabel(initial))
    }

    @Test
    fun unpermittedUsbOutputIsNotReadyUntilPermissionGranted() {
        val unpermittedFlipper = IrTransportStatus(
            selectedMode = IrOutputMode.FLIPPER_USB,
            resolvedMode = IrOutputMode.FLIPPER_USB,
            flipperUsbName = "Flipper Zero",
            flipperUsbHasPermission = false,
            isLoaded = true,
        )
        assertTrue(unpermittedFlipper.needsUsbPermissionForActive)
        assertFalse(unpermittedFlipper.isActiveReady)
        assertTrue(unpermittedFlipper.isModeDetected(IrOutputMode.FLIPPER_USB))
        assertFalse(unpermittedFlipper.isModeReady(IrOutputMode.FLIPPER_USB))
        assertEquals("Permission needed", com.ez.flipperremote.ui.irOutputStatusLabel(unpermittedFlipper))
        assertEquals("USB permission needed", unpermittedFlipper.activeSummary)

        val unpermittedDongleAuto = IrTransportStatus(
            selectedMode = IrOutputMode.AUTO,
            resolvedMode = IrOutputMode.USB_DONGLE,
            usbDongleName = "ElkSmart IR",
            usbDongleHasPermission = false,
            isLoaded = true,
        )
        assertTrue(unpermittedDongleAuto.needsUsbPermissionForActive)
        assertFalse(unpermittedDongleAuto.isActiveReady)
        assertFalse(unpermittedDongleAuto.isModeReady(IrOutputMode.AUTO))
        assertFalse(unpermittedDongleAuto.isModeReady(IrOutputMode.USB_DONGLE))
        assertEquals("Permission needed", com.ez.flipperremote.ui.irOutputStatusLabel(unpermittedDongleAuto))

        val permittedFlipper = unpermittedFlipper.copy(flipperUsbHasPermission = true)
        assertFalse(permittedFlipper.needsUsbPermissionForActive)
        assertTrue(permittedFlipper.isActiveReady)
        assertTrue(permittedFlipper.isModeReady(IrOutputMode.FLIPPER_USB))
        assertEquals("Flipper Zero", com.ez.flipperremote.ui.irOutputStatusLabel(permittedFlipper))
    }
}
