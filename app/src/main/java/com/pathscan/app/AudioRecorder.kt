package com.pathscan.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.concurrent.thread

/**
 * Captures cabin audio as raw 16-bit mono PCM into memory, for the noise-capture bundle. Raw PCM
 * (not a compressed codec) keeps the signal intact for off-device FFT analysis.
 *
 * The caller must hold RECORD_AUDIO before calling [start]. Capture runs on its own thread and is
 * bounded to [maxSeconds] so a forgotten recording can't exhaust memory.
 */
class AudioRecorder(
    private val preferredRate: Int = 48_000,
    private val maxSeconds: Int = 15 * 60,
) {
    data class Result(
        val samples: ShortArray,
        val sampleRate: Int,
        val startEpochMs: Long,
        /** True if the capture hit the time cap and was truncated. */
        val truncated: Boolean,
    )

    @Volatile private var running = false
    private var worker: Thread? = null
    private var record: AudioRecord? = null
    private val chunks = ArrayList<ShortArray>()
    private var total = 0

    @Volatile var sampleRate = preferredRate
        private set
    @Volatile var startEpochMs = 0L
        private set

    /** Samples captured so far (for a live elapsed-time read-out). */
    val capturedSamples: Int get() = synchronized(chunks) { total }
    val isRecording: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val ar = open() ?: return false
        record = ar
        synchronized(chunks) { chunks.clear(); total = 0 }
        running = true
        ar.startRecording()
        startEpochMs = System.currentTimeMillis()
        val cap = sampleRate * maxSeconds
        worker = thread(name = "pathscan-audio", isDaemon = true) {
            val buf = ShortArray(sampleRate / 10) // ~100 ms
            while (running) {
                val n = ar.read(buf, 0, buf.size)
                if (n > 0) synchronized(chunks) {
                    if (total < cap) { chunks.add(buf.copyOf(n)); total += n }
                } else if (n < 0) break // read error; stop capturing but keep what we have
            }
        }
        return true
    }

    /** Stops capture and returns everything recorded, or null if nothing was captured. */
    fun stop(): Result? {
        if (record == null) return null
        running = false
        try { worker?.join(1500) } catch (_: InterruptedException) {}
        worker = null
        val ar = record; record = null
        val truncated = synchronized(chunks) { total >= sampleRate * maxSeconds }
        try { ar?.stop() } catch (_: Exception) {}
        ar?.release()
        val all = synchronized(chunks) {
            val out = ShortArray(total)
            var o = 0
            for (c in chunks) { System.arraycopy(c, 0, out, o, c.size); o += c.size }
            chunks.clear()
            out
        }
        if (all.isEmpty()) return null
        return Result(all, sampleRate, startEpochMs, truncated)
    }

    /**
     * Opens an [AudioRecord], preferring an unprocessed source (no auto-gain/noise-suppression,
     * which would distort the very tones we want to measure), falling back to voice recognition
     * then the default mic, and trying progressively more compatible sample rates.
     */
    @SuppressLint("MissingPermission")
    private fun open(): AudioRecord? {
        val rates = intArrayOf(preferredRate, 48_000, 44_100).distinct()
        val sources = intArrayOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (rate in rates) {
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            val bufSize = min * 4
            for (source in sources) {
                val ar = try {
                    AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
                } catch (_: Exception) { null }
                if (ar != null && ar.state == AudioRecord.STATE_INITIALIZED) {
                    sampleRate = rate
                    return ar
                }
                ar?.release()
            }
        }
        return null
    }
}
