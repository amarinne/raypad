package com.ez.flipperremote.ir.external

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.monotonicDeadlineNs
import com.ez.flipperremote.remainingMonotonicMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Passive 3.5 mm / USB-C DAC dual-LED IR dongle transmitter.
 * Drives stereo 48 kHz PCM at half the IR carrier frequency (e.g., 19 kHz for 38 kHz IR)
 * with inverted L/R phase so two anti-parallel IR LEDs across L and R emit at full 38 kHz.
 * Never auto-selected in Auto mode to avoid playing high-pitched audio through phone speakers.
 */
class AudioIrTransmitter(context: Context) {
    private val appContext = context.applicationContext

    fun findWiredAudioOutput(): AudioDeviceInfo? {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        val outputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
            ?: return null
        return outputs.firstOrNull { dev ->
            dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                dev.type == AudioDeviceInfo.TYPE_LINE_ANALOG
        }
    }

    fun hasWiredAudioOutput(): Boolean = findWiredAudioOutput() != null

    suspend fun transmit(burst: IrBurst): Result<Unit> = withContext(Dispatchers.IO) {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return@withContext Result.failure(IllegalStateException("Audio service unavailable"))
        val wiredDevice = findWiredAudioOutput()
            ?: return@withContext Result.failure(
                IllegalStateException("No audio IR dongle connected"),
            )
        if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) <= 0) {
            return@withContext Result.failure(
                IllegalStateException("Media volume is muted"),
            )
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .build()
        val focusGranted = runCatching {
            audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }.getOrDefault(false)
        try {
            val sampleRateHz = chooseSampleRate(burst.frequencyHz)
            val pcm = AudioIrSynthesizer.synthesizeStereoPcm(
                frequencyHz = burst.frequencyHz,
                patternUs = burst.patternUs,
                sampleRateHz = sampleRateHz,
            )
            val totalFrames = pcm.size / 2
            val byteCount = pcm.size * 2
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferBytes = if (minBuf > 0) maxOf(byteCount, minBuf) else byteCount
            val paddedPcm = if (bufferBytes > byteCount) pcm.copyOf(bufferBytes / 2) else pcm
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRateHz)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(bufferBytes)
                .build()
            try {
                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    error("Audio IR output failed to initialize")
                }
                if (!track.setPreferredDevice(wiredDevice)) {
                    error("Could not route Audio IR to wired audio output")
                }
                val written = track.write(paddedPcm, 0, paddedPcm.size)
                if (written != paddedPcm.size) {
                    error("Audio IR write failed (wrote $written/${paddedPcm.size} samples)")
                }
                track.play()
                val expectedDurationMs = (totalFrames * 1000L / sampleRateHz).coerceAtLeast(25L)
                val maxWaitDeadlineNs = monotonicDeadlineNs(expectedDurationMs + DAC_MAX_LATENCY_MS)
                while (isActive && remainingMonotonicMs(maxWaitDeadlineNs) > 0L) {
                    if (track.playbackHeadPosition >= totalFrames) break
                    delay(10L)
                }
                delay(DAC_DRAIN_MARGIN_MS)
            } finally {
                runCatching { track.stop() }
                track.release()
            }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            if (focusGranted) {
                runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
            }
        }
    }

    private fun chooseSampleRate(frequencyHz: Int): Int {
        if (frequencyHz > 44_000) {
            val hiMin = AudioTrack.getMinBufferSize(
                HIGH_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (hiMin > 0) return HIGH_SAMPLE_RATE_HZ
        }
        return SAMPLE_RATE_HZ
    }

    companion object {
        const val SAMPLE_RATE_HZ = 48_000
        const val HIGH_SAMPLE_RATE_HZ = 96_000
        private const val DAC_MAX_LATENCY_MS = 250L
        private const val DAC_DRAIN_MARGIN_MS = 40L
    }
}

/** Pure stereo PCM synthesizer for anti-parallel dual-LED passive audio IR dongles. */
object AudioIrSynthesizer {
    private const val MAX_AMPLITUDE = 32_760.0
    const val MAX_TOTAL_DURATION_US = 5_000_000L

    /**
     * Produces interleaved stereo 16-bit PCM (`[L0, R0, L1, R1, ...]`) where:
     * - Marks (even indices in [patternUs]) drive `L = +sin(2π·(f/2)·t)`, `R = -L`
     * - Spaces (odd indices) drive `L = 0, R = 0`
     */
    fun synthesizeStereoPcm(
        frequencyHz: Int,
        patternUs: IntArray,
        sampleRateHz: Int = AudioIrTransmitter.SAMPLE_RATE_HZ,
    ): ShortArray {
        require(sampleRateHz in 8_000..192_000) { "Sample rate out of range: $sampleRateHz" }
        val halfCarrierHz = (frequencyHz / 2.0).coerceIn(5_000.0, sampleRateHz * 0.48)
        var totalUs = 0L
        for (rawUs in patternUs) {
            val us = rawUs.coerceAtLeast(0).toLong()
            require(us <= MAX_TOTAL_DURATION_US - totalUs) {
                "Audio IR burst exceeds maximum duration (${MAX_TOTAL_DURATION_US / 1_000_000L} s)"
            }
            totalUs += us
        }
        val totalFramesLong = ((totalUs * sampleRateHz) / 1_000_000L).coerceAtLeast(1L)
        require(totalFramesLong <= Int.MAX_VALUE / 4) {
            "Audio IR PCM buffer size overflow ($totalFramesLong frames)"
        }
        val totalFrames = totalFramesLong.toInt()
        val stereo = ShortArray(totalFrames * 2)
        val omega = 2.0 * PI * halfCarrierHz / sampleRateHz

        var frameCursor = 0
        var elapsedUs = 0L
        for (i in patternUs.indices) {
            val durUs = patternUs[i].coerceAtLeast(0).toLong()
            elapsedUs += durUs
            val targetFrame = ((elapsedUs * sampleRateHz) / 1_000_000L).toInt().coerceAtMost(totalFrames)
            val isMark = (i and 1) == 0
            if (isMark) {
                for (f in frameCursor until targetFrame) {
                    val sample = (sin(omega * f) * MAX_AMPLITUDE).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    stereo[f * 2] = sample.toShort()
                    stereo[f * 2 + 1] = (-sample).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
            }
            frameCursor = targetFrame
        }
        return stereo
    }
}
