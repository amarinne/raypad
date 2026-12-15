package com.ez.flipperremote.ir.external

import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrFileCodec
import com.ez.flipperremote.ir.IrProtocolEncoder
import com.ez.flipperremote.ir.IrSignal
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

internal data class FlipperRpcResponse(
    val commandId: Int,
    val status: Int,
    val hasNext: Boolean,
    val appState: Int? = null,
    val errorText: String? = null,
)

/**
 * Flipper Zero Protobuf RPC wire encoder/decoder (`PB.Main` over length-delimited frames).
 * Wire tags match `flipperzero-protobuf` (`flipper.proto`, `storage.proto`, `application.proto`).
 */
internal object FlipperBleRpcCodec {
    const val STATUS_OK = 0
    const val STATUS_ERROR = 1
    const val STATUS_ERROR_DECODE = 2
    const val STATUS_ERROR_NOT_IMPLEMENTED = 3
    const val STATUS_ERROR_BUSY = 4
    const val STATUS_ERROR_STORAGE_NOT_READY = 5
    const val STATUS_ERROR_STORAGE_EXIST = 6
    const val STATUS_ERROR_STORAGE_NOT_EXIST = 7
    const val STATUS_ERROR_APP_CANT_START = 16
    const val STATUS_ERROR_APP_SYSTEM_LOCKED = 17
    const val STATUS_ERROR_APP_NOT_RUNNING = 21
    const val STATUS_ERROR_APP_CMD_ERROR = 22

    const val APP_STATE_CLOSED = 0
    const val APP_STATE_STARTED = 1

    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_LENGTH_DELIMITED = 2
    const val WIRE_FIXED32 = 5

    // PB.Main field numbers (flipper.proto)
    private const val FIELD_MAIN_COMMAND_ID = 1
    private const val FIELD_MAIN_COMMAND_STATUS = 2
    private const val FIELD_MAIN_HAS_NEXT = 3
    private const val FIELD_MAIN_PING_REQUEST = 5
    private const val FIELD_MAIN_STORAGE_WRITE_REQUEST = 11
    private const val FIELD_MAIN_STORAGE_MKDIR_REQUEST = 13
    private const val FIELD_MAIN_APP_START_REQUEST = 16
    private const val FIELD_MAIN_APP_EXIT_REQUEST = 47
    private const val FIELD_MAIN_APP_LOAD_FILE_REQUEST = 48
    private const val FIELD_MAIN_APP_BUTTON_PRESS_REQUEST = 49
    private const val FIELD_MAIN_APP_BUTTON_RELEASE_REQUEST = 50
    private const val FIELD_MAIN_APP_STATE_RESPONSE = 58
    private const val FIELD_MAIN_APP_GET_ERROR_REQUEST = 63
    private const val FIELD_MAIN_APP_GET_ERROR_RESPONSE = 64
    private const val FIELD_MAIN_APP_BUTTON_PRESS_RELEASE_REQUEST = 75

    private const val WRITE_CHUNK_BYTES = 512
    const val TX_BUTTON_NAME = "Tx"

    private val FLIPPER_PARSED_PROTOCOLS = listOf(
        "NEC", "NECext", "NEC42", "NEC42ext",
        "Samsung32", "RC6", "RC5", "RC5X",
        "SIRC", "SIRC15", "SIRC20",
        "Kaseikyo", "RCA", "Pioneer",
    )

    fun frameMessage(messageBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(messageBytes.size + 5)
        writeVarint32(out, messageBytes.size)
        out.write(messageBytes)
        return out.toByteArray()
    }

    fun encodePingRequest(commandId: Int, data: ByteArray = byteArrayOf()): ByteArray {
        val ping = ByteArrayOutputStream().apply {
            if (data.isNotEmpty()) writeBytesField(this, 1, data)
        }.toByteArray()
        return encodeMain(commandId = commandId, contentField = FIELD_MAIN_PING_REQUEST, contentBytes = ping)
    }

    fun encodeStorageMkdirRequest(commandId: Int, path: String): ByteArray {
        val body = ByteArrayOutputStream().apply {
            writeStringField(this, 1, path)
        }.toByteArray()
        return encodeMain(commandId = commandId, contentField = FIELD_MAIN_STORAGE_MKDIR_REQUEST, contentBytes = body)
    }

    fun encodeStorageWriteRequests(
        commandId: Int,
        path: String,
        data: ByteArray,
        chunkSize: Int = WRITE_CHUNK_BYTES,
    ): List<ByteArray> {
        val safeChunk = chunkSize.coerceAtLeast(32)
        if (data.isEmpty()) {
            val fileMsg = ByteArrayOutputStream().toByteArray()
            val req = ByteArrayOutputStream().apply {
                writeStringField(this, 1, path)
                writeBytesField(this, 2, fileMsg)
            }.toByteArray()
            return listOf(
                encodeMain(
                    commandId = commandId,
                    hasNext = false,
                    contentField = FIELD_MAIN_STORAGE_WRITE_REQUEST,
                    contentBytes = req,
                )
            )
        }
        val frames = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + safeChunk, data.size)
            val chunk = data.copyOfRange(offset, end)
            val hasNext = end < data.size
            val fileMsg = ByteArrayOutputStream().apply {
                writeBytesField(this, 4, chunk)
            }.toByteArray()
            val req = ByteArrayOutputStream().apply {
                writeStringField(this, 1, path)
                writeBytesField(this, 2, fileMsg)
            }.toByteArray()
            frames.add(
                encodeMain(
                    commandId = commandId,
                    hasNext = hasNext,
                    contentField = FIELD_MAIN_STORAGE_WRITE_REQUEST,
                    contentBytes = req,
                )
            )
            offset = end
        }
        return frames
    }

    fun encodeAppStartRequest(commandId: Int, name: String, args: String = "RPC"): ByteArray {
        val body = ByteArrayOutputStream().apply {
            writeStringField(this, 1, name)
            writeStringField(this, 2, args)
        }.toByteArray()
        return encodeMain(commandId = commandId, contentField = FIELD_MAIN_APP_START_REQUEST, contentBytes = body)
    }

    fun encodeAppLoadFileRequest(commandId: Int, path: String): ByteArray {
        val body = ByteArrayOutputStream().apply {
            writeStringField(this, 1, path)
        }.toByteArray()
        return encodeMain(commandId = commandId, contentField = FIELD_MAIN_APP_LOAD_FILE_REQUEST, contentBytes = body)
    }

    fun encodeAppButtonPressReleaseRequest(commandId: Int, args: String, index: Int = 0): ByteArray {
        val body = ByteArrayOutputStream().apply {
            if (args.isNotEmpty()) writeStringField(this, 1, args)
            if (index != 0) writeVarintField(this, 2, index.toLong())
        }.toByteArray()
        return encodeMain(
            commandId = commandId,
            contentField = FIELD_MAIN_APP_BUTTON_PRESS_RELEASE_REQUEST,
            contentBytes = body,
        )
    }

    fun encodeAppButtonPressRequest(commandId: Int, args: String, index: Int = 0): ByteArray {
        val body = ByteArrayOutputStream().apply {
            if (args.isNotEmpty()) writeStringField(this, 1, args)
            if (index != 0) writeVarintField(this, 2, index.toLong())
        }.toByteArray()
        return encodeMain(
            commandId = commandId,
            contentField = FIELD_MAIN_APP_BUTTON_PRESS_REQUEST,
            contentBytes = body,
        )
    }

    fun encodeAppButtonReleaseRequest(commandId: Int): ByteArray =
        encodeMain(
            commandId = commandId,
            contentField = FIELD_MAIN_APP_BUTTON_RELEASE_REQUEST,
            contentBytes = byteArrayOf(),
        )

    fun encodeAppExitRequest(commandId: Int): ByteArray =
        encodeMain(
            commandId = commandId,
            contentField = FIELD_MAIN_APP_EXIT_REQUEST,
            contentBytes = byteArrayOf(),
        )

    fun encodeAppGetErrorRequest(commandId: Int): ByteArray =
        encodeMain(
            commandId = commandId,
            contentField = FIELD_MAIN_APP_GET_ERROR_REQUEST,
            contentBytes = byteArrayOf(),
        )

    fun decodeResponse(bytes: ByteArray): FlipperRpcResponse? {
        var commandId = 0
        var status = STATUS_OK
        var hasNext = false
        var appState: Int? = null
        var errorText: String? = null

        var pos = 0
        while (pos < bytes.size) {
            val tagPair = readVarint64(bytes, pos) ?: return null
            val tag = tagPair.first.toInt()
            pos = tagPair.second
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x07
            if (fieldNumber <= 0) return null

            when (wireType) {
                WIRE_VARINT -> {
                    val v = readVarint64(bytes, pos) ?: return null
                    pos = v.second
                    when (fieldNumber) {
                        FIELD_MAIN_COMMAND_ID -> commandId = v.first.toInt()
                        FIELD_MAIN_COMMAND_STATUS -> status = v.first.toInt()
                        FIELD_MAIN_HAS_NEXT -> hasNext = v.first != 0L
                    }
                }
                WIRE_FIXED64 -> {
                    if (pos + 8 > bytes.size) return null
                    pos += 8
                }
                WIRE_LENGTH_DELIMITED -> {
                    val lenPair = readVarint64(bytes, pos) ?: return null
                    val len = lenPair.first.toInt()
                    pos = lenPair.second
                    if (len < 0 || pos + len > bytes.size) return null
                    when (fieldNumber) {
                        FIELD_MAIN_APP_STATE_RESPONSE -> {
                            appState = decodeAppStateResponse(bytes, pos, pos + len)
                        }
                        FIELD_MAIN_APP_GET_ERROR_RESPONSE -> {
                            errorText = decodeAppGetErrorResponse(bytes, pos, pos + len)
                        }
                    }
                    pos += len
                }
                WIRE_FIXED32 -> {
                    if (pos + 4 > bytes.size) return null
                    pos += 4
                }
                else -> return null
            }
        }
        return FlipperRpcResponse(
            commandId = commandId,
            status = status,
            hasNext = hasNext,
            appState = appState,
            errorText = errorText,
        )
    }

    fun statusName(status: Int): String = when (status) {
        STATUS_OK -> "OK"
        STATUS_ERROR -> "ERROR"
        STATUS_ERROR_DECODE -> "ERROR_DECODE"
        STATUS_ERROR_NOT_IMPLEMENTED -> "ERROR_NOT_IMPLEMENTED"
        STATUS_ERROR_BUSY -> "ERROR_BUSY"
        STATUS_ERROR_STORAGE_NOT_READY -> "ERROR_STORAGE_NOT_READY"
        STATUS_ERROR_STORAGE_EXIST -> "ERROR_STORAGE_EXIST"
        STATUS_ERROR_STORAGE_NOT_EXIST -> "ERROR_STORAGE_NOT_EXIST"
        STATUS_ERROR_APP_CANT_START -> "ERROR_APP_CANT_START"
        STATUS_ERROR_APP_SYSTEM_LOCKED -> "ERROR_APP_SYSTEM_LOCKED"
        STATUS_ERROR_APP_NOT_RUNNING -> "ERROR_APP_NOT_RUNNING"
        STATUS_ERROR_APP_CMD_ERROR -> "ERROR_APP_CMD_ERROR"
        else -> "STATUS_$status"
    }

    /**
     * Formats an IR signal/burst into a single-button Flipper `.ir` file payload for RPC load/emulate.
     * Uses Flipper native `type: parsed` when the protocol and bytes are valid, falling back to `type: raw`.
     */
    fun formatIrFilePayload(burst: IrBurst, signal: IrSignal? = null): String {
        val irSignal = buildFlipperSignal(burst, signal)
        return IrFileCodec.serialize(listOf(irSignal))
    }

    internal fun buildFlipperSignal(burst: IrBurst, signal: IrSignal? = null): IrSignal {
        if (signal is IrSignal.Parsed) {
            val matchedProto = FLIPPER_PARSED_PROTOCOLS.firstOrNull {
                it.equals(signal.protocol.trim(), ignoreCase = true)
            }
            if (matchedProto != null) {
                val addr = normalizeFourBytes(signal.address)
                val cmd = normalizeFourBytes(signal.command)
                if (addr != null && cmd != null) {
                    return IrSignal.Parsed(
                        name = TX_BUTTON_NAME,
                        protocol = matchedProto,
                        address = addr,
                        command = cmd,
                    )
                }
            }
        }
        val freq = burst.frequencyHz.coerceIn(10_000, 100_000).toString()
        val duty = (signal as? IrSignal.Raw)?.dutyCycle?.toDoubleOrNull()
            ?.takeIf { it > 0.05 && it < 0.95 }
            ?.let { String.format(Locale.ROOT, "%.6f", it) }
            ?: "0.330000"
        val timings = burst.patternUs.joinToString(" ") { it.coerceAtLeast(1).toString() }
        return IrSignal.Raw(
            name = TX_BUTTON_NAME,
            frequency = freq,
            dutyCycle = duty,
            data = timings,
        )
    }

    private fun normalizeFourBytes(raw: String): String? {
        val value = IrProtocolEncoder.parseFlipperHex(raw) ?: return null
        return String.format(
            Locale.ROOT,
            "%02X %02X %02X %02X",
            (value and 0xFFL).toInt(),
            ((value ushr 8) and 0xFFL).toInt(),
            ((value ushr 16) and 0xFFL).toInt(),
            ((value ushr 24) and 0xFFL).toInt(),
        )
    }

    private fun decodeAppStateResponse(bytes: ByteArray, start: Int, end: Int): Int {
        var state = APP_STATE_CLOSED
        var pos = start
        while (pos < end) {
            val tagPair = readVarint64(bytes, pos, end) ?: break
            val tag = tagPair.first.toInt()
            pos = tagPair.second
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x07
            when (wireType) {
                WIRE_VARINT -> {
                    val v = readVarint64(bytes, pos, end) ?: break
                    pos = v.second
                    if (fieldNumber == 1) state = v.first.toInt()
                }
                WIRE_FIXED64 -> pos += 8
                WIRE_LENGTH_DELIMITED -> {
                    val lenPair = readVarint64(bytes, pos, end) ?: break
                    pos = lenPair.second + lenPair.first.toInt()
                }
                WIRE_FIXED32 -> pos += 4
                else -> break
            }
        }
        return state
    }

    private fun decodeAppGetErrorResponse(bytes: ByteArray, start: Int, end: Int): String? {
        var text: String? = null
        var pos = start
        while (pos < end) {
            val tagPair = readVarint64(bytes, pos, end) ?: break
            val tag = tagPair.first.toInt()
            pos = tagPair.second
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x07
            when (wireType) {
                WIRE_VARINT -> {
                    val v = readVarint64(bytes, pos, end) ?: break
                    pos = v.second
                }
                WIRE_FIXED64 -> pos += 8
                WIRE_LENGTH_DELIMITED -> {
                    val lenPair = readVarint64(bytes, pos, end) ?: break
                    val len = lenPair.first.toInt()
                    pos = lenPair.second
                    if (len < 0 || pos + len > end) break
                    if (fieldNumber == 2) {
                        text = String(bytes, pos, len, StandardCharsets.UTF_8)
                    }
                    pos += len
                }
                WIRE_FIXED32 -> pos += 4
                else -> break
            }
        }
        return text
    }

    private fun encodeMain(
        commandId: Int,
        hasNext: Boolean = false,
        contentField: Int,
        contentBytes: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream(contentBytes.size + 16)
        if (commandId != 0) {
            writeVarintField(out, FIELD_MAIN_COMMAND_ID, commandId.toLong() and 0xFFFFFFFFL)
        }
        if (hasNext) {
            writeVarintField(out, FIELD_MAIN_HAS_NEXT, 1L)
        }
        writeBytesField(out, contentField, contentBytes)
        return out.toByteArray()
    }

    private fun writeVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Long) {
        writeVarint32(out, (fieldNumber shl 3) or WIRE_VARINT)
        writeVarint64(out, value)
    }

    private fun writeStringField(out: ByteArrayOutputStream, fieldNumber: Int, value: String) {
        writeBytesField(out, fieldNumber, value.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeBytesField(out: ByteArrayOutputStream, fieldNumber: Int, value: ByteArray) {
        writeVarint32(out, (fieldNumber shl 3) or WIRE_LENGTH_DELIMITED)
        writeVarint32(out, value.size)
        out.write(value)
    }

    internal fun writeVarint32(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while ((v and 0x7F.inv()) != 0) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v)
    }

    private fun writeVarint64(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    internal fun readVarint64(bytes: ByteArray, start: Int, end: Int = bytes.size): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < end && shift < 64) {
            val b = bytes[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return result to pos
            }
            shift += 7
        }
        return null
    }
}

/**
 * Incremental decoder for length-delimited (`varint32` + payload) Flipper Protobuf RPC streams
 * arriving across arbitrarily fragmented BLE GATT notifications.
 */
internal class FlipperRpcFrameDecoder(
    private val maxFrameBytes: Int = MAX_FRAME_BYTES,
) {
    private val buffer = ByteArrayOutputStream()

    fun feed(chunk: ByteArray): List<ByteArray> {
        if (chunk.isEmpty()) return emptyList()
        buffer.write(chunk)
        val raw = buffer.toByteArray()
        val frames = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < raw.size) {
            val lenPair = readPrefixVarint(raw, offset) ?: break
            val frameLen = lenPair.first
            val headerEnd = lenPair.second
            if (frameLen < 0 || frameLen > maxFrameBytes) {
                buffer.reset()
                throw IllegalStateException("Invalid Flipper RPC frame length: $frameLen")
            }
            if (headerEnd + frameLen > raw.size) break
            frames.add(raw.copyOfRange(headerEnd, headerEnd + frameLen))
            offset = headerEnd + frameLen
        }
        if (offset > 0) {
            buffer.reset()
            if (offset < raw.size) {
                buffer.write(raw, offset, raw.size - offset)
            }
        }
        return frames
    }

    fun reset() {
        buffer.reset()
    }

    private fun readPrefixVarint(bytes: ByteArray, start: Int): Pair<Int, Int>? {
        var result = 0
        var shift = 0
        var pos = start
        while (pos < bytes.size && shift < 35) {
            val b = bytes[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) {
                return result to pos
            }
            shift += 7
        }
        if (shift >= 35) {
            throw IllegalStateException("Malformed Flipper RPC varint length prefix")
        }
        return null
    }

    companion object {
        const val MAX_FRAME_BYTES = 65_536
    }
}
