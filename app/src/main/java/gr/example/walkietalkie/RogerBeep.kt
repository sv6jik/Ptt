package gr.example.walkietalkie

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Generates a classic, gentle single-tone Roger Beep as 8 kHz, mono, PCM16
 * little-endian. Each returned frame is 20 ms, matching TalkEngine's audio format.
 *
 * The amplitude is intentionally low for comfortable listening on headsets.
 */
internal object RogerBeep {
    private const val SAMPLE_RATE = 8_000
    private const val FRAME_SAMPLES = 160 // 20 ms at 8 kHz
    private const val DURATION_MS = 100
    private const val FREQUENCY_HZ = 1_000.0
    private const val AMPLITUDE = 0.06 // About 14 dB lower than the previous 0.30 level.
    private const val FADE_IN_MS = 6
    private const val FADE_OUT_MS = 18

    fun createFrames(): List<ByteArray> {
        val totalSamples = SAMPLE_RATE * DURATION_MS / 1_000
        val pcm = ByteArray(totalSamples * 2)
        val fadeInSamples = SAMPLE_RATE * FADE_IN_MS / 1_000
        val fadeOutSamples = SAMPLE_RATE * FADE_OUT_MS / 1_000

        for (sampleIndex in 0 until totalSamples) {
            val fadeInProgress = (sampleIndex.toDouble() / fadeInSamples.coerceAtLeast(1)).coerceIn(0.0, 1.0)
            val samplesToEnd = totalSamples - 1 - sampleIndex
            val fadeOutProgress = (samplesToEnd.toDouble() / fadeOutSamples.coerceAtLeast(1)).coerceIn(0.0, 1.0)

            // Raised-cosine fades avoid clicks at the beginning and end of the tone.
            val fadeIn = 0.5 - 0.5 * cos(PI * fadeInProgress)
            val fadeOut = 0.5 - 0.5 * cos(PI * fadeOutProgress)
            val envelope = min(fadeIn, fadeOut)
            val waveform = sin(2.0 * PI * FREQUENCY_HZ * sampleIndex / SAMPLE_RATE)
            val sample = (waveform * envelope * AMPLITUDE * Short.MAX_VALUE).toInt().toShort()

            val offset = sampleIndex * 2
            pcm[offset] = (sample.toInt() and 0xFF).toByte()
            pcm[offset + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
        }

        return (0 until totalSamples step FRAME_SAMPLES).map { startSample ->
            val start = startSample * 2
            val end = min(start + FRAME_SAMPLES * 2, pcm.size)
            pcm.copyOfRange(start, end)
        }
    }
}
