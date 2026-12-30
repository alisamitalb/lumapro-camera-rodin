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
 * Phase 5D Stereo L/R live microphone dB level monitor with optional 120Hz Wind-Noise High-Pass Filter (HPF).
 * Supports clean synchronous release before MediaRecorder acquires the microphone.
 */
class AudioLevelMonitor(
    private val scope: CoroutineScope,
    private val onStereoDbUpdate: (leftDb: Float, rightDb: Float) -> Unit,
) {
    private var job: Job? = null
    @Volatile
    private var activeLatch: CountDownLatch? = null
    @Volatile
    var windFilterEnabled: Boolean = false

    @SuppressLint("MissingPermission")
    fun start() {
        stopSync()
        val latch = CountDownLatch(1)
        activeLatch = latch
        job = scope.launch(Dispatchers.IO) {
            val sampleRate = 24_000
            var isStereo = true
            var minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                isStereo = false
                minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(1024)
            } else {
                minBuf = minBuf.coerceAtLeast(2048)
            }

            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate,
                    if (isStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED && isStereo) {
                    try { recorder.release() } catch (_: Throwable) {}
                    isStereo = false
                    val monoBuf = AudioRecord.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    ).coerceAtLeast(1024)
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.CAMCORDER,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        monoBuf
                    )
                    minBuf = monoBuf
                }
                if (recorder.state != AudioRecord.STATE_INITIALIZED) return@launch
                recorder.startRecording()
                val buf = ShortArray(minBuf / 2)
                var smoothL = -58f
                var smoothR = -58f
                // 1st-order 120Hz High-Pass Filter state: alpha = RC / (RC + dt), RC = 1 / (2*pi*120)
                val dt = 1.0 / sampleRate.toDouble()
                val rc = 1.0 / (2.0 * Math.PI * 120.0)
                val hpfAlpha = rc / (rc + dt)
                var prevInL = 0.0
                var prevOutL = 0.0
                var prevInR = 0.0
                var prevOutR = 0.0

                while (isActive) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        val applyHpf = windFilterEnabled
                        var sumSqL = 0.0
                        var sumSqR = 0.0
                        var samplesL = 0
                        var samplesR = 0
                        if (isStereo) {
                            var i = 0
                            while (i + 1 < read) {
                                val xL = buf[i].toDouble() / 32768.0
                                val xR = buf[i + 1].toDouble() / 32768.0
                                val yL = if (applyHpf) {
                                    val o = hpfAlpha * (prevOutL + xL - prevInL)
                                    prevInL = xL; prevOutL = o; o
                                } else xL
                                val yR = if (applyHpf) {
                                    val o = hpfAlpha * (prevOutR + xR - prevInR)
                                    prevInR = xR; prevOutR = o; o
                                } else xR
                                sumSqL += yL * yL
                                sumSqR += yR * yR
                                samplesL++
                                samplesR++
                                i += 2
                            }
                        } else {
                            for (i in 0 until read) {
                                val x = buf[i].toDouble() / 32768.0
                                val y = if (applyHpf) {
                                    val o = hpfAlpha * (prevOutL + x - prevInL)
                                    prevInL = x; prevOutL = o; o
                                } else x
                                sumSqL += y * y
                                samplesL++
                            }
                            sumSqR = sumSqL
                            samplesR = samplesL
                        }
                        if (samplesL > 0) {
                            val rmsL = sqrt(sumSqL / samplesL).coerceAtLeast(1e-5)
                            val rmsR = sqrt(sumSqR / samplesR.coerceAtLeast(1)).coerceAtLeast(1e-5)
                            val dbL = (20.0 * log10(rmsL)).toFloat().coerceIn(-60f, 0f)
                            val dbR = (20.0 * log10(rmsR)).toFloat().coerceIn(-60f, 0f)
                            smoothL += (dbL - smoothL) * 0.38f
                            smoothR += (dbR - smoothR) * 0.38f
                            onStereoDbUpdate(smoothL, smoothR)
                        }
                    }
                    delay(65L)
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
