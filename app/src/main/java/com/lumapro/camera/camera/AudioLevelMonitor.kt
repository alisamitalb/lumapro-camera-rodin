package com.lumapro.camera.camera

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Lightweight live microphone dB level monitor for the Blackmagic Cinema HUD Audio VU Meter.
 * Supports clean synchronous release before MediaRecorder acquires the microphone.
 */
class AudioLevelMonitor(
    private val scope: CoroutineScope,
    private val onDbUpdate: (Float) -> Unit,
) {
    private var job: Job? = null
    @Volatile
    private var activeLatch: CountDownLatch? = null

    @SuppressLint("MissingPermission")
    fun start() {
        stopSync()
        val latch = CountDownLatch(1)
        activeLatch = latch
        job = scope.launch(Dispatchers.IO) {
            val sampleRate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(1024)

            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) return@launch
                recorder.startRecording()
                val buf = ShortArray(minBuf / 2)
                var smoothDb = -55f
                while (isActive) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val s = buf[i].toDouble() / 32768.0
                            sumSq += s * s
                        }
                        val rms = sqrt(sumSq / read).coerceAtLeast(1e-5)
                        val db = (20.0 * log10(rms)).toFloat().coerceIn(-60f, 0f)
                        smoothDb += (db - smoothDb) * 0.35f
                        onDbUpdate(smoothDb)
                    }
                    delay(80L)
                }
            } catch (_: Throwable) {
            } finally {
                try { recorder?.stop() } catch (_: Throwable) {}
                try { recorder?.release() } catch (_: Throwable) {}
                latch.countDown()
            }
        }
    }

    fun stopSync() {
        val prev = job
        val latch = activeLatch
        job = null
        activeLatch = null
        if (prev != null) {
            prev.cancel()
            try {
                latch?.await(300L, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {}
        }
    }
}
