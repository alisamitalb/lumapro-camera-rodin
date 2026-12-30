package com.lumapro.camera.camera

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Process
import android.util.Log
import android.view.Surface
import com.lumapro.camera.gl.CinemaGlEngine
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight hardware H.264 circular ring recorder for Android Motion Photos (ro.product.camera.livephoto.support=3).
 * Buffers ~2.2 seconds of 960x720@24fps packets in RAM (~1.5 MB) with zero main-thread or viewfinder overhead,
 * then muxes and appends a standards-compliant MP4 + Motion Photo V2 XMP onto the captured JPEG.
 */
class MotionPhotoRecorder {

    companion object {
        private const val TAG = "MotionPhotoRecorder"
        private const val DEFAULT_VIDEO_W = 1080
        private const val DEFAULT_VIDEO_H = 1440
        private const val VIDEO_FPS = 24
        private const val VIDEO_BITRATE = 6_500_000
        private const val MAX_RING_DURATION_US = 2_400_000L
        private const val POST_SHUTTER_WAIT_MS = 450L
        private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
    }

    private data class EncodedSample(
        val data: ByteArray,
        val ptsUs: Long,
        val flags: Int,
    )

    private val running = AtomicBoolean(false)
    private val ringLock = Any()
    private val sampleRing = ArrayDeque<EncodedSample>(72)

    @Volatile
    private var outputFormat: MediaFormat? = null
    @Volatile
    private var activeW: Int = 0
    @Volatile
    private var activeH: Int = 0
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null

    fun isRunning(): Boolean = running.get()

    fun isRunningWithSize(w: Int, h: Int): Boolean = running.get() && activeW == w && activeH == h

    fun start(glEngine: CinemaGlEngine, targetW: Int = DEFAULT_VIDEO_W, targetH: Int = DEFAULT_VIDEO_H) {
        val alignedW = (((targetW.coerceIn(480, 1920) + 8) / 16) * 16)
        val alignedH = (((targetH.coerceIn(480, 1920) + 8) / 16) * 16)
        if (running.get()) {
            if (activeW == alignedW && activeH == alignedH) return
            stop(glEngine)
        }
        if (running.getAndSet(true)) return
        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, alignedW, alignedH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()

            codec = encoder
            inputSurface = surface
            activeW = alignedW
            activeH = alignedH
            outputFormat = null
            synchronized(ringLock) { sampleRing.clear() }

            glEngine.attachMotionPhotoSurface(surface, alignedW, alignedH)

            drainThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                drainLoop(encoder)
            }, "LumaMotionPhotoDrain").apply { start() }
            Log.i(TAG, "MotionPhoto circular H.264 ring started (${alignedW}x${alignedH}@${VIDEO_FPS}fps)")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to start MotionPhotoRecorder: ${t.message}")
            stop(glEngine)
        }
    }

    fun stop(glEngine: CinemaGlEngine) {
        if (!running.getAndSet(false) && codec == null) return
        try {
            glEngine.detachMotionPhotoSurface()
        } catch (_: Throwable) {}
        try {
            codec?.signalEndOfInputStream()
        } catch (_: Throwable) {}
        try {
            drainThread?.join(350L)
        } catch (_: InterruptedException) {}
        drainThread = null
        try {
            codec?.stop()
        } catch (_: Throwable) {}
        try {
            codec?.release()
        } catch (_: Throwable) {}
        codec = null
        try {
            inputSurface?.release()
        } catch (_: Throwable) {}
        inputSurface = null
        activeW = 0
        activeH = 0
        outputFormat = null
        synchronized(ringLock) { sampleRing.clear() }
    }

    private fun drainLoop(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            try {
                val outIdx = encoder.dequeueOutputBuffer(info, 25_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outputFormat = encoder.outputFormat
                    }
                    outIdx >= 0 -> {
                        val buf = encoder.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val bytes = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            buf.get(bytes)
                            val sample = EncodedSample(bytes, info.presentationTimeUs, info.flags)
                            synchronized(ringLock) {
                                sampleRing.addLast(sample)
                                val cutoffUs = info.presentationTimeUs - MAX_RING_DURATION_US
                                while (sampleRing.size > 24 && sampleRing.peekFirst() != null &&
                                    sampleRing.peekFirst()!!.ptsUs < cutoffUs
                                ) {
                                    sampleRing.removeFirst()
                                }
                            }
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                    }
                }
            } catch (_: IllegalStateException) {
                break
            } catch (t: Throwable) {
                Log.w(TAG, "Drain error: ${t.message}")
                break
            }
        }
    }

    /**
     * Captures a ~2.0s clip centered around shutter press and embeds it into [jpegUri]
     * using Android Motion Photo V2 XMP + appended MP4 payload.
     */
    fun captureClipAndAppendToJpeg(context: Context, jpegUri: Uri, shutterMonoNs: Long): Boolean {
        if (!running.get()) return false
        try {
            Thread.sleep(POST_SHUTTER_WAIT_MS)
        } catch (_: InterruptedException) {
            return false
        }

        val fmt = outputFormat ?: return false
        val snapshot: List<EncodedSample> = synchronized(ringLock) {
            if (sampleRing.size < 8) return false
            val all = sampleRing.toList()
            val firstKeyIdx = all.indexOfFirst { (it.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 }
            if (firstKeyIdx < 0 || all.size - firstKeyIdx < 6) return false
            all.subList(firstKeyIdx, all.size)
        }

        val tmpMp4 = File(context.cacheDir, "motion_${System.nanoTime()}.mp4")
        try {
            val muxer = MediaMuxer(tmpMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackIdx = muxer.addTrack(fmt)
            muxer.start()
            val basePtsUs = snapshot.first().ptsUs
            val info = MediaCodec.BufferInfo()
            var lastPtsUs = -1L
            for (sample in snapshot) {
                val relPts = (sample.ptsUs - basePtsUs).coerceAtLeast(lastPtsUs + 1000L)
                lastPtsUs = relPts
                info.set(0, sample.data.size, relPts, sample.flags)
                muxer.writeSampleData(trackIdx, ByteBuffer.wrap(sample.data), info)
            }
            muxer.stop()
            muxer.release()

            val mp4Bytes = tmpMp4.readBytes()
            if (mp4Bytes.size < 512) return false

            val shutterUs = shutterMonoNs / 1000L
            val presentationUs = (shutterUs - basePtsUs).coerceIn(0L, lastPtsUs.coerceAtLeast(0L))

            val origJpeg = context.contentResolver.openInputStream(jpegUri)?.use { it.readBytes() } ?: return false
            val merged = injectMotionPhotoXmpAndMp4(origJpeg, mp4Bytes, presentationUs) ?: return false

            context.contentResolver.openOutputStream(jpegUri, "wt")?.use { out ->
                out.write(merged)
                out.flush()
            } ?: return false
            Log.i(TAG, "Embedded Motion Photo clip (${mp4Bytes.size / 1024} KB, ${snapshot.size} frames)")
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "Motion Photo embed failed: ${t.message}")
            return false
        } finally {
            try { tmpMp4.delete() } catch (_: Throwable) {}
        }
    }

    private fun injectMotionPhotoXmpAndMp4(
        jpegBytes: ByteArray,
        mp4Bytes: ByteArray,
        presentationTimestampUs: Long,
    ): ByteArray? {
        if (jpegBytes.size < 4 || jpegBytes[0] != 0xFF.toByte() || jpegBytes[1] != 0xD8.toByte()) {
            return null
        }

        // Scan APP markers to see if an existing GContainer XMP APP1 exists (e.g., Ultra HDR)
        var pos = 2
        var existingXmpStart = -1
        var existingXmpEnd = -1
        var insertAfterPos = 2

        while (pos + 4 <= jpegBytes.size && jpegBytes[pos] == 0xFF.toByte()) {
            val marker = jpegBytes[pos + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break // SOS or EOI
            val segLen = ((jpegBytes[pos + 2].toInt() and 0xFF) shl 8) or (jpegBytes[pos + 3].toInt() and 0xFF)
            if (segLen < 2 || pos + 2 + segLen > jpegBytes.size) break
            val segEnd = pos + 2 + segLen
            if (marker == 0xE0 || marker == 0xE1) {
                if (marker == 0xE1 && segLen > XMP_HEADER.size + 2 && matchesHeader(jpegBytes, pos + 4, XMP_HEADER)) {
                    val xmlStr = String(jpegBytes, pos + 4 + XMP_HEADER.size, segLen - 2 - XMP_HEADER.size, Charsets.UTF_8)
                    if (xmlStr.contains("Container:Directory")) {
                        existingXmpStart = pos
                        existingXmpEnd = segEnd
                    }
                }
                insertAfterPos = segEnd
            }
            pos = segEnd
        }

        val out = ByteArrayOutputStream(jpegBytes.size + mp4Bytes.size + 2048)
        if (existingXmpStart >= 0) {
            val origLen = existingXmpEnd - existingXmpStart - 4 - XMP_HEADER.size
            val origXml = String(jpegBytes, existingXmpStart + 4 + XMP_HEADER.size, origLen, Charsets.UTF_8)
            val updatedXml = mergeMotionPhotoIntoExistingXmp(origXml, mp4Bytes.size, presentationTimestampUs)
            val xmpSeg = buildXmpApp1Segment(updatedXml)
            out.write(jpegBytes, 0, existingXmpStart)
            out.write(xmpSeg)
            out.write(jpegBytes, existingXmpEnd, jpegBytes.size - existingXmpEnd)
        } else {
            val freshXml = buildStandaloneMotionPhotoXmp(mp4Bytes.size, presentationTimestampUs)
            val xmpSeg = buildXmpApp1Segment(freshXml)
            out.write(jpegBytes, 0, insertAfterPos)
            out.write(xmpSeg)
            out.write(jpegBytes, insertAfterPos, jpegBytes.size - insertAfterPos)
        }
        out.write(mp4Bytes)
        return out.toByteArray()
    }

    private fun matchesHeader(data: ByteArray, offset: Int, header: ByteArray): Boolean {
        if (offset + header.size > data.size) return false
        for (i in header.indices) {
            if (data[offset + i] != header[i]) return false
        }
        return true
    }

    private fun buildXmpApp1Segment(xml: String): ByteArray {
        val xmlBytes = xml.toByteArray(Charsets.UTF_8)
        val payloadLen = XMP_HEADER.size + xmlBytes.size
        val totalLenField = payloadLen + 2
        val seg = ByteArray(2 + totalLenField)
        seg[0] = 0xFF.toByte()
        seg[1] = 0xE1.toByte()
        seg[2] = ((totalLenField ushr 8) and 0xFF).toByte()
        seg[3] = (totalLenField and 0xFF).toByte()
        System.arraycopy(XMP_HEADER, 0, seg, 4, XMP_HEADER.size)
        System.arraycopy(xmlBytes, 0, seg, 4 + XMP_HEADER.size, xmlBytes.size)
        return seg
    }

    private fun mergeMotionPhotoIntoExistingXmp(
        xml: String,
        mp4Length: Int,
        presentationTimestampUs: Long,
    ): String {
        var result = xml
        if (!result.contains("xmlns:GCamera=")) {
            result = result.replaceFirst(
                "<rdf:Description",
                "<rdf:Description xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\" " +
                    "GCamera:MotionPhoto=\"1\" GCamera:MotionPhotoVersion=\"1\" " +
                    "GCamera:MotionPhotoPresentationTimestampUs=\"$presentationTimestampUs\""
            )
        }
        val motionItem = """
          <rdf:li rdf:parseType="Resource">
            <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$mp4Length" Item:Padding="0"/>
          </rdf:li>
        """.trimIndent()
        val seqClose = result.lastIndexOf("</rdf:Seq>")
        return if (seqClose > 0) {
            result.substring(0, seqClose) + motionItem + "\n" + result.substring(seqClose)
        } else {
            result
        }
    }

    private fun buildStandaloneMotionPhotoXmp(mp4Length: Int, presentationTimestampUs: Long): String =
        """<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="LumaPro MotionPhoto">
  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
    <rdf:Description rdf:about=""
      xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
      xmlns:Container="http://ns.google.com/photos/1.0/container/"
      xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
      GCamera:MotionPhoto="1"
      GCamera:MotionPhotoVersion="1"
      GCamera:MotionPhotoPresentationTimestampUs="$presentationTimestampUs">
      <Container:Directory>
        <rdf:Seq>
          <rdf:li rdf:parseType="Resource">
            <Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0" Item:Padding="0"/>
          </rdf:li>
          <rdf:li rdf:parseType="Resource">
            <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$mp4Length" Item:Padding="0"/>
          </rdf:li>
        </rdf:Seq>
      </Container:Directory>
    </rdf:Description>
  </rdf:RDF>
</x:xmpmeta>"""
}
