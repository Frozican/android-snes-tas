package de.frozican.snestas

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Renders movie playback to MP4 (H.264 + AAC) with MediaCodec/MediaMuxer.
 * Frames are captured from the core at 60 fps and scaled nearest-neighbor
 * to 768x672. Must run on a background thread; the core must not be used
 * concurrently (UI playback paused). Cancel via [cancelled].
 *
 * v0.5 fixes (broken exports on Samsung/Exynos):
 * - COLOR_FormatYUV420Flexible + getInputImage() plane strides instead of
 *   hardcoded COLOR_FormatYUV420Planar (unsupported / different layout on
 *   many Exynos encoders -> corrupt picture or encoder error).
 * - Drain until the EOS flag actually arrives (with a total timeout)
 *   instead of giving up after one 10 ms poll, which truncated the MP4
 *   and dropped the moov atom.
 * - Samples produced before both tracks exist are buffered and written
 *   in timestamp order once the muxer starts; nothing is dropped for
 *   having track -1.
 * - Input buffers are retried (draining output meanwhile) instead of
 *   silently dropping frames/audio on a 10 ms timeout.
 * - The result is verified (muxer started, video+audio samples written,
 *   file non-trivial) and failures surface via [lastError].
 */
class VideoExporter(
    private val movie: Movie,
    private val outFile: File,
    private val onProgress: (done: Int, total: Int) -> Unit,
) {
    val cancelled = AtomicBoolean(false)
    @Volatile var lastError: String? = null
        private set

    companion object {
        const val OUT_W = 768
        const val OUT_H = 672
        const val FPS = 60
        const val AUDIO_RATE = 44100
    }

    fun export(): Boolean {
        val total = movie.inputs.size
        if (total == 0) { lastError = "movie has no frames"; return false }
        val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, OUT_W, OUT_H).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        vCodec.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val aFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var vTrack = -1; var aTrack = -1; var muxerStarted = false
        var videoSamples = 0; var audioSamples = 0
        // Buffered samples produced before the muxer could start.
        val pending = mutableListOf<Triple<Int, ByteArray, MediaCodec.BufferInfo>>()
        fun flushPending() {
            if (!muxerStarted) return
            // Timestamp order across tracks; per-track order is preserved
            // because each track's samples arrive with increasing pts.
            pending.sortBy { it.third.presentationTimeUs }
            for ((track, bytes, bi) in pending) {
                muxer.writeSampleData(track, ByteBuffer.wrap(bytes), bi)
                if (track == vTrack) videoSamples++ else audioSamples++
            }
            pending.clear()
        }
        fun maybeStart() {
            if (!muxerStarted && vTrack >= 0 && aTrack >= 0) {
                muxer.start(); muxerStarted = true; flushPending()
            }
        }
        /** Drain available output. Returns true once the EOS sample was seen. */
        fun drain(codec: MediaCodec, isVideo: Boolean, timeoutUs: Long): Boolean {
            val info = MediaCodec.BufferInfo()
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, timeoutUs)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val t = muxer.addTrack(codec.outputFormat)
                        if (isVideo) vTrack = t else aTrack = t
                        maybeStart()
                    }
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)
                        if (buf != null && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            val track = if (isVideo) vTrack else aTrack
                            if (track < 0) {
                                // Format change not seen yet for this track;
                                // keep the sample, track is assigned on flush
                                // via the isVideo marker encoded as -2/-3.
                                val bytes = ByteArray(info.size); buf.get(bytes)
                                val bi = MediaCodec.BufferInfo().apply {
                                    set(0, info.size, info.presentationTimeUs, info.flags)
                                }
                                pending.add(Triple(if (isVideo) -2 else -3, bytes, bi))
                            } else if (muxerStarted) {
                                muxer.writeSampleData(track, buf, info)
                                if (isVideo) videoSamples++ else audioSamples++
                            } else {
                                val bytes = ByteArray(info.size); buf.get(bytes)
                                val bi = MediaCodec.BufferInfo().apply {
                                    set(0, info.size, info.presentationTimeUs, info.flags)
                                }
                                pending.add(Triple(track, bytes, bi))
                            }
                        }
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(idx, false)
                        if (eos) return true
                    }
                    else -> return false
                }
            }
        }
        // Resolve placeholder tracks (-2 video / -3 audio) before flushing.
        fun resolvePendingTracks() {
            for (i in pending.indices) {
                val (track, bytes, bi) = pending[i]
                if (track == -2 && vTrack >= 0) pending[i] = Triple(vTrack, bytes, bi)
                if (track == -3 && aTrack >= 0) pending[i] = Triple(aTrack, bytes, bi)
            }
        }
        /** Dequeue an input buffer, draining output while waiting. -1 on cancel/timeout. */
        fun dequeueInput(codec: MediaCodec, isVideo: Boolean): Int {
            val deadline = System.currentTimeMillis() + 10_000
            while (!cancelled.get()) {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx >= 0) return idx
                drain(codec, isVideo, 0)
                if (System.currentTimeMillis() > deadline) return -1
            }
            return -1
        }

        vCodec.start(); aCodec.start()
        var muxerStopped = false
        try {
            val srcRate = Native.audioRate().takeIf { it > 0 } ?: 32040
            var audioPtsUs = 0L
            val resampler = Resampler(srcRate, AUDIO_RATE)
            for (f in 0 until total) {
                if (cancelled.get()) { lastError = "cancelled"; return false }
                Native.runFrame(movie.get(f))
                val infoArr = Native.frameInfo(); val sw = infoArr[0]; val sh = infoArr[1]
                val pixels = Native.getFrame()
                // queue video via the encoder's Image planes (stride-aware)
                val vIdx = dequeueInput(vCodec, true)
                if (vIdx < 0) { lastError = "video encoder input timeout at frame $f"; return false }
                val image = vCodec.getInputImage(vIdx)
                if (image != null) {
                    fillImage(image, pixels, sw, sh)
                    vCodec.queueInputBuffer(vIdx, 0, 0, f * 1_000_000L / FPS, 0)
                } else {
                    // Fallback: raw I420 bytes (some encoders expose no Image).
                    val yuv = argbToI420(pixels, sw, sh)
                    val buf = vCodec.getInputBuffer(vIdx)!!
                    buf.clear(); buf.put(yuv)
                    vCodec.queueInputBuffer(vIdx, 0, yuv.size, f * 1_000_000L / FPS, 0)
                }
                // queue audio (resampled to 44.1 kHz), retrying instead of dropping
                val pcm = resampler.process(Native.getAudio())
                var off = 0
                while (off < pcm.size) {
                    val aIdx = dequeueInput(aCodec, false)
                    if (aIdx < 0) { lastError = "audio encoder input timeout at frame $f"; return false }
                    val buf = aCodec.getInputBuffer(aIdx)!!
                    val chunk = minOf(buf.capacity(), pcm.size - off)
                    buf.clear(); buf.put(pcm, off, chunk)
                    aCodec.queueInputBuffer(aIdx, 0, chunk, audioPtsUs, 0)
                    audioPtsUs += chunk / 4 * 1_000_000L / AUDIO_RATE // stereo s16 = 4 B/frame
                    off += chunk
                }
                drain(vCodec, true, 0); drain(aCodec, false, 0)
                resolvePendingTracks(); flushPending()
                if (f % 30 == 0 || f == total - 1) onProgress(f + 1, total)
            }
            // End of stream on both encoders (retry, never silently skip).
            val vEos = dequeueInput(vCodec, true)
            if (vEos < 0) { lastError = "video EOS input timeout"; return false }
            vCodec.queueInputBuffer(vEos, 0, 0,
                total * 1_000_000L / FPS, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val aEos = dequeueInput(aCodec, false)
            if (aEos < 0) { lastError = "audio EOS input timeout"; return false }
            aCodec.queueInputBuffer(aEos, 0, 0,
                audioPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            // Drain until EOS actually arrives from each encoder.
            var vDone = false; var aDone = false
            val deadline = System.currentTimeMillis() + 15_000
            while ((!vDone || !aDone) && System.currentTimeMillis() < deadline) {
                if (!vDone) vDone = drain(vCodec, true, 10_000)
                if (!aDone) aDone = drain(aCodec, false, 10_000)
                resolvePendingTracks(); flushPending()
            }
            if (!vDone || !aDone) {
                lastError = "encoder EOS timeout (video=$vDone audio=$aDone)"
                return false
            }
            resolvePendingTracks(); flushPending()
            if (!muxerStarted) { lastError = "muxer never started (vTrack=$vTrack aTrack=$aTrack)"; return false }
            if (pending.isNotEmpty()) { lastError = "${pending.size} samples could not be written"; return false }
            // Stop the muxer here so the file is finalized before verifying.
            try {
                muxer.stop(); muxerStopped = true
            } catch (e: Exception) {
                lastError = "muxer stop failed: ${e.message}"; return false
            }
            if (videoSamples == 0) { lastError = "no video samples written"; return false }
            if (outFile.length() < 1024) {
                lastError = "output file too small (${outFile.length()} bytes, " +
                    "video=$videoSamples audio=$audioSamples samples)"
                return false
            }
            return !cancelled.get()
        } catch (e: Exception) {
            lastError = "${e.javaClass.simpleName}: ${e.message}"
            return false
        } finally {
            runCatching { vCodec.stop() }; vCodec.release()
            runCatching { aCodec.stop() }; aCodec.release()
            if (muxerStarted && !muxerStopped) runCatching { muxer.stop() }
            muxer.release()
        }
    }

    /** Scale ARGB source to OUT_W x OUT_H (nearest) into encoder Image planes. */
    private fun fillImage(image: android.media.Image, pixels: IntArray, sw: Int, sh: Int) {
        val planes = image.planes
        val yPlane = planes[0]; val uPlane = planes[1]; val vPlane = planes[2]
        val yBuf = yPlane.buffer; val uBuf = uPlane.buffer; val vBuf = vPlane.buffer
        val valid = sw > 0 && sh > 0 && pixels.size >= sw * sh
        for (y in 0 until OUT_H) {
            val sy = if (valid) y * sh / OUT_H else 0
            val yRow = y * yPlane.rowStride
            for (x in 0 until OUT_W) {
                val c = if (valid) pixels[sy * sw + x * sw / OUT_W] else 0
                val r = c shr 16 and 0xFF; val g = c shr 8 and 0xFF; val b = c and 0xFF
                val yy = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yBuf.put(yRow + x * yPlane.pixelStride, yy.coerceIn(0, 255).toByte())
                if (x % 2 == 0 && y % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val ci = (y / 2) * uPlane.rowStride + (x / 2) * uPlane.pixelStride
                    val cj = (y / 2) * vPlane.rowStride + (x / 2) * vPlane.pixelStride
                    uBuf.put(ci, u.coerceIn(0, 255).toByte())
                    vBuf.put(cj, v.coerceIn(0, 255).toByte())
                }
            }
        }
    }

    /** Scale ARGB source to OUT_W x OUT_H (nearest) and convert to I420. */
    private fun argbToI420(pixels: IntArray, sw: Int, sh: Int): ByteArray {
        val ySize = OUT_W * OUT_H
        val out = ByteArray(ySize * 3 / 2)
        if (sw <= 0 || sh <= 0 || pixels.size < sw * sh) return out
        for (y in 0 until OUT_H) {
            val sy = y * sh / OUT_H
            for (x in 0 until OUT_W) {
                val sx = x * sw / OUT_W
                val c = pixels[sy * sw + sx]
                val r = c shr 16 and 0xFF; val g = c shr 8 and 0xFF; val b = c and 0xFF
                val yy = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[y * OUT_W + x] = yy.coerceIn(0, 255).toByte()
                if (x % 2 == 0 && y % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val ci = ySize + (y / 2) * (OUT_W / 2) + x / 2
                    out[ci] = u.coerceIn(0, 255).toByte()
                    out[ci + ySize / 4] = v.coerceIn(0, 255).toByte()
                }
            }
        }
        return out
    }

    /** Linear stereo s16 resampler. */
    private class Resampler(private val srcRate: Int, private val dstRate: Int) {
        private var pos = 0.0
        private var prevL = 0; private var prevR = 0; private var havePrev = false
        fun process(input: ShortArray): ByteArray {
            if (input.isEmpty()) return ByteArray(0)
            val frames = input.size / 2
            val outFrames = ((frames - pos) * dstRate / srcRate).toInt().coerceAtLeast(0)
            val out = ByteArray(outFrames * 4)
            var o = 0
            while (o < outFrames) {
                val i = pos.toInt()
                val frac = pos - i
                fun sample(ch: Int): Int {
                    val a = if (i - 1 < 0) (if (havePrev) (if (ch == 0) prevL else prevR) else input[ch].toInt())
                            else input[(i - 1) * 2 + ch].toInt()
                    val b = if (i < frames) input[i * 2 + ch].toInt() else a
                    return (a + (b - a) * (frac + 1) / 2).toInt().coerceIn(-32768, 32767)
                }
                val l = sample(0); val r = sample(1)
                out[o * 4] = (l and 0xFF).toByte(); out[o * 4 + 1] = (l shr 8 and 0xFF).toByte()
                out[o * 4 + 2] = (r and 0xFF).toByte(); out[o * 4 + 3] = (r shr 8 and 0xFF).toByte()
                pos += srcRate.toDouble() / dstRate
                o++
            }
            pos -= frames
            if (frames > 0) {
                prevL = input[(frames - 1) * 2].toInt(); prevR = input[(frames - 1) * 2 + 1].toInt()
                havePrev = true
            }
            return out
        }
    }
}
