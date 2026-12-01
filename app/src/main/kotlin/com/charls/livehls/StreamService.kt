package com.charls.livehls

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import java.io.File
import java.nio.ByteOrder

/**
 * Pipeline:
 *   screen -> VirtualDisplay -> H.264 MediaCodec ------------------+
 *   mic / internal audio -> AudioRecord -> mix -> AAC MediaCodec ---+-> HlsWriter (TS segments + m3u8)
 *                                                                        -> HttpServer -> mpv / VLC
 */
class StreamService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_MIC = "mic"
        const val EXTRA_INTERNAL = "internal"

        private const val TAG = "LiveHls"
        private const val CHANNEL = "livehls"
        private const val SAMPLE_RATE = 44100
        private const val AAC_FRAME = 1024 // samples per AAC frame
        private const val AUDIO_DELAY_NS = 80_000_000L // read audio a bit late so the buffers are always full
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var relay: GlFrameRelay? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var mic: AudioRecord? = null
    private var capture: AudioRecord? = null
    private var writer: HlsWriter? = null
    private var server: HttpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    @Volatile private var running = false
    private var streamStartNs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val audioGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val useMic = (intent?.getBooleanExtra(EXTRA_MIC, false) ?: false) && audioGranted
        val useInternal = (intent?.getBooleanExtra(EXTRA_INTERNAL, false) ?: false) && audioGranted

        // Must happen first: Android kills the app if startForegroundService is not followed by this.
        goForeground(useMic, "Starting...")

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        val token = intent?.getStringExtra(EXTRA_TOKEN)
        if (resultCode == 0 || data == null || token == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        try {
            startStreaming(resultCode, data, token, useMic, useInternal)
        } catch (e: Exception) {
            Log.e(TAG, "could not start", e)
            stopStreaming()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopStreaming()
        Log.d(TAG, "service destroyed")
        super.onDestroy()
    }

    // ------------------------------------------------------------ notification

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("livehls")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun goForeground(withMic: Boolean, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_LOW))
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (withMic) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        startForeground(1, buildNotification(text), type)
    }

    private fun showText(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(1, buildNotification(text))
    }

    // ------------------------------------------------------------ start / stop

    private fun startStreaming(resultCode: Int, data: Intent, token: String, useMic: Boolean, useInternal: Boolean) {
        val dir = File(cacheDir, "hls")
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("no projection")
        // Android 14+ requires a callback before capturing; it also tells us when the user stops sharing.
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, null)
        projection = proj

        if (useMic) mic = createMic()
        if (useInternal) capture = createCapture(proj)
        val hasAudio = mic != null || capture != null
        Log.d(TAG, "audio: mic=${mic != null} internal=${capture != null}")

        writer = HlsWriter(dir, hasAudio)
        streamStartNs = System.nanoTime()
        running = true

        startVideo(proj)
        if (hasAudio) startAudio()

        server = HttpServer(dir, token, Config.PORT).also { it.start() }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "livehls:stream").also {
            it.acquire(8 * 60 * 60 * 1000L)
        }

        val first = Net.links(Config.PORT, token).firstOrNull()
        showText(first?.url ?: "Streaming (no network address found)")
        Log.d(TAG, "streaming, first link: ${first?.url}")
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "cleanup problem", e)
        }
    }

    private fun stopStreaming() {
        running = false
        safely { videoThread?.join(1500) }
        safely { audioThread?.join(1500) }
        videoThread = null
        audioThread = null
        safely { writer?.stop() }
        writer = null
        safely { server?.stop() }
        server = null
        safely { display?.release() }
        display = null
        safely { relay?.stop() }
        relay = null
        safely { videoCodec?.stop() }
        safely { videoCodec?.release() }
        videoCodec = null
        safely { audioCodec?.stop() }
        safely { audioCodec?.release() }
        audioCodec = null
        safely { mic?.stop() }
        safely { mic?.release() }
        mic = null
        safely { capture?.stop() }
        safely { capture?.release() }
        capture = null
        safely { projection?.stop() }
        projection = null
        safely { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    // ------------------------------------------------------------ video

    @Suppress("DEPRECATION")
    private fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            Pair(b.width(), b.height())
        } else {
            val dm = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun round16(x: Float): Int = maxOf(16, ((x.toInt() + 8) / 16) * 16)

    private fun startVideo(proj: MediaProjection) {
        val (sw, sh) = screenSize()
        val shortSide = minOf(sw, sh)
        val scale = if (shortSide > 720) 720f / shortSide else 1f
        val w = round16(sw * scale)
        val h = round16(sh * scale)

        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // a keyframe every second: segments can start anywhere
        // A still screen produces no new frames; repeat the last one so the stream keeps flowing.
        //
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encoderSurface = codec.createInputSurface()
        codec.start()
        videoCodec = codec

        val gl = GlFrameRelay(w, h, encoderSurface, 30)
        val surface = gl.start()
        relay = gl

        display = proj.createVirtualDisplay(
            "livehls", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface, null, null
        )
        val w2 = writer ?: throw IllegalStateException("no writer")
        videoThread = Thread({ videoLoop(codec, w2) }, "hls-video").also { it.start() }
        Log.d(TAG, "video ${w}x$h")
    }

    private fun nowUs(): Long = (System.nanoTime() - streamStartNs) / 1000

    private fun videoLoop(codec: MediaCodec, out: HlsWriter) {
        val info = MediaCodec.BufferInfo()
        var csd: ByteArray? = null // SPS + PPS, sent once by the encoder
        var firstCodecUs = -1L
        var anchorUs = 0L
        var lastUs = -1L
        var lastSyncNs = System.nanoTime()
        val t = System.nanoTime()
        if (t - lastSyncNs > 1_000_000_000L) {
            lastSyncNs = t
            safely {
                codec.setParameters(Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
            }
        }
        while (running) {
            val idx = try {
                codec.dequeueOutputBuffer(info, 20_000)
            } catch (e: Exception) {
                break
            }
            if (idx < 0) continue
            try {
                val buf = codec.getOutputBuffer(idx)
                if (buf != null && info.size > 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val bytes = ByteArray(info.size)
                    buf.get(bytes)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        csd = bytes
                    } else {
                        // Map the encoder's clock onto our shared timeline at the first frame.
                        if (firstCodecUs < 0) {
                            firstCodecUs = info.presentationTimeUs
                            anchorUs = nowUs()
                        }
                        var pts = anchorUs + (info.presentationTimeUs - firstCodecUs)
                        if (pts <= lastUs) pts = lastUs + 1
                        lastUs = pts
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        val unit = if (key && csd != null) csd + bytes else bytes
                        out.onVideo(pts, key, unit)
                    }
                }
            } finally {
                codec.releaseOutputBuffer(idx, false)
            }
        }
    }

    // ------------------------------------------------------------ audio

    private fun createMic(): AudioRecord? {
        return try {
            val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, 8192) * 4
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                null
            } else rec
        } catch (e: Exception) {
            Log.w(TAG, "mic unavailable", e)
            null
        }
    }

    private fun createCapture(proj: MediaProjection): AudioRecord? {
        return try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val rec = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(cfg)
                .setBufferSizeInBytes(65536)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                null
            } else rec
        } catch (e: Exception) {
            Log.w(TAG, "internal audio capture unavailable", e)
            null
        }
    }

    private fun startAudio() {
        val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2)
        af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        af.setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        audioCodec = codec

        mic?.startRecording()
        capture?.startRecording()
        val w = writer ?: throw IllegalStateException("no writer")
        audioThread = Thread({ audioLoop(codec, w) }, "hls-audio").also { it.start() }
    }

    /** Reads whatever is available without blocking; pads with silence if the source is a bit short. */
    private fun readAvailable(rec: AudioRecord, buf: ShortArray, count: Int) {
        var got = 0
        while (got < count) {
            val n = rec.read(buf, got, count - got, AudioRecord.READ_NON_BLOCKING)
            if (n <= 0) break
            got += n
        }
        if (got < count) java.util.Arrays.fill(buf, got, count, 0.toShort())
    }

    private fun clamp(v: Int): Short = (if (v > 32767) 32767 else if (v < -32768) -32768 else v).toShort()

    /**
     * Paced by the wall clock, not by the microphone, so internal-audio-only still works.
     * Every tick takes 1024 samples from each source, mixes them to stereo, and feeds the AAC encoder.
     */
    private fun audioLoop(codec: MediaCodec, out: HlsWriter) {
        val mono = ShortArray(AAC_FRAME)
        val inter = ShortArray(AAC_FRAME * 2)
        val mix = ShortArray(AAC_FRAME * 2)
        val info = MediaCodec.BufferInfo()
        val frameNs = 1_000_000_000L * AAC_FRAME / SAMPLE_RATE
        val startNs = System.nanoTime()
        val baseUs = (startNs - streamStartNs) / 1000
        var frames = 0L
        while (running) {
            val dueNs = startNs + (frames + 1) * frameNs + AUDIO_DELAY_NS
            val waitNs = dueNs - System.nanoTime()
            if (waitNs > 0) {
                try {
                    Thread.sleep(waitNs / 1_000_000, (waitNs % 1_000_000).toInt())
                } catch (e: InterruptedException) {
                    break
                }
            }
            val m = mic
            val c = capture
            if (m != null) readAvailable(m, mono, AAC_FRAME)
            if (c != null) readAvailable(c, inter, AAC_FRAME * 2)
            for (i in 0 until AAC_FRAME) {
                var l = 0
                var r = 0
                if (c != null) {
                    l = inter[2 * i].toInt()
                    r = inter[2 * i + 1].toInt()
                }
                if (m != null) {
                    val s = mono[i].toInt()
                    l += s
                    r += s
                }
                mix[2 * i] = clamp(l)
                mix[2 * i + 1] = clamp(r)
            }

            val ptsUs = baseUs + frames * 1_000_000L * AAC_FRAME / SAMPLE_RATE
            try {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val bb = codec.getInputBuffer(inIdx)
                    if (bb != null) {
                        bb.clear()
                        bb.order(ByteOrder.LITTLE_ENDIAN)
                        bb.asShortBuffer().put(mix, 0, AAC_FRAME * 2)
                        codec.queueInputBuffer(inIdx, 0, AAC_FRAME * 4, ptsUs, 0)
                    }
                }
                drainAudio(codec, info, out)
            } catch (e: Exception) {
                Log.w(TAG, "audio encode problem", e)
                break
            }
            frames++
        }
    }

    private fun drainAudio(codec: MediaCodec, info: MediaCodec.BufferInfo, out: HlsWriter) {
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, 0)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (idx < 0) continue
            try {
                val buf = codec.getOutputBuffer(idx)
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (buf != null && info.size > 0 && !isConfig) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val frame = ByteArray(info.size)
                    buf.get(frame)
                    out.onAudio(info.presentationTimeUs, adtsHeader(frame.size) + frame)
                }
            } finally {
                codec.releaseOutputBuffer(idx, false)
            }
        }
    }
}
