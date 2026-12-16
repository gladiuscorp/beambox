package com.beambox.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 16 kHz mono capture — the only rate Whisper accepts, so resampling is avoided
 * entirely by asking the hardware for it directly.
 */
class Recorder(private val vad: SileroVad? = null) {

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val MAX_SECONDS = 15 * 60

        /**
         * Where to split audio at a pause: halfway through the trailing silence, or
         * null while that silence is shorter than [minSilenceSamples] or the split
         * would not advance past [startSample]. Speech detection misses quiet sounds —
         * a soft leading "s", a trailing "f" — so splitting where the detected silence
         * begins or ends can clip a word. The middle leaves margin on both sides.
         */
        internal fun pauseSplit(
            startSample: Int,
            speechEndSample: Int,
            capturedSamples: Int,
            minSilenceSamples: Int,
        ): Int? {
            if (speechEndSample <= 0) return null
            val silence = capturedSamples - speechEndSample
            if (silence < minSilenceSamples) return null
            return (speechEndSample + silence / 2).takeIf { it > startSample }
        }
    }

    // ---- silence detection -------------------------------------------------
    /** Stop automatically after this much silence. 0 disables. */
    @Volatile var silenceStopMs: Long = 0
    /** True when the last recording ended because the speaker stopped talking. */
    @Volatile var stoppedBySilence = false
        private set

    @Volatile private var heardSpeech = false
    @Volatile private var lastSpeechAt = 0L

    /** How long the input has been silent, or 0 before any speech is heard. */
    val silenceMs: Long
        get() = if (!heardSpeech) 0L else (SystemClock.elapsedRealtime() - lastSpeechAt)

    private val recording = AtomicBoolean(false)
    @Volatile private var peak: Float = 0f

    // Captured audio so far, readable mid-recording so a live transcription pass
    // can run over it without waiting for the user to stop.
    private val captured = ArrayList<FloatArray>()
    private var capturedSamples = 0
    /** End of the last chunk judged to be speech; 0 before any. Guarded by [lock]. */
    private var speechEndSample = 0
    private val lock = Any()

    /** 0..1 short-term input level, for the waveform in the UI. */
    val level: Float get() = peak

    val recordedSeconds: Float
        get() = synchronized(lock) { capturedSamples / SAMPLE_RATE.toFloat() }

    val recordedSamples: Int
        get() = synchronized(lock) { capturedSamples }

    data class AudioSlice(
        val pcm: FloatArray,
        /** Exclusive end of [pcm] within the complete recording. */
        val endSample: Int,
    )

    /**
     * A copy of the captured audio. Safe to call while recording.
     * [maxSeconds] keeps only the trailing window, bounding live-pass cost.
     */
    fun snapshot(maxSeconds: Float = 0f): FloatArray = synchronized(lock) {
        if (maxSeconds <= 0f) return copyRangeLocked(0, capturedSamples)
        val cap = (maxSeconds * SAMPLE_RATE).toInt()
        copyRangeLocked((capturedSamples - cap).coerceAtLeast(0), capturedSamples)
    }

    /**
     * Atomically copies audio from [startSample] to the middle of the current pause,
     * or returns null while that pause is shorter than [minSilenceSamples].
     */
    fun snapshotToPause(startSample: Int, minSilenceSamples: Int): AudioSlice? = synchronized(lock) {
        val split = pauseSplit(startSample, speechEndSample, capturedSamples, minSilenceSamples)
            ?: return null
        AudioSlice(copyRangeLocked(startSample.coerceAtLeast(0), split), split)
    }

    private fun copyRangeLocked(start: Int, end: Int): FloatArray {
        val out = FloatArray((end - start).coerceAtLeast(0))
        var sourceOffset = 0
        var destinationOffset = 0
        for (part in captured) {
            val partEnd = sourceOffset + part.size
            val copyStart = maxOf(start, sourceOffset)
            val copyEnd = minOf(end, partEnd)
            if (copyStart < copyEnd) {
                val from = copyStart - sourceOffset
                val count = copyEnd - copyStart
                part.copyInto(out, destinationOffset, from, from + count)
                destinationOffset += count
            }
            sourceOffset = partEnd
            if (sourceOffset >= end) break
        }
        return out
    }

    fun stop() { recording.set(false) }

    val isRecording: Boolean get() = recording.get()

    @SuppressLint("MissingPermission")   // caller holds RECORD_AUDIO
    suspend fun record(): Result<FloatArray> = withContext(Dispatchers.IO) {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return@withContext Result.failure(IllegalStateException("No mic buffer"))

        val record = AudioRecord(
            // VOICE_RECOGNITION asks the platform to skip the aggressive
            // AGC/noise suppression tuned for phone calls, which measurably
            // hurts Whisper's accuracy.
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 4,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return@withContext Result.failure(IllegalStateException("Mic unavailable"))
        }

        synchronized(lock) { captured.clear(); capturedSamples = 0; speechEndSample = 0 }
        heardSpeech = false
        stoppedBySilence = false
        lastSpeechAt = SystemClock.elapsedRealtime()
        val speechDetector = SpeechActivityDetector()
        vad?.resetStream()
        // Simple 1st-order DC/rumble blocker (~60 Hz at 16 kHz) for fallback RMS energy gate.
        var hpfPrevX = 0.0
        var hpfPrevY = 0.0
        val hpfAlpha = 0.976
        val chunk = ShortArray(minBuf)
        val cap = SAMPLE_RATE * MAX_SECONDS

        runCatching {
            record.startRecording()
            recording.set(true)
            while (recording.get() && synchronized(lock) { capturedSamples } < cap) {
                val n = record.read(chunk, 0, chunk.size)
                if (n <= 0) continue
                val f = FloatArray(n)
                var localPeak = 0f
                var energy = 0.0
                for (i in 0 until n) {
                    val v = chunk[i] / 32768f
                    f[i] = v
                    val a = abs(v)
                    if (a > localPeak) localPeak = a
                    val y = hpfAlpha * (hpfPrevY + v.toDouble() - hpfPrevX)
                    hpfPrevX = v.toDouble()
                    hpfPrevY = y
                    energy += y * y
                }

                // Prefer neural Silero VAD when available; fall back to high-pass RMS gate.
                val rms = sqrt(energy / n).toFloat()
                val speaking = vad?.isSpeech(f) ?: speechDetector.isSpeech(rms)
                val now = SystemClock.elapsedRealtime()
                if (speaking) {
                    heardSpeech = true
                    lastSpeechAt = now
                } else if (heardSpeech && silenceStopMs > 0 &&
                    now - lastSpeechAt >= silenceStopMs
                ) {
                    // Only ever fires after real speech, so a pause before the
                    // user starts talking cannot end the recording immediately.
                    stoppedBySilence = true
                    recording.set(false)
                }
                // Smooth so the meter doesn't strobe.
                peak = peak * 0.6f + localPeak * 0.4f
                synchronized(lock) {
                    captured.add(f)
                    capturedSamples += n
                    if (speaking) speechEndSample = capturedSamples
                }
            }
        }.also {
            recording.set(false)
            peak = 0f
            runCatching { record.stop() }
            record.release()
        }.getOrElse { return@withContext Result.failure(it) }

        Result.success(synchronized(lock) { copyRangeLocked(0, capturedSamples) })
    }
}
