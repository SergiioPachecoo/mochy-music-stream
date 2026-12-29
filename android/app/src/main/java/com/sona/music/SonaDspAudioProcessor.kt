package com.sona.music

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lock-free real-time stereo PCM studio DSP processor for SONA Android ExoPlayer:
 * - 5-Band Parametric RBJ Biquad Equalizer (60Hz, 230Hz, 910Hz, 3.6kHz, 14kHz, +/-15 dB)
 * - Stereo Freeverb-style Schroeder Studio Reverb (4 low-pass comb + 2 all-pass filters/ch)
 * - Smooth 8D Spatial Headstage Rotator (equal-power orbit + interaural Haas micro-delay)
 * - Soft-knee mastering limiter so +15 dB bass boost never clips
 */
@OptIn(UnstableApi::class)
class SonaDspAudioProcessor : BaseAudioProcessor() {

    data class DspConfig(
        val eqEnabled: Boolean = true,
        val eqDb: FloatArray = FloatArray(5),
        val reverbWet: Float = 0f,
        val reverbSize: Float = 0.40f,
        val reverbPreset: String = "off",
        val is8D: Boolean = false
    )

    @Volatile
    private var config: DspConfig = DspConfig()

    @Volatile
    private var coeffsDirty: Boolean = true

    private var sampleRateHz: Int = 44100
    private var channelCount: Int = 2

    // 5 bands * 5 normalized coefficients (b0, b1, b2, a1, a2)
    private val biquadCoeffs = FloatArray(25)
    // State z1, z2 per band (5) per channel (2)
    private val z1 = Array(2) { FloatArray(5) }
    private val z2 = Array(2) { FloatArray(5) }

    // Stereo Schroeder / Freeverb buffers (allocated on configure)
    private val baseCombTuning = intArrayOf(1116, 1188, 1277, 1356)
    private val baseAllpassTuning = intArrayOf(556, 441)
    private var combBufL: Array<FloatArray> = emptyArray()
    private var combBufR: Array<FloatArray> = emptyArray()
    private var combIdxL = IntArray(4)
    private var combIdxR = IntArray(4)
    private var combStoreL = FloatArray(4)
    private var combStoreR = FloatArray(4)

    private var allpassBufL: Array<FloatArray> = emptyArray()
    private var allpassBufR: Array<FloatArray> = emptyArray()
    private var allpassIdxL = IntArray(2)
    private var allpassIdxR = IntArray(2)

    // Interaural Haas delay buffer (~1.5ms max) for 8D spatial audio
    private var haasBufL = FloatArray(128)
    private var haasBufR = FloatArray(128)
    private var haasWriteIdx = 0
    private var haasMaxSamples = 28

    private var smoothWet = 0f
    private var smooth8D = 0f
    private var orbitPhase = 0.0

    fun updateConfig(newConfig: DspConfig) {
        config = newConfig
        coeffsDirty = true
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            (inputAudioFormat.channelCount != 1 && inputAudioFormat.channelCount != 2)
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRateHz = inputAudioFormat.sampleRate.coerceAtLeast(8000)
        channelCount = inputAudioFormat.channelCount
        allocateReverbBuffers(sampleRateHz)
        coeffsDirty = true
        return inputAudioFormat
    }

    private fun allocateReverbBuffers(sr: Int) {
        val scale = sr / 44100f
        val stereoSpread = max(8, (23f * scale).toInt())
        combBufL = Array(4) { i -> FloatArray(max(64, (baseCombTuning[i] * scale).toInt())) }
        combBufR = Array(4) { i -> FloatArray(max(64, (baseCombTuning[i] * scale).toInt() + stereoSpread)) }
        combIdxL = IntArray(4)
        combIdxR = IntArray(4)
        combStoreL = FloatArray(4)
        combStoreR = FloatArray(4)

        allpassBufL = Array(2) { i -> FloatArray(max(32, (baseAllpassTuning[i] * scale).toInt())) }
        allpassBufR = Array(2) { i -> FloatArray(max(32, (baseAllpassTuning[i] * scale).toInt() + stereoSpread)) }
        allpassIdxL = IntArray(2)
        allpassIdxR = IntArray(2)

        haasMaxSamples = max(8, (sr * 0.00058f).toInt())
        val haasLen = max(64, haasMaxSamples * 4)
        haasBufL = FloatArray(haasLen)
        haasBufR = FloatArray(haasLen)
        haasWriteIdx = 0
    }

    private fun clearDspStates() {
        for (ch in 0..1) {
            z1[ch].fill(0f)
            z2[ch].fill(0f)
        }
        for (i in combBufL.indices) {
            combBufL[i].fill(0f)
            combBufR[i].fill(0f)
            combIdxL[i] = 0
            combIdxR[i] = 0
            combStoreL[i] = 0f
            combStoreR[i] = 0f
        }
        for (i in allpassBufL.indices) {
            allpassBufL[i].fill(0f)
            allpassBufR[i].fill(0f)
            allpassIdxL[i] = 0
            allpassIdxR[i] = 0
        }
        haasBufL.fill(0f)
        haasBufR.fill(0f)
        haasWriteIdx = 0
    }

    override fun onFlush() {
        clearDspStates()
    }

    override fun onReset() {
        clearDspStates()
        smoothWet = 0f
        smooth8D = 0f
    }

    private fun rebuildBiquadCoeffs(cfg: DspConfig) {
        val freqs = floatArrayOf(60f, 230f, 910f, 3600f, 14000f)
        val sr = sampleRateHz.toDouble()
        for (b in 0 until 5) {
            val db = if (cfg.eqEnabled) cfg.eqDb.getOrElse(b) { 0f }.coerceIn(-16f, 16f).toDouble() else 0.0
            val off = b * 5
            if (abs(db) < 0.05) {
                biquadCoeffs[off] = 1f
                biquadCoeffs[off + 1] = 0f
                biquadCoeffs[off + 2] = 0f
                biquadCoeffs[off + 3] = 0f
                biquadCoeffs[off + 4] = 0f
                continue
            }
            val f0 = min(freqs[b].toDouble(), sr * 0.45)
            val a = 10.0.pow(db / 40.0)
            val w0 = 2.0 * PI * f0 / sr
            val cosW = cos(w0)
            val sinW = sin(w0)

            var b0: Double
            var b1: Double
            var b2: Double
            var a0: Double
            var a1: Double
            var a2: Double

            when (b) {
                0 -> {
                    // Low-shelf (S = 1.0)
                    val alpha = sinW / 2.0 * sqrt(2.0)
                    val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                    b0 = a * ((a + 1.0) - (a - 1.0) * cosW + twoSqrtAAlpha)
                    b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW)
                    b2 = a * ((a + 1.0) - (a - 1.0) * cosW - twoSqrtAAlpha)
                    a0 = (a + 1.0) + (a - 1.0) * cosW + twoSqrtAAlpha
                    a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW)
                    a2 = (a + 1.0) + (a - 1.0) * cosW - twoSqrtAAlpha
                }
                4 -> {
                    // High-shelf (S = 1.0)
                    val alpha = sinW / 2.0 * sqrt(2.0)
                    val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                    b0 = a * ((a + 1.0) + (a - 1.0) * cosW + twoSqrtAAlpha)
                    b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW)
                    b2 = a * ((a + 1.0) + (a - 1.0) * cosW - twoSqrtAAlpha)
                    a0 = (a + 1.0) - (a - 1.0) * cosW + twoSqrtAAlpha
                    a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW)
                    a2 = (a + 1.0) - (a - 1.0) * cosW - twoSqrtAAlpha
                }
                else -> {
                    // Peaking EQ (Q = 1.05)
                    val q = 1.05
                    val alpha = sinW / (2.0 * q)
                    b0 = 1.0 + alpha * a
                    b1 = -2.0 * cosW
                    b2 = 1.0 - alpha * a
                    a0 = 1.0 + alpha / a
                    a1 = -2.0 * cosW
                    a2 = 1.0 - alpha / a
                }
            }

            val invA0 = 1.0 / a0
            biquadCoeffs[off] = (b0 * invA0).toFloat()
            biquadCoeffs[off + 1] = (b1 * invA0).toFloat()
            biquadCoeffs[off + 2] = (b2 * invA0).toFloat()
            biquadCoeffs[off + 3] = (a1 * invA0).toFloat()
            biquadCoeffs[off + 4] = (a2 * invA0).toFloat()
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val cfg = config
        if (coeffsDirty) {
            coeffsDirty = false
            rebuildBiquadCoeffs(cfg)
        }

        val eqHasGain = cfg.eqEnabled && cfg.eqDb.any { abs(it) >= 0.05f }
        val targetWet = cfg.reverbWet.coerceIn(0f, 1f)
        val target8D = if (cfg.is8D) 1f else 0f

        val outBuf = replaceOutputBuffer(remaining)

        // Zero-overhead bypass when EQ is flat and Reverb/8D tails have settled to 0
        if (!eqHasGain && targetWet < 0.003f && smoothWet < 0.003f && target8D < 0.003f && smooth8D < 0.003f) {
            outBuf.put(inputBuffer)
            outBuf.flip()
            return
        }

        val roomFeedback = (0.72f + cfg.reverbSize.coerceIn(0.1f, 1f) * 0.22f).coerceIn(0.68f, 0.94f)
        val damp1 = when (cfg.reverbPreset) {
            "slowed" -> 0.46f
            "stadium" -> 0.20f
            else -> 0.30f
        }
        val damp2 = 1f - damp1
        val orbitStep = (2.0 * PI * 0.14) / sampleRateHz.toDouble()
        val inv32768 = 1f / 32768f
        val haasMaskLen = haasBufL.size

        if (channelCount == 2) {
            val frames = remaining / 4
            for (f in 0 until frames) {
                var sL = inputBuffer.short.toFloat() * inv32768
                var sR = inputBuffer.short.toFloat() * inv32768

                // 1. 5-Band Parametric Biquad EQ
                if (eqHasGain) {
                    for (b in 0 until 5) {
                        val off = b * 5
                        val b0 = biquadCoeffs[off]
                        val b1 = biquadCoeffs[off + 1]
                        val b2 = biquadCoeffs[off + 2]
                        val a1 = biquadCoeffs[off + 3]
                        val a2 = biquadCoeffs[off + 4]

                        val yL = b0 * sL + z1[0][b]
                        z1[0][b] = b1 * sL - a1 * yL + z2[0][b]
                        z2[0][b] = b2 * sL - a2 * yL
                        sL = yL

                        val yR = b0 * sR + z1[1][b]
                        z1[1][b] = b1 * sR - a1 * yR + z2[1][b]
                        z2[1][b] = b2 * sR - a2 * yR
                        sR = yR
                    }
                }

                // 2. Stereo Schroeder Studio Reverb (smoothly ramped)
                smoothWet += (targetWet - smoothWet) * 0.0012f
                if (smoothWet > 0.001f && combBufL.isNotEmpty()) {
                    val monoIn = (sL + sR) * 0.018f
                    var revL = 0f
                    var revR = 0f

                    for (c in 0 until 4) {
                        val cBL = combBufL[c]
                        val idxL = combIdxL[c]
                        val outL = cBL[idxL]
                        val stL = outL * damp2 + combStoreL[c] * damp1
                        combStoreL[c] = stL
                        cBL[idxL] = monoIn + stL * roomFeedback
                        combIdxL[c] = if (idxL + 1 >= cBL.size) 0 else idxL + 1
                        revL += outL

                        val cBR = combBufR[c]
                        val idxR = combIdxR[c]
                        val outR = cBR[idxR]
                        val stR = outR * damp2 + combStoreR[c] * damp1
                        combStoreR[c] = stR
                        cBR[idxR] = monoIn + stR * roomFeedback
                        combIdxR[c] = if (idxR + 1 >= cBR.size) 0 else idxR + 1
                        revR += outR
                    }

                    for (a in 0 until 2) {
                        val aBL = allpassBufL[a]
                        val aiL = allpassIdxL[a]
                        val bufOutL = aBL[aiL]
                        val inL = revL
                        revL = -inL + bufOutL
                        aBL[aiL] = inL + bufOutL * 0.5f
                        allpassIdxL[a] = if (aiL + 1 >= aBL.size) 0 else aiL + 1

                        val aBR = allpassBufR[a]
                        val aiR = allpassIdxR[a]
                        val bufOutR = aBR[aiR]
                        val inR = revR
                        revR = -inR + bufOutR
                        aBR[aiR] = inR + bufOutR * 0.5f
                        allpassIdxR[a] = if (aiR + 1 >= aBR.size) 0 else aiR + 1
                    }

                    val dryMix = max(0.32f, 1f - smoothWet * 0.42f)
                    val wetMix = smoothWet * 1.65f
                    sL = sL * dryMix + revL * wetMix
                    sR = sR * dryMix + revR * wetMix
                }

                // 3. 8D Spatial Headstage Rotator (equal-power pan + Haas interaural delay)
                smooth8D += (target8D - smooth8D) * 0.0008f
                if (smooth8D > 0.002f) {
                    orbitPhase += orbitStep
                    if (orbitPhase > 2.0 * PI) orbitPhase -= 2.0 * PI
                    val pan = sin(orbitPhase).toFloat() * 0.90f * smooth8D

                    haasBufL[haasWriteIdx] = sL
                    haasBufR[haasWriteIdx] = sR

                    val delayL = if (pan > 0f) (pan * haasMaxSamples).toInt() else 0
                    val delayR = if (pan < 0f) (-pan * haasMaxSamples).toInt() else 0
                    val readL = (haasWriteIdx - delayL + haasMaskLen) % haasMaskLen
                    val readR = (haasWriteIdx - delayR + haasMaskLen) % haasMaskLen
                    haasWriteIdx = if (haasWriteIdx + 1 >= haasMaskLen) 0 else haasWriteIdx + 1

                    val dL = haasBufL[readL]
                    val dR = haasBufR[readR]
                    val angle = ((pan + 1f) * 0.25f * PI).toFloat()
                    val gainL = cos(angle) * 1.32f
                    val gainR = sin(angle) * 1.32f
                    val midCross = 0.16f * smooth8D
                    sL = (dL + dR * midCross) * gainL
                    sR = (dR + dL * midCross) * gainR
                }

                // 4. Soft-knee mastering limiter
                outBuf.putShort(softLimitToPcm16(sL))
                outBuf.putShort(softLimitToPcm16(sR))
            }
        } else {
            // Mono stream fallback
            val frames = remaining / 2
            for (f in 0 until frames) {
                var s = inputBuffer.short.toFloat() * inv32768
                if (eqHasGain) {
                    for (b in 0 until 5) {
                        val off = b * 5
                        val y = biquadCoeffs[off] * s + z1[0][b]
                        z1[0][b] = biquadCoeffs[off + 1] * s - biquadCoeffs[off + 3] * y + z2[0][b]
                        z2[0][b] = biquadCoeffs[off + 2] * s - biquadCoeffs[off + 4] * y
                        s = y
                    }
                }
                outBuf.putShort(softLimitToPcm16(s))
            }
        }

        outBuf.flip()
    }

    private fun softLimitToPcm16(x: Float): Short {
        val absX = abs(x)
        val limited = if (absX <= 0.82f) {
            x
        } else {
            val excess = absX - 0.82f
            val compressed = 0.82f + (0.18f * excess) / (0.18f + excess)
            if (x >= 0f) compressed else -compressed
        }
        return (limited * 32767f).toInt().coerceIn(-32768, 32767).toShort()
    }
}
