package de.frozican.snestas

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.view.Surface
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Renders movie playback to MP4 (H.264 + AAC) with MediaCodec/MediaMuxer.
 * Frames are captured from the core at 60 fps and scaled nearest-neighbor
 * to 512x448 (2x of 256x224). Must run on a background thread; the core
 * must not be used concurrently (UI playback paused). Cancel via [cancelled].
 *
 * v0.6: video goes through a Surface input rendered with OpenGL ES
 * (eglPresentationTimeANDROID for exact 60 fps timestamps) instead of
 * ByteBuffer/Image input. On the Galaxy A56 (Exynos) the v0.5 Image path
 * (COLOR_FormatYUV420Flexible, queueInputBuffer with size 0) made the
 * hardware encoder produce no samples at all ("no video samples written").
 * If the default (hardware) encoder fails to configure/start or yields
 * zero video samples, the export is retried automatically with the
 * software AVC encoder (c2.android.avc.encoder / OMX.google.*) after
 * resetting the core via [resetCore]. Failures report the codec name,
 * input mode, resolution and queued/received/written sample counts in
 * [lastError] so the error dialog is diagnosable from a screenshot.
 *
 * v0.12: A/V rendered together. Audio still ran ahead on device after
 * the fps fix, so encoder-returned PTS are no longer trusted at all:
 * video/audio are queued per core frame on one timeline, drained every
 * frame into a common PTS-sorted pending queue and muxed interleaved
 * up to a watermark, with PTS normalized by sample sequence
 * (video n/coreFps, audio k*1024/44100, both starting at 0).
 * B-frames/latency disabled where the platform supports it.
 *
 * v0.11: A/V sync. Video PTS used exactly 60 fps while the SNES core
 * runs at 60.0988 fps and produces audio on that clock, so audio drifted
 * ahead of the picture by ~2.2 s over an 80k-frame movie ("Ton deutlich
 * vor dem Bild"). Video PTS now uses the core's real fps, and audio PTS
 * is derived from the cumulative sample count (per-frame integer
 * truncation alone cost another ~58 ms over 80k frames).
 *
 * v0.10: export hot path de-allocated. Frame upload is a bulk IntBuffer
 * copy into a reused direct buffer with the ARGB->RGBA swizzle done in
 * the fragment shader (no per-pixel Kotlin loop, no 229 KB ByteArray per
 * frame), GL locations/vertex buffer are cached, audio is resampled into
 * a reused buffer and queued in ~10-frame batches, codec output is
 * drained every 8 frames and progress reported ~4x/s. Estimated
 * 1.5-3x faster; the hardware encoder remains the ceiling.
 *
 * v0.7: a long export (12623 frames) wrote every sample yet the output
 * file still measured 0 bytes right after muxer.stop(), so the attempt
 * was declared failed, the (possibly fine) file deleted and the whole
 * movie re-encoded with the software codec, failing identically. The
 * muxer now writes through our own FileOutputStream fd, and the file
 * size is only verified after muxer.release() + fd sync + close.
 * The temp file also moved from cacheDir (purgeable by the system
 * under storage pressure, which unlinks it under the muxer's fd) to
 * filesDir in MainActivity.
 */
class VideoExporter(
    private val movie: Movie,
    private val outFile: File,
    private val resetCore: () -> Unit = {},
    private val onProgress: (done: Int, total: Int) -> Unit,
) {
    val cancelled = AtomicBoolean(false)
    @Volatile var lastError: String? = null
        private set

    companion object {
        const val OUT_W = 512
        const val OUT_H = 448
        const val FPS = 60
        const val AUDIO_RATE = 44100
    }

    fun export(): Boolean {
        val total = movie.inputs.size
        if (total == 0) { lastError = "movie has no frames"; return false }
        val estBytes = total.toLong() * (2_500_000L + 128_000L) / FPS / 8 * 12 / 10
        val free = outFile.parentFile?.usableSpace ?: Long.MAX_VALUE
        if (free < estBytes + 10_000_000L) {
            lastError = "not enough free space: need ~${estBytes / 1_000_000} MB, " +
                "have ${free / 1_000_000} MB"
            return false
        }
        // Attempt 1: default encoder (usually hardware). Attempt 2: software.
        val attempts = mutableListOf<String?>(null)
        findSoftwareAvcEncoder()?.let { attempts.add(it) }
        val errors = mutableListOf<String>()
        for ((i, codecName) in attempts.withIndex()) {
            if (cancelled.get()) { lastError = "cancelled"; return false }
            // The core is consumed by an attempt; rewind before every try.
            runCatching { resetCore() }
            outFile.delete()
            val attempt = Attempt(codecName)
            if (attempt.run(total)) { lastError = null; return true }
            if (cancelled.get()) { lastError = "cancelled"; return false }
            errors.add("attempt ${i + 1}: ${attempt.diagnostic()}")
            // Don't retry with the same codec the default already resolved to.
            if (attempts.size > 1 && attempt.codecName != null &&
                attempt.codecName == attempts[1]) break
        }
        lastError = errors.joinToString("\n")
        return false
    }

    /** Name of a software AVC encoder, or null if none is advertised. */
    private fun findSoftwareAvcEncoder(): String? {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info ->
                info.isEncoder &&
                    info.supportedTypes.any {
                        it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                    } &&
                    (info.name.startsWith("c2.android.") ||
                        info.name.startsWith("OMX.google.") ||
                        (Build.VERSION.SDK_INT >= 29 && info.isSoftwareOnly))
            }
            .map { it.name }
        return candidates.firstOrNull { it == "c2.android.avc.encoder" }
            ?: candidates.firstOrNull()
    }

    /** One encode attempt with a specific video codec (null = default). */
    private inner class Attempt(private val requestedCodec: String?) {
        var codecName: String? = null
            private set
        private var framesQueued = 0
        private var videoReceived = 0
        private var videoSamples = 0
        private var audioSamples = 0
        private var bytesWritten = 0L
        private var error: String? = null
        private var firstVideoPts = -1L; private var lastVideoPts = -1L
        private var firstAudioPts = -1L; private var lastAudioPts = -1L
        private var audioQueued = 0

        fun diagnostic(): String =
            "codec=${codecName ?: requestedCodec ?: "default"} input=surface " +
                "${OUT_W}x$OUT_H queued=$framesQueued received=$videoReceived " +
                "written=$videoSamples audio=$audioSamples audioQueued=$audioQueued " +
                "vPts=$firstVideoPts..$lastVideoPts aPts=$firstAudioPts..$lastAudioPts " +
                "driftMs=${if (lastVideoPts>=0 && lastAudioPts>=0) (lastAudioPts-lastVideoPts)/1000 else 0} " +
                "bytes=$bytesWritten file=${outFile.length()}" +
                (error?.let { " error=$it" } ?: "")

        fun run(total: Int): Boolean {
            var vCodec: MediaCodec? = null
            var aCodec: MediaCodec? = null
            var inputSurface: Surface? = null
            var gl: GlSurface? = null
            var muxer: MediaMuxer? = null
            var muxerStarted = false
            var muxerStopped = false
            var outStream: FileOutputStream? = null
            var success = false
            try {
                val vFormat = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, OUT_W, OUT_H).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    // Realtime priority: encoder should not throttle us.
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (Build.VERSION.SDK_INT >= 29)
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    if (Build.VERSION.SDK_INT >= 30)
                        setInteger(MediaFormat.KEY_LATENCY, 0)
                }
                vCodec = if (requestedCodec != null)
                    MediaCodec.createByCodecName(requestedCodec)
                else
                    MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codecName = vCodec.name
                vCodec.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = vCodec.createInputSurface()

                val aFormat = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, 2).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
                aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

                outFile.parentFile?.mkdirs()
                outStream = FileOutputStream(outFile)
                muxer = MediaMuxer(outStream.fd,
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                var vTrack = -1; var aTrack = -1
                val fps = Native.fps().takeIf { it in 30.0..120.0 } ?: 60.098811862
                fun framePtsUs(f: Int) = (f * 1_000_000.0 / fps).toLong()
                var videoSeq = 0L; var audioSeq = 0L
                // Samples produced before the muxer could start.
                val pending = mutableListOf<Triple<Int, ByteArray, MediaCodec.BufferInfo>>()
                fun flushPending(final: Boolean = false) {
                    if (!muxerStarted) return
                    // Watermark: never mux a track far ahead of the other.
                    val watermark = if (final) Long.MAX_VALUE else
                        minOf(lastVideoPts, lastAudioPts) - 500_000L
                    if (!final && (lastVideoPts < 0 || lastAudioPts < 0)) return
                    pending.sortBy { it.third.presentationTimeUs }
                    val it = pending.iterator()
                    while (it.hasNext()) {
                        val (track, bytes, bi) = it.next()
                        if (track < 0 || bi.presentationTimeUs > watermark) continue
                        muxer.writeSampleData(track, ByteBuffer.wrap(bytes), bi)
                        bytesWritten += bi.size
                        if (track == vTrack) videoSamples++ else audioSamples++
                        it.remove()
                    }
                }
                fun maybeStart() {
                    if (!muxerStarted && vTrack >= 0 && aTrack >= 0) {
                        muxer.start(); muxerStarted = true; flushPending()
                    }
                }
                val drainInfo = MediaCodec.BufferInfo()
                /** Drain available output. True once the EOS sample was seen. */
                fun drain(codec: MediaCodec, isVideo: Boolean, timeoutUs: Long): Boolean {
                    val info = drainInfo
                    while (true) {
                        val idx = codec.dequeueOutputBuffer(info, timeoutUs)
                        when {
                            idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val t = muxer.addTrack(codec.outputFormat)
                                if (isVideo) vTrack = t else aTrack = t
                                // Resolve placeholder tracks (-2/-3).
                                for (i in pending.indices) {
                                    val (track, bytes, bi) = pending[i]
                                    if (track == -2 && vTrack >= 0)
                                        pending[i] = Triple(vTrack, bytes, bi)
                                    if (track == -3 && aTrack >= 0)
                                        pending[i] = Triple(aTrack, bytes, bi)
                                }
                                maybeStart()
                            }
                            idx >= 0 -> {
                                val buf = codec.getOutputBuffer(idx)
                                if (buf != null && info.size > 0 &&
                                    info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    if (isVideo) videoReceived++
                                    buf.position(info.offset)
                                    buf.limit(info.offset + info.size)
                                    val track = if (isVideo) vTrack else aTrack
                                    // Normalize PTS by sequence; encoder PTS
                                    // (pipeline/B-frame/BufferQueue-0) untrusted.
                                    val pts = if (isVideo)
                                        (videoSeq++ * 1_000_000.0 / fps).toLong()
                                    else audioSeq++ * 1024L * 1_000_000L / AUDIO_RATE
                                    if (isVideo) {
                                        if (firstVideoPts < 0) firstVideoPts = pts
                                        lastVideoPts = pts
                                    } else {
                                        if (firstAudioPts < 0) firstAudioPts = pts
                                        lastAudioPts = pts
                                    }
                                    val bytes = ByteArray(info.size); buf.get(bytes)
                                    val bi = MediaCodec.BufferInfo().apply {
                                        set(0, info.size, pts, info.flags)
                                    }
                                    pending.add(Triple(
                                        if (track >= 0) track else if (isVideo) -2 else -3,
                                        bytes, bi))
                                }
                                val eos = info.flags and
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                codec.releaseOutputBuffer(idx, false)
                                if (eos) return true
                            }
                            else -> return false
                        }
                    }
                }
                /** Dequeue an audio input buffer, draining output meanwhile. */
                fun dequeueAudioInput(): Int {
                    val deadline = System.currentTimeMillis() + 10_000
                    while (!cancelled.get()) {
                        val idx = aCodec.dequeueInputBuffer(10_000)
                        if (idx >= 0) return idx
                        drain(aCodec, false, 0)
                        if (System.currentTimeMillis() > deadline) return -1
                    }
                    return -1
                }

                vCodec.start(); aCodec.start()
                gl = GlSurface(inputSurface)
                val srcRate = Native.audioRate().takeIf { it > 0 } ?: 32040
                // Real core frame rate (SNES NTSC 60.0988...), NOT 60:
                // audio is produced on this clock, so video PTS at 60
                // made audio run ~2.2 s ahead over 80k frames.
                // Audio PTS from cumulative sample count: exact, no
                // per-frame truncation drift.
                var audioFramesTotal = 0L
                fun audioPtsUs() = audioFramesTotal * 1_000_000L / AUDIO_RATE
                val resampler = Resampler(srcRate, AUDIO_RATE)
                // Batch ~10 frames of PCM before queueing to the AAC
                // encoder: far fewer dequeue/queue round trips.
                var audioBatch = ByteArray(32768)
                var audioBatchLen = 0
                var audioBatchStartFrame = 0L
                fun flushAudio(): Boolean {
                    var off = 0
                    while (off < audioBatchLen) {
                        val aIdx = dequeueAudioInput()
                        if (aIdx < 0) return false
                        val buf = aCodec.getInputBuffer(aIdx)!!
                        val chunk = minOf(buf.capacity(), audioBatchLen - off)
                        buf.clear(); buf.put(audioBatch, off, chunk)
                        audioQueued++
                        aCodec.queueInputBuffer(aIdx, 0, chunk,
                            (audioBatchStartFrame + off / 4) *
                                1_000_000L / AUDIO_RATE, 0)
                        off += chunk
                    }
                    audioBatchLen = 0
                    return true
                }
                var lastProgressMs = 0L
                for (f in 0 until total) {
                    if (cancelled.get()) { error = "cancelled"; return false }
                    Native.runFrame(movie.get(f))
                    val infoArr = Native.frameInfo()
                    val sw = infoArr[0]; val sh = infoArr[1]
                    val pixels = Native.getFrame()
                    gl.drawFrame(pixels, sw, sh, framePtsUs(f) + 1_000_000L) // offset!=0, normalized at mux
                    framesQueued++
                    val pcmLen = resampler.process(Native.getAudio())
                    if (pcmLen > 0) {
                        if (audioBatchLen == 0) audioBatchStartFrame = audioFramesTotal
                        if (audioBatchLen + pcmLen > audioBatch.size) {
                            audioBatch = audioBatch.copyOf(
                                maxOf(audioBatch.size * 2, audioBatchLen + pcmLen))
                        }
                        System.arraycopy(resampler.out, 0, audioBatch,
                            audioBatchLen, pcmLen)
                        audioBatchLen += pcmLen
                        audioFramesTotal += pcmLen / 4
                    }
                    if (audioBatchLen > 0) { // same-frame A/V queueing
                        if (!flushAudio()) {
                            error = "audio encoder input timeout at frame $f"
                            return false
                        }
                    }
                    // Drain periodically; eglSwapBuffers backpressure
                    // bounds how far ahead of the encoder we can run.
                    drain(vCodec, true, 0); drain(aCodec, false, 0)
                    flushPending()
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastProgressMs >= 250 || f == total - 1) {
                        lastProgressMs = nowMs
                        onProgress(f + 1, total)
                    }
                }
                if (!flushAudio()) {
                    error = "audio encoder input timeout at end"; return false
                }
                drain(vCodec, true, 0); drain(aCodec, false, 0)
                flushPending()
                // End of stream: surface signal for video, EOS buffer for audio.
                vCodec.signalEndOfInputStream()
                val aEos = dequeueAudioInput()
                if (aEos < 0) { error = "audio EOS input timeout"; return false }
                aCodec.queueInputBuffer(aEos, 0, 0, audioPtsUs(),
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                var vDone = false; var aDone = false
                val deadline = System.currentTimeMillis() + 15_000
                while ((!vDone || !aDone) && System.currentTimeMillis() < deadline) {
                    if (!vDone) vDone = drain(vCodec, true, 10_000)
                    if (!aDone) aDone = drain(aCodec, false, 10_000)
                    flushPending()
                }
                if (!vDone || !aDone) {
                    error = "encoder EOS timeout (video=$vDone audio=$aDone)"
                    return false
                }
                flushPending(final = true)
                if (!muxerStarted) {
                    error = "muxer never started (vTrack=$vTrack aTrack=$aTrack)"
                    return false
                }
                if (pending.isNotEmpty()) {
                    error = "${pending.size} samples could not be written"
                    return false
                }
                try {
                    muxer.stop(); muxerStopped = true
                } catch (e: Exception) {
                    error = "muxer stop failed: ${e.message}"; return false
                }
                if (videoSamples == 0) { error = "no video samples written"; return false }
                // Do NOT check the file size here: on the A56 a long export
                // still measured 0 bytes right after muxer.stop() even
                // though every sample was written. Validation happens
                // after muxer.release() + fd sync + close below.
                success = !cancelled.get()
            } catch (e: Exception) {
                error = "${e.javaClass.simpleName}: ${e.message}"
                return false
            } finally {
                runCatching { gl?.release() }
                runCatching { vCodec?.stop() }; runCatching { vCodec?.release() }
                runCatching { inputSurface?.release() }
                runCatching { aCodec?.stop() }; runCatching { aCodec?.release() }
                if (muxerStarted && !muxerStopped) runCatching { muxer?.stop() }
                runCatching { muxer?.release() }
                runCatching { outStream?.fd?.sync() }
                runCatching { outStream?.close() }
            }
            if (success) {
                val len = outFile.length()
                if (len < 1024) {
                    error = "output file too small ($len bytes after muxer " +
                        "release, $bytesWritten sample bytes written)"
                    return false
                }
            }
            return success
        }
    }

    /**
     * Minimal GLES2 renderer into the encoder input surface. Presentation
     * time is set explicitly per frame so the MP4 runs at exactly 60 fps
     * regardless of how fast frames are rendered.
     */
    private class GlSurface(surface: Surface) {
        private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var program = 0
        private var texture = 0
        private var texW = 0
        private var texH = 0
        private var posLoc = 0
        private var texLoc = 0
        private var texUniformLoc = 0
        private var pixelBuf: ByteBuffer? = null
        private val vertexBuf: FloatBuffer = ByteBuffer
            .allocateDirect(16 * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply {
                put(floatArrayOf(
                    -1f, -1f, 0f, 1f,
                    1f, -1f, 1f, 1f,
                    -1f, 1f, 0f, 0f,
                    1f, 1f, 1f, 0f))
                position(0)
            }

        init {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) {
                "eglInitialize failed"
            }
            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE)
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            check(EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1,
                numConfigs, 0) && numConfigs[0] > 0) { "eglChooseConfig failed" }
            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, configs[0],
                EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
            val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(display, configs[0],
                surface, surfaceAttribs, 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) {
                "eglCreateWindowSurface failed"
            }
            check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
                "eglMakeCurrent failed"
            }
            program = buildProgram()
            posLoc = GLES20.glGetAttribLocation(program, "aPos")
            texLoc = GLES20.glGetAttribLocation(program, "aTex")
            texUniformLoc = GLES20.glGetUniformLocation(program, "uTex")
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            texture = textures[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        private fun buildProgram(): Int {
            fun shader(type: Int, src: String): Int {
                val s = GLES20.glCreateShader(type)
                GLES20.glShaderSource(s, src)
                GLES20.glCompileShader(s)
                val status = IntArray(1)
                GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0)
                check(status[0] != 0) {
                    "shader compile failed: ${GLES20.glGetShaderInfoLog(s)}"
                }
                return s
            }
            val vs = """
                attribute vec4 aPos;
                attribute vec2 aTex;
                varying vec2 vTex;
                void main() { gl_Position = aPos; vTex = aTex; }
            """.trimIndent()
            val fs = """
                precision mediump float;
                varying vec2 vTex;
                uniform sampler2D uTex;
                void main() {
                    // Uploaded ints are XRGB8888; on little-endian the
                    // bytes arrive as B,G,R,X, so swizzle here instead
                    // of converting every pixel on the CPU.
                    gl_FragColor = vec4(texture2D(uTex, vTex).bgr, 1.0);
                }
            """.trimIndent()
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            val status = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) {
                "program link failed: ${GLES20.glGetProgramInfoLog(p)}"
            }
            return p
        }

        fun drawFrame(pixels: IntArray, sw: Int, sh: Int, ptsUs: Long) {
            GLES20.glViewport(0, 0, OUT_W, OUT_H)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            if (sw > 0 && sh > 0 && pixels.size >= sw * sh) {
                GLES20.glUseProgram(program)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
                // Bulk-copy XRGB ints into a reused direct buffer;
                // the shader swizzles BGR->RGB. No per-frame alloc.
                val need = sw * sh * 4
                var buf = pixelBuf
                if (buf == null || buf.capacity() < need) {
                    buf = ByteBuffer.allocateDirect(need)
                        .order(ByteOrder.nativeOrder())
                    pixelBuf = buf
                }
                buf!!.clear()
                buf.asIntBuffer().put(pixels, 0, sw * sh)
                buf.position(0); buf.limit(need)
                if (sw == texW && sh == texH) {
                    GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, sw, sh,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                } else {
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                        sw, sh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                    texW = sw; texH = sh
                }
                GLES20.glEnableVertexAttribArray(posLoc)
                GLES20.glEnableVertexAttribArray(texLoc)
                vertexBuf.position(0)
                GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuf)
                vertexBuf.position(2)
                GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuf)
                GLES20.glUniform1i(texUniformLoc, 0)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glDisableVertexAttribArray(posLoc)
                GLES20.glDisableVertexAttribArray(texLoc)
            }
            EGLExt.eglPresentationTimeANDROID(display, eglSurface, ptsUs * 1000)
            check(EGL14.eglSwapBuffers(display, eglSurface)) {
                "eglSwapBuffers failed"
            }
        }

        fun release() {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE)
                    EGL14.eglDestroySurface(display, eglSurface)
                if (context != EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            display = EGL14.EGL_NO_DISPLAY
            context = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    /** Linear stereo s16 resampler writing into a reused buffer. */
    private class Resampler(private val srcRate: Int, private val dstRate: Int) {
        private var pos = 0.0
        private var prevL = 0; private var prevR = 0; private var havePrev = false
        var out = ByteArray(8192)
            private set
        /** Returns number of valid bytes in [out]. */
        fun process(input: ShortArray): Int {
            if (input.isEmpty()) return 0
            val frames = input.size / 2
            val outFrames = ((frames - pos) * dstRate / srcRate).toInt().coerceAtLeast(0)
            if (out.size < outFrames * 4)
                out = ByteArray(maxOf(out.size * 2, outFrames * 4))
            var o = 0
            while (o < outFrames) {
                val i = pos.toInt()
                val frac = pos - i
                val aL = if (i - 1 < 0) (if (havePrev) prevL else input[0].toInt())
                         else input[(i - 1) * 2].toInt()
                val bL = if (i < frames) input[i * 2].toInt() else aL
                val aR = if (i - 1 < 0) (if (havePrev) prevR else input[1].toInt())
                         else input[(i - 1) * 2 + 1].toInt()
                val bR = if (i < frames) input[i * 2 + 1].toInt() else aR
                val l = (aL + (bL - aL) * (frac + 1) / 2).toInt().coerceIn(-32768, 32767)
                val r = (aR + (bR - aR) * (frac + 1) / 2).toInt().coerceIn(-32768, 32767)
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
            return outFrames * 4
        }
    }
}
