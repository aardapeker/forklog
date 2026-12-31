package com.aardapeker.forklog

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import java.nio.ByteBuffer

/**
 * The phone screen as H.264 from the hardware encoder: MediaProjection → VirtualDisplay → MediaCodec's input surface.
 * Each output buffer goes to the PC as one chunk: [flags: 1 config, 2 key][pts µs, u64 BE][Annex-B bytes].
 * Apps that block capture (FLAG_SECURE: banking, DRM video, passwords) show up black; that's Android's choice.
 */
class ScreenStream(
    private val context: Context,
    private val projection: MediaProjection,
    /** Called on the encoder thread before the first frame, with the video size. */
    private val onReady: (width: Int, height: Int) -> Unit,
    private val send: (ByteArray) -> Unit,
    private val onEnd: (String) -> Unit,
) {
    @Volatile private var running = false
    private var codec: MediaCodec? = null
    private var display: VirtualDisplay? = null
    var width = 0
        private set
    var height = 0
        private set

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = end("Screen sharing was stopped on the phone")
    }

    fun start() {
        val bounds = context.getSystemService(WindowManager::class.java)!!.currentWindowMetrics.bounds
        // at most 1280 on the long side (720p class) keeps it smooth and cool; sizes in steps of 16 suit every encoder
        val scale = minOf(1f, LONG_SIDE.toFloat() / maxOf(bounds.width(), bounds.height()))
        width = ((bounds.width() * scale).toInt() / 16 * 16).coerceAtLeast(16)
        height = ((bounds.height() * scale).toInt() / 16 * 16).coerceAtLeast(16)

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000) // a still screen still sends 5 frames/s
            setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = c.createInputSurface()
        c.start()
        codec = c
        running = true

        // Android 14+: the callback must be registered before the virtual display is created
        projection.registerCallback(callback, Handler(Looper.getMainLooper()))
        display = projection.createVirtualDisplay(
            "Forklog", width, height, context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
        )
        Thread({ drain(c) }, "forklog-screen").start()
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            onReady(width, height)
            while (running) {
                val index = c.dequeueOutputBuffer(info, 100_000)
                if (index < 0) continue
                val buf: ByteBuffer? = c.getOutputBuffer(index)
                if (buf != null && info.size > 0) {
                    if (info.size > MAX_FRAME) {
                        // too big for one frame of the protocol: skip it and ask for a fresh keyframe
                        c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                    } else {
                        var flags = 0
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) flags = flags or 1
                        if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) flags = flags or 2
                        val out = ByteBuffer.allocate(9 + info.size).put(flags.toByte()).putLong(info.presentationTimeUs)
                        buf.position(info.offset).limit(info.offset + info.size)
                        out.put(buf)
                        send(out.array()) // blocks when Wi-Fi is slow; the encoder then drops frames by itself
                    }
                }
                c.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } catch (e: Exception) {
            if (running) {
                Log.w("Forklog", "screen stopped: ${e.javaClass.simpleName}")
                end("The phone's video encoder stopped")
            }
        } finally {
            try { c.stop() } catch (_: Exception) {}
            c.release()
        }
    }

    /** Safe to call more than once and from any thread. */
    fun stop() {
        if (!running) return
        running = false
        try { display?.release() } catch (_: Exception) {}
        try { projection.unregisterCallback(callback) } catch (_: Exception) {}
        try { projection.stop() } catch (_: Exception) {}
    }

    private fun end(reason: String) {
        if (!running) return
        stop()
        onEnd(reason)
    }

    companion object {
        private const val LONG_SIDE = 1280
        private const val BITRATE = 3_000_000
        private const val FPS = 30
        private const val MAX_FRAME = 1_000_000 // under the protocol's 1 MiB frame limit
    }
}
