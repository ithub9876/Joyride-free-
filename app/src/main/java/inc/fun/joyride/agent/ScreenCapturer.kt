package inc.`fun`.joyride.agent

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Size
import inc.`fun`.joyride.agent.provider.ImageFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Native MediaProjection + VirtualDisplay + ImageReader capture pipeline.
 * Produces JPEG frames bounded cleanly to <= 1024px long edge alongside 96x60 luma thumbnails.
 */
class ScreenCapturer(
    context: Context,
    resultCode: Int,
    projectionData: Intent,
    screenWidth: Int,
    screenHeight: Int,
    private val densityDpi: Int = context.resources.displayMetrics.densityDpi.takeIf { it > 0 }
        ?: DisplayMetrics.DENSITY_DEFAULT,
    private val onStopped: () -> Unit = {}
) : AutoCloseable {

    data class CapturedScreen(
        val frame: ImageFrame,
        val grayThumb: ByteArray,
        val capturedAtMs: Long
    )

    private val handlerThread = HandlerThread("JoyrideScreenCapture").apply { start() }
    private val handler = Handler(handlerThread.looper)
    private val projectionManager = context.getSystemService(MediaProjectionManager::class.java)!!
    private val projection: MediaProjection = checkNotNull(
        projectionManager.getMediaProjection(resultCode, projectionData)
    ) { "MediaProjection session could not be initialized" }

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var captureSize: Size = fitCaptureSize(screenWidth, screenHeight)
    private val latestCapture = AtomicReference<CapturedScreen?>(null)
    @Volatile
    private var pendingWaiter: kotlinx.coroutines.CompletableDeferred<CapturedScreen?>? = null
    @Volatile
    private var paused = false
    @Volatile
    private var lastExtractAtMs = 0L
    @Volatile
    private var closed = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            closed = true
            pendingWaiter?.complete(null)
            onStopped()
        }
    }

    init {
        projection.registerCallback(projectionCallback, handler)
        setupSurface(captureSize)
    }

    fun setPaused(pause: Boolean) {
        paused = pause
    }

    @Synchronized
    fun resize(screenWidth: Int, screenHeight: Int) {
        if (closed) return
        val next = fitCaptureSize(screenWidth, screenHeight)
        if (next == captureSize) return
        captureSize = next
        latestCapture.set(null)
        teardownSurface()
        setupSurface(next)
    }

    suspend fun awaitFreshFrame(timeoutMs: Long = 1_400L): CapturedScreen? {
        if (closed) return null
        paused = false
        val polled = withContext(Dispatchers.IO) { pollLatestFrame() }
        if (polled != null) return polled

        val existing = latestCapture.get()
        if (existing != null) return existing

        val waiter = kotlinx.coroutines.CompletableDeferred<CapturedScreen?>()
        pendingWaiter = waiter
        val immediate = withContext(Dispatchers.IO) { pollLatestFrame() }
        if (immediate != null) {
            pendingWaiter = null
            return immediate
        }
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { waiter.await() }
            ?: latestCapture.get()
            ?: withContext(Dispatchers.IO) { pollLatestFrame() }
    }

    private fun setupSurface(size: Size) {
        val reader = ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            if (closed) return@setOnImageAvailableListener
            val waiter = pendingWaiter
            val now = android.os.SystemClock.elapsedRealtime()
            if (paused && waiter == null) {
                runCatching { r.acquireLatestImage()?.close() }
                return@setOnImageAvailableListener
            }
            if (waiter == null && now - lastExtractAtMs < MIN_BACKGROUND_INTERVAL_MS) {
                // Keep the latest surface frame queued without burning CPU on 60fps JPEG encoding during animations.
                return@setOnImageAvailableListener
            }
            extractFromReader(r)?.let { captured ->
                lastExtractAtMs = now
                latestCapture.set(captured)
                if (waiter != null) {
                    pendingWaiter = null
                    waiter.complete(captured)
                }
            }
        }, handler)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "joyride_screen",
            size.width,
            size.height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun pollLatestFrame(): CapturedScreen? {
        val reader = imageReader ?: return null
        return extractFromReader(reader)?.also {
            lastExtractAtMs = android.os.SystemClock.elapsedRealtime()
            latestCapture.set(it)
        }
    }

    private fun extractFromReader(reader: ImageReader): CapturedScreen? {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return null
        return image.use { img ->
            val plane = img.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val w = img.width
            val h = img.height
            if (w <= 0 || h <= 0 || pixelStride <= 0) return null

            val rowPadding = rowStride - pixelStride * w
            val bmpWidth = w + (rowPadding / pixelStride).coerceAtLeast(0)
            val fullBitmap = Bitmap.createBitmap(bmpWidth, h, Bitmap.Config.ARGB_8888)
            fullBitmap.copyPixelsFromBuffer(buffer)
            val cropped = if (bmpWidth != w) {
                Bitmap.createBitmap(fullBitmap, 0, 0, w, h).also { fullBitmap.recycle() }
            } else {
                fullBitmap
            }
            try {
                val thumb = ChangeGate.downsampleGray(cropped)
                val out = ByteArrayOutputStream(24 * 1024)
                cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                CapturedScreen(
                    frame = ImageFrame(jpeg = out.toByteArray(), width = w, height = h),
                    grayThumb = thumb,
                    capturedAtMs = System.currentTimeMillis()
                )
            } finally {
                cropped.recycle()
            }
        }
    }

    private fun teardownSurface() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        pendingWaiter?.complete(null)
        pendingWaiter = null
        teardownSurface()
        runCatching { projection.unregisterCallback(projectionCallback) }
        runCatching { projection.stop() }
        handlerThread.quitSafely()
    }

    companion object {
        private const val MAX_EDGE = 896
        private const val JPEG_QUALITY = 68
        private const val MIN_BACKGROUND_INTERVAL_MS = 350L

        fun fitCaptureSize(screenWidth: Int, screenHeight: Int): Size {
            val sw = screenWidth.coerceAtLeast(2)
            val sh = screenHeight.coerceAtLeast(2)
            val longEdge = maxOf(sw, sh)
            val scale = if (longEdge <= MAX_EDGE) 1f else MAX_EDGE.toFloat() / longEdge
            val w = ((sw * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
            val h = ((sh * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
            return Size(w, h)
        }
    }
}
