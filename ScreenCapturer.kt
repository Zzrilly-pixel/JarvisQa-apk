package com.erictech.jarvis.android.screen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Screen frames from Android's MediaProjection (the system shows its own permission dialog and a status-bar
 * indicator while this runs). Frames are downscaled and JPEG-compressed, and [nextChangedFrame] returns one only when
 * the screen visibly changed since the last one handed out: that is the whole battery/data saving strategy.
 * Secure windows (banking, password screens) come out black by Android's design.
 */
class ScreenCapturer(
    ctx: Context,
    private val projection: MediaProjection,
    maxDim: Int,
    private val quality: Int,
    private val onEnded: () -> Unit,
) {
    private val thread = HandlerThread("jarvis-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val width: Int
    private val height: Int
    private val reader: ImageReader
    private var display: VirtualDisplay? = null
    private var lastBitmap: Bitmap? = null
    private var lastSentThumb: IntArray? = null
    @Volatile private var paused = false
    @Volatile private var stopped = false

    init {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        val scale = min(1f, maxDim.toFloat() / max(dm.widthPixels, dm.heightPixels))
        width = max(2, (dm.widthPixels * scale).toInt() and 1.inv())
        height = max(2, (dm.heightPixels * scale).toInt() and 1.inv())
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        // Android 14 requires a callback to be registered before the first virtual display.
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { if (!stopped) { stopped = true; onEnded() } }
        }, handler)
        display = projection.createVirtualDisplay(
            "jarvis-live", width, height, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, handler,
        )
    }

    /** While paused nothing is rendered into the reader at all. */
    fun pause() { paused = true; display?.surface = null }
    fun resume() { paused = false; display?.surface = reader.surface }
    val isPaused get() = paused

    private fun grab(): Bitmap? {
        if (paused || stopped) return lastBitmap
        val image = try { reader.acquireLatestImage() } catch (e: Exception) { null } ?: return lastBitmap
        try {
            val plane = image.planes[0]
            val rowPadding = plane.rowStride - plane.pixelStride * width
            val wide = Bitmap.createBitmap(width + rowPadding / plane.pixelStride, height, Bitmap.Config.ARGB_8888)
            wide.copyPixelsFromBuffer(plane.buffer)
            val bmp = Bitmap.createBitmap(wide, 0, 0, width, height)
            if (bmp !== wide) wide.recycle()
            lastBitmap?.recycle()
            lastBitmap = bmp
            return bmp
        } finally {
            image.close()
        }
    }

    private fun jpeg(b: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    /** The newest frame as JPEG, whether or not it changed (used when the user asks a question). Null before the first frame. */
    @Synchronized
    fun latestJpeg(): ByteArray? = grab()?.let { jpeg(it) }

    /** A JPEG only if the screen changed noticeably since the last one returned here, else null. */
    @Synchronized
    fun nextChangedFrame(force: Boolean = false): ByteArray? {
        val b = grab() ?: return null
        val t = IntArray(16 * 28)
        val small = Bitmap.createScaledBitmap(b, 16, 28, true)
        small.getPixels(t, 0, 16, 0, 0, 16, 28)
        small.recycle()
        val prev = lastSentThumb
        if (!force && prev != null) {
            var diff = 0L
            for (i in t.indices) {
                val a = t[i]; val c = prev[i]
                diff += abs(((a shr 16) and 255) - ((c shr 16) and 255)) + abs(((a shr 8) and 255) - ((c shr 8) and 255)) + abs((a and 255) - (c and 255))
            }
            if (diff / (t.size * 3) < 3) return null // under ~1% average change: same screen
        }
        lastSentThumb = t
        return jpeg(b)
    }

    @Synchronized
    fun stop() {
        stopped = true
        try { display?.release() } catch (e: Exception) {}
        try { reader.close() } catch (e: Exception) {}
        try { projection.stop() } catch (e: Exception) {}
        lastBitmap?.recycle(); lastBitmap = null
        thread.quitSafely()
    }
}
