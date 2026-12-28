package com.example.system

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.system.Os
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.lang.reflect.Method
import java.security.MessageDigest
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Root-privileged Virtual Display daemon invoked via `app_process`.
 * Uses pure reflection against standard Android framework services so it compiles
 * against the public Android SDK while creating public/trusted virtual displays
 * accessible to `am start --display <id>` and `input -d <id>`.
 *
 * Binds strictly to 127.0.0.1 (loopback only).
 */
object RootVirtualDisplayDaemon {

    const val DEFAULT_PORT = 18082
    const val PROTOCOL_VERSION = "v21"
    const val BINDER_DESCRIPTOR = "com.example.system.IRootVirtualDisplaySurface"
    const val TX_ATTACH_SURFACE = 2 // IBinder.FIRST_CALL_TRANSACTION + 1
    const val TX_DETACH_SURFACE = 3 // IBinder.FIRST_CALL_TRANSACTION + 2
    const val TX_GET_SESSION_INFO = 4 // IBinder.FIRST_CALL_TRANSACTION + 3
    const val METHOD_REGISTER_BINDER = "register_daemon_binder"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_BINDER = "binder"
    private const val SYSTEM_UID = 1000
    private const val SHELL_UID = 2000
    private val uidLock = Any()
    private val textInjectLock = Any()
    private const val VIRTUAL_DISPLAY_FLAG_PUBLIC = 1
    private const val VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY = 8
    private const val VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 64
    private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1024
    private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
    private const val INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH = 2
    private const val DISPLAY_IME_POLICY_HIDE = 2
    private const val MIN_FRAME_ENCODE_INTERVAL_MS = 100L
    private const val CROP_REFRESH_TTL_MS = 6_500L
    private const val IDLE_BUFFER_TTL_MS = 45_000L
    private const val IDLE_BUFFER_SWEEP_INTERVAL_MS = 15_000L

    @Volatile
    private var authToken: String = ""

    @Volatile
    private var targetAppPkg: String = ""

    @Volatile
    private var activeServer: ServerSocket? = null

    private val running = AtomicBoolean(true)
    private val sessions = ConcurrentHashMap<String, DisplaySession>()
    // Cached game-window crop rects from `dumpsys window windows` (shared across displays, 3s TTL)
    private val cropRefreshLock = Any()
    @Volatile
    private var lastCropRefreshMs: Long = 0L
    private val cropRectByDisplay = ConcurrentHashMap<Int, IntArray>()
    // Lock order when nested: always createLock -> uidLock
    private val createLock = Any()
    private val workerIdx = AtomicInteger(1)
    private val clientPool: ExecutorService = Executors.newFixedThreadPool(
        8,
        ThreadFactory { r ->
            Thread(r, "ice_vdisp_cli_${workerIdx.getAndIncrement()}").apply { isDaemon = true }
        }
    )
    private val handlerThread = HandlerThread("ice_vdisp_frames").apply { start() }
    private val imageHandler = Handler(handlerThread.looper)
    private val directExecutor = Executor { cmd -> imageHandler.post(cmd) }
    private val idleBufferSweepRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val nowMs = System.currentTimeMillis()
            sessions.values.forEach { session ->
                session.releaseCaptureBuffersIfIdle(nowMs)
            }
            if (running.get()) {
                imageHandler.postDelayed(this, IDLE_BUFFER_SWEEP_INTERVAL_MS)
            }
        }
    }

    private class DisplaySession(
        val key: String,
        val displayId: Int,
        val width: Int,
        val height: Int,
        val dpi: Int,
        val imageReader: ImageReader,
        val virtualDisplay: VirtualDisplay?,
        val releaseFn: () -> Unit,
        val setSurfaceFn: ((Surface?) -> Boolean)? = null
    ) {
        val lastJpeg = AtomicReference<ByteArray?>(null)
        val lastFrameCrop = AtomicReference<IntArray?>(null)
        val lastFrameMs = AtomicReference(0L)
        private val captureLock = Any()
        private val surfaceLock = Any()
        @Volatile
        private var attachedSurface: Surface? = null
        @Volatile
        private var surfacePaused: Boolean = false
        private var attachedDeathToken: IBinder? = null
        private var attachedDeathRecipient: IBinder.DeathRecipient? = null
        private var reusableRawBmp: Bitmap? = null
        private var reusableCropBmp: Bitmap? = null
        private var reusablePixels: IntArray? = null
        private var reusableRowBytes: ByteArray? = null
        @Volatile
        private var lastFrameRequestMs: Long = 0L
        private val reusableBaos = ByteArrayOutputStream(32 * 1024)

        private fun releaseCaptureBuffersLocked() {
            lastJpeg.set(null)
            lastFrameCrop.set(null)
            lastFrameMs.set(0L)
            lastFrameRequestMs = 0L
            try {
                if (reusableRawBmp?.isRecycled == false) reusableRawBmp?.recycle()
            } catch (_: Throwable) {
            }
            reusableRawBmp = null
            try {
                if (reusableCropBmp?.isRecycled == false) reusableCropBmp?.recycle()
            } catch (_: Throwable) {
            }
            reusableCropBmp = null
            reusablePixels = null
            reusableRowBytes = null
            runCatching { reusableBaos.reset() }
        }

        private fun releaseCaptureBuffers() {
            synchronized(captureLock) {
                releaseCaptureBuffersLocked()
            }
        }

        fun releaseCaptureBuffersIfIdle(nowMs: Long, ttlMs: Long = IDLE_BUFFER_TTL_MS) {
            val lastReq = lastFrameRequestMs
            if (lastReq <= 0L || (nowMs - lastReq) < ttlMs) return
            synchronized(captureLock) {
                if (lastFrameRequestMs <= 0L || (nowMs - lastFrameRequestMs) < ttlMs) return
                releaseCaptureBuffersLocked()
            }
        }

        fun setSurfacePaused(paused: Boolean): Boolean = synchronized(surfaceLock) {
            if (attachedSurface != null) {
                // Never detach a live Direct GPU Surface while the user is actively viewing it
                surfacePaused = false
                return@synchronized false
            }
            if (surfacePaused == paused) {
                if (paused) releaseCaptureBuffers()
                return@synchronized true
            }
            val targetSurface = if (paused) null else imageReader.surface
            val applied = applySurface(targetSurface)
            if (applied) {
                surfacePaused = paused
                if (paused) {
                    releaseCaptureBuffers()
                }
            }
            applied
        }

        fun canAttachDirectSurface(): Boolean = setSurfaceFn != null || virtualDisplay != null

        fun isDirectSurfaceAttached(): Boolean = attachedSurface != null

        private fun applySurface(surface: Surface?): Boolean {
            val fn = setSurfaceFn
            if (fn != null) {
                return runCatching { fn(surface) }.getOrDefault(false)
            }
            val vd = virtualDisplay ?: return false
            return runCatching {
                vd.setSurface(surface)
                true
            }.getOrDefault(false)
        }

        fun attachDirectSurface(surface: Surface?, deathToken: IBinder?): Boolean = synchronized(surfaceLock) {
            if (surface == null || !surface.isValid || !canAttachDirectSurface()) {
                runCatching { surface?.release() }
                return@synchronized false
            }
            if (!applySurface(surface)) {
                runCatching { surface.release() }
                return@synchronized false
            }
            val oldSurface = attachedSurface
            val oldToken = attachedDeathToken
            val oldRecipient = attachedDeathRecipient
            attachedSurface = surface
            surfacePaused = false
            attachedDeathToken = null
            attachedDeathRecipient = null
            if (oldToken != null && oldRecipient != null) {
                runCatching { oldToken.unlinkToDeath(oldRecipient, 0) }
            }
            if (oldSurface != null && oldSurface !== surface) {
                runCatching { oldSurface.release() }
            }
            if (deathToken != null) {
                val recipient = IBinder.DeathRecipient {
                    detachDirectSurface()
                }
                val linked = runCatching {
                    deathToken.linkToDeath(recipient, 0)
                    true
                }.getOrDefault(false)
                if (linked) {
                    attachedDeathToken = deathToken
                    attachedDeathRecipient = recipient
                }
            }
            // Free CPU JPEG/Bitmap buffers while rendering directly to the viewer GPU Surface
            releaseCaptureBuffers()
            true
        }

        fun detachDirectSurface() = synchronized(surfaceLock) {
            val oldSurface = attachedSurface ?: return@synchronized
            val oldToken = attachedDeathToken
            val oldRecipient = attachedDeathRecipient
            attachedSurface = null
            attachedDeathToken = null
            attachedDeathRecipient = null
            if (oldToken != null && oldRecipient != null) {
                runCatching { oldToken.unlinkToDeath(oldRecipient, 0) }
            }
            runCatching { applySurface(if (surfacePaused) null else imageReader.surface) }
            runCatching { oldSurface.release() }
        }

        fun isAlive(): Boolean {
            return try {
                val vdDisplay = virtualDisplay?.display
                if (vdDisplay != null) {
                    if (!vdDisplay.isValid) return false
                }
                val dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal")
                val dmg = dmgCls.getMethod("getInstance").invoke(null) ?: return (vdDisplay?.isValid == true)
                val realDisp = dmgCls.getMethod("getRealDisplay", Int::class.javaPrimitiveType)
                    .invoke(dmg, displayId) as? android.view.Display
                realDisp != null && realDisp.isValid
            } catch (_: Throwable) {
                virtualDisplay?.display?.isValid == true
            }
        }

        private fun ensureBitmap(existing: Bitmap?, w: Int, h: Int): Bitmap {
            if (existing != null && !existing.isRecycled && existing.width == w && existing.height == h) {
                return existing
            }
            if (existing != null && !existing.isRecycled) {
                existing.recycle()
            }
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }

        fun captureLatestJpegWithCrop(quality: Int = 65): Pair<ByteArray, IntArray>? = synchronized(captureLock) {
            // Skip ImageReader polling while a direct zero-copy GPU Surface is attached or surface is paused.
            if (attachedSurface != null || surfacePaused) {
                return@synchronized cachedFrameWithCrop()
            }
            val nowMs = System.currentTimeMillis()
            lastFrameRequestMs = nowMs
            val prevMs = lastFrameMs.get()
            if (prevMs > 0L && (nowMs - prevMs) < MIN_FRAME_ENCODE_INTERVAL_MS) {
                cachedFrameWithCrop()?.let { return@synchronized it }
            }
            var img: Image? = null
            try {
                // On-demand capture only: avoids compressing 30-60 unused frames/sec per display
                img = imageReader.acquireLatestImage()
                if (img != null) {
                    val plane = img.planes.firstOrNull() ?: return@synchronized cachedFrameWithCrop()
                    val buffer = plane.buffer
                    buffer.rewind()
                    val imgW = img.width.coerceAtLeast(1)
                    val imgH = img.height.coerceAtLeast(1)
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    if (pixelStride <= 0 || rowStride <= 0) {
                        return@synchronized cachedFrameWithCrop()
                    }
                    val minRequired = rowStride * (imgH - 1) + pixelStride * imgW
                    var finalBmp: Bitmap
                    if (pixelStride == 4 && buffer.remaining() >= rowStride * imgH) {
                        val rowPadding = (rowStride - pixelStride * imgW).coerceAtLeast(0)
                        val paddedWidth = imgW + (rowPadding / pixelStride)
                        val rawBmp = ensureBitmap(reusableRawBmp, paddedWidth, imgH)
                        reusableRawBmp = rawBmp
                        rawBmp.copyPixelsFromBuffer(buffer)
                        if (paddedWidth != imgW) {
                            val srcPixels = imgW * imgH
                            val pxBuf = reusablePixels?.takeIf { it.size >= srcPixels }
                                ?: IntArray(srcPixels).also { reusablePixels = it }
                            rawBmp.getPixels(pxBuf, 0, imgW, 0, 0, imgW, imgH)
                            val tightBmp = ensureBitmap(reusableCropBmp, imgW, imgH)
                            reusableCropBmp = tightBmp
                            tightBmp.setPixels(pxBuf, 0, imgW, 0, 0, imgW, imgH)
                            finalBmp = tightBmp
                        } else {
                            finalBmp = rawBmp
                        }
                    } else if (pixelStride == 4 && buffer.remaining() >= minRequired) {
                        // Safe row-by-row copy when last row has no trailing padding (common on Android 10 GPUs)
                        val bmp = ensureBitmap(reusableRawBmp, imgW, imgH)
                        reusableRawBmp = bmp
                        val neededPx = imgW * imgH
                        val pixels = reusablePixels?.takeIf { it.size >= neededPx }
                            ?: IntArray(neededPx).also { reusablePixels = it }
                        val neededRow = imgW * 4
                        val rowBytes = reusableRowBytes?.takeIf { it.size >= neededRow }
                            ?: ByteArray(neededRow).also { reusableRowBytes = it }
                        for (y in 0 until imgH) {
                            buffer.position(y * rowStride)
                            buffer.get(rowBytes, 0, neededRow)
                            val rowOffset = y * imgW
                            var i = 0
                            var x = 0
                            while (x < imgW) {
                                val r = rowBytes[i].toInt() and 0xFF
                                val g = rowBytes[i + 1].toInt() and 0xFF
                                val b = rowBytes[i + 2].toInt() and 0xFF
                                val a = rowBytes[i + 3].toInt() and 0xFF
                                pixels[rowOffset + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                                i += 4
                                x++
                            }
                        }
                        bmp.setPixels(pixels, 0, imgW, 0, 0, imgW, imgH)
                        finalBmp = bmp
                    } else {
                        return@synchronized cachedFrameWithCrop()
                    }
                    // Refresh cached visible game-window bounds at most once every 6.5s across all displays
                    refreshWindowCropsIfNeeded()
                    val appliedCrop = intArrayOf(0, 0, imgW, imgH)
                    val targetCrop = cropRectByDisplay[displayId]
                    if (targetCrop != null && targetCrop.size == 4) {
                        val cl = targetCrop[0].coerceIn(0, imgW - 1)
                        val ct = targetCrop[1].coerceIn(0, imgH - 1)
                        val cr = targetCrop[2].coerceIn(cl + 1, imgW)
                        val cb = targetCrop[3].coerceIn(ct + 1, imgH)
                        val cw = cr - cl
                        val ch = cb - ct
                        val coversAlmostAll = cw * ch >= (imgW * imgH * 96L / 100L)
                        if (cw >= 40 && ch >= 24 && !coversAlmostAll) {
                            val neededCropPx = cw * ch
                            val cropPx = reusablePixels?.takeIf { it.size >= neededCropPx }
                                ?: IntArray(neededCropPx).also { reusablePixels = it }
                            finalBmp.getPixels(cropPx, 0, cw, cl, ct, cw, ch)
                            val croppedBmp = ensureBitmap(reusableCropBmp, cw, ch)
                            reusableCropBmp = croppedBmp
                            croppedBmp.setPixels(cropPx, 0, cw, 0, 0, cw, ch)
                            finalBmp = croppedBmp
                            appliedCrop[0] = cl
                            appliedCrop[1] = ct
                            appliedCrop[2] = cr
                            appliedCrop[3] = cb
                        }
                    }
                    reusableBaos.reset()
                    finalBmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 90), reusableBaos)
                    val bytes = reusableBaos.toByteArray()
                    lastJpeg.set(bytes)
                    lastFrameCrop.set(appliedCrop)
                    lastFrameMs.set(System.currentTimeMillis())
                    return bytes to appliedCrop
                }
            } catch (_: Throwable) {
                // Fall back to last cached frame below
            } finally {
                try {
                    img?.close()
                } catch (_: Throwable) {
                }
            }
            return@synchronized cachedFrameWithCrop()
        }

        private fun cachedFrameWithCrop(): Pair<ByteArray, IntArray>? {
            val bytes = lastJpeg.get() ?: return null
            val crop = lastFrameCrop.get() ?: intArrayOf(0, 0, width, height)
            return bytes to crop
        }

        fun close() {
            detachDirectSurface()
            cropRectByDisplay.remove(displayId)
            releaseCaptureBuffers()
            try {
                releaseFn()
            } catch (_: Throwable) {
            }
            try {
                virtualDisplay?.release()
            } catch (_: Throwable) {
            }
            try {
                imageReader.close()
            } catch (_: Throwable) {
            }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper()
        }
        // Must initialize ActivityThread system context on the main thread (with Looper prepared)
        // to avoid RuntimeException: Can't create handler inside thread that has not called Looper.prepare().
        initSystemContextOnCurrentThread()
        val preferredPort = args.firstOrNull()?.toIntOrNull()?.takeIf { it in 1024..65535 } ?: DEFAULT_PORT
        authToken = System.getenv("ICE_VDISP_TOKEN")?.trim()?.takeIf { it.isNotEmpty() }
            ?: args.getOrNull(1)?.trim().orEmpty()
        targetAppPkg = System.getenv("ICE_VDISP_APP_PKG")?.trim()?.takeIf { it.isNotEmpty() }
            ?: args.getOrNull(2)?.trim().orEmpty()
        var server: ServerSocket? = null
        var boundPort = -1
        var lastBindErr: Throwable? = null
        val loopbackIpv4 = InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1))
        val candidatePorts = (listOf(preferredPort) + (DEFAULT_PORT..(DEFAULT_PORT + 17))).distinct()
        try {
            for (candidate in candidatePorts) {
                try {
                    val s = ServerSocket()
                    s.reuseAddress = true
                    s.bind(java.net.InetSocketAddress(loopbackIpv4, candidate), 64)
                    server = s
                    activeServer = s
                    boundPort = candidate
                    break
                } catch (be: java.net.BindException) {
                    lastBindErr = be
                }
            }
            if (server == null || boundPort <= 0) {
                throw lastBindErr ?: IllegalStateException("No free loopback port in $DEFAULT_PORT..${DEFAULT_PORT + 17}")
            }
            val binderPushed = if (targetAppPkg.isNotEmpty()) pushBinderToApp(targetAppPkg) else false
            println("READY $PROTOCOL_VERSION $boundPort host=${loopbackIpv4.hostAddress} uid=${Os.getuid()} euid=${Os.geteuid()} sdk=${Build.VERSION.SDK_INT} ctx=${cachedSystemContext != null} binder=$binderPushed")
            System.out.flush()
            imageHandler.postDelayed(idleBufferSweepRunnable, IDLE_BUFFER_SWEEP_INTERVAL_MS)
            while (running.get()) {
                val client = try {
                    server.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
                try {
                    clientPool.execute { handleClient(client) }
                } catch (_: Throwable) {
                    runCatching { client.close() }
                }
            }
        } catch (t: Throwable) {
            System.err.println("FATAL ${t.javaClass.simpleName}: ${t.message}")
            System.err.flush()
        } finally {
            imageHandler.removeCallbacks(idleBufferSweepRunnable)
            sessions.values.forEach { it.close() }
            sessions.clear()
            try {
                clientPool.shutdownNow()
            } catch (_: Throwable) {
            }
            try {
                activeServer = null
                server?.close()
            } catch (_: Throwable) {
            }
            try {
                handlerThread.quitSafely()
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 10_000
            val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
            var rawLine = readLineAscii(input) ?: return

            // Optional per-daemon loopback auth token prefix: "AUTH <token> <CMD> ..."
            var suppliedToken = ""
            if (rawLine.startsWith("AUTH ")) {
                val tokParts = rawLine.split(' ', limit = 3)
                suppliedToken = tokParts.getOrNull(1).orEmpty()
                rawLine = tokParts.getOrNull(2).orEmpty()
            }

            val parts = rawLine.trim().split(' ')
            if (parts.isEmpty() || parts[0].isBlank()) return
            val cmd = parts[0].uppercase()

            if (cmd == "PING") {
                val authState = if (authToken.isEmpty() || tokenMatches(suppliedToken)) "AUTH_OK" else "AUTH_FAIL"
                writeLine(output, "PONG $PROTOCOL_VERSION ${sessions.size} $authState")
                return
            }

            if (authToken.isNotEmpty() && !tokenMatches(suppliedToken)) {
                writeLine(output, "ERR unauthorized")
                return
            }

            when (cmd) {
                "LIST" -> {
                    val body = sessions.entries.joinToString(",") { "${it.key}=${it.value.displayId}" }
                    writeLine(output, "OK $body")
                }

                "CREATE" -> {
                    val key = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
                    val w = parts.getOrNull(2)?.toIntOrNull()?.coerceIn(320, 1920) ?: 640
                    val h = parts.getOrNull(3)?.toIntOrNull()?.coerceIn(180, 1080) ?: 360
                    val dpi = parts.getOrNull(4)?.toIntOrNull()?.coerceIn(100, 480) ?: 160
                    if (key == null) {
                        writeLine(output, "ERR missing key")
                        return
                    }
                    val res = synchronized(createLock) {
                        if (!running.get()) {
                            return@synchronized "ERR shutting_down"
                        }
                        val existing = sessions[key]
                        if (existing != null && existing.displayId > 0) {
                            if (existing.isAlive() && existing.width == w && existing.height == h && existing.dpi == dpi) {
                                return@synchronized "OK ${existing.displayId}"
                            }
                            // Clean up invalidated or resized display before recreating
                            sessions.remove(key)?.close()
                        }
                        createSession(key, w, h, dpi)
                    }
                    writeLine(output, res)
                }

                "DESTROY" -> {
                    val key = parts.getOrNull(1).orEmpty()
                    val removed = synchronized(createLock) {
                        sessions.remove(key)
                    }
                    removed?.close()
                    writeLine(output, "OK")
                }

                "DESTROY_ALL" -> {
                    val toClose = synchronized(createLock) {
                        val list = sessions.values.toList()
                        sessions.clear()
                        list
                    }
                    toClose.forEach { it.close() }
                    writeLine(output, "OK")
                }

                "PAUSE" -> {
                    val key = parts.getOrNull(1).orEmpty()
                    val session = sessions[key]
                    if (session == null) {
                        writeLine(output, "ERR no_session")
                        return
                    }
                    val ok = session.setSurfacePaused(true)
                    writeLine(output, if (ok) "OK" else "SKIP")
                }

                "RESUME" -> {
                    val key = parts.getOrNull(1).orEmpty()
                    val session = sessions[key]
                    if (session == null) {
                        writeLine(output, "ERR no_session")
                        return
                    }
                    val ok = session.setSurfacePaused(false)
                    writeLine(output, if (ok) "OK" else "SKIP")
                }

                "PAUSE_ALL" -> {
                    val excludeKey = parts.getOrNull(1).orEmpty()
                    var count = 0
                    sessions.values.forEach { session ->
                        if (excludeKey.isNotEmpty() && session.key == excludeKey) return@forEach
                        if (session.setSurfacePaused(true)) count++
                    }
                    writeLine(output, "OK $count")
                }

                "RESUME_ALL" -> {
                    var count = 0
                    sessions.values.forEach { session ->
                        if (session.setSurfacePaused(false)) count++
                    }
                    writeLine(output, "OK $count")
                }

                "FRAME" -> {
                    val key = parts.getOrNull(1).orEmpty()
                    val quality = parts.getOrNull(2)?.toIntOrNull() ?: 65
                    val session = sessions[key]
                    if (session == null) {
                        writeLine(output, "ERR no_session")
                        return
                    }
                    val pair = session.captureLatestJpegWithCrop(quality)
                    if (pair == null || pair.first.isEmpty()) {
                        writeLine(output, "EMPTY")
                        return
                    }
                    val (jpeg, crop) = pair
                    writeLine(output, "FRAME ${jpeg.size} ${crop[0]} ${crop[1]} ${crop[2]} ${crop[3]}")
                    output.write(jpeg)
                    output.flush()
                }

                "TOUCH" -> {
                    val key = parts.getOrNull(1).orEmpty()
                    val action = parts.getOrNull(2)?.toIntOrNull() ?: MotionEvent.ACTION_UP
                    val x = parts.getOrNull(3)?.toFloatOrNull() ?: 0f
                    val y = parts.getOrNull(4)?.toFloatOrNull() ?: 0f
                    val downTime = parts.getOrNull(5)?.toLongOrNull() ?: SystemClock.uptimeMillis()
                    val session = sessions[key]
                    if (session == null) {
                        writeLine(output, "ERR no_session")
                        return
                    }
                    val ok = injectMotionEvent(session.displayId, action, x, y, downTime)
                    if (!ok && action == MotionEvent.ACTION_UP) {
                        execInput(
                            "-d", session.displayId.toString(),
                            "tap", x.toInt().toString(), y.toInt().toString()
                        )
                    }
                    writeLine(output, if (ok) "OK" else "FALLBACK")
                }

                "SWIPE" -> {
                    val key = parts.getOrNull(1).orEmpty()
                    val x1 = parts.getOrNull(2)?.toIntOrNull() ?: 0
                    val y1 = parts.getOrNull(3)?.toIntOrNull() ?: 0
                    val x2 = parts.getOrNull(4)?.toIntOrNull() ?: 0
                    val y2 = parts.getOrNull(5)?.toIntOrNull() ?: 0
                    val dur = (parts.getOrNull(6)?.toIntOrNull() ?: 220).coerceIn(40, 2000)
                    val session = sessions[key]
                    if (session == null) {
                        writeLine(output, "ERR no_session")
                        return
                    }
                    val ok = injectSwipe(session.displayId, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), dur)
                    if (!ok) {
                        execInput(
                            "-d", session.displayId.toString(),
                            "swipe", x1.toString(), y1.toString(), x2.toString(), y2.toString(), dur.toString()
                        )
                    }
                    writeLine(output, if (ok) "OK" else "FALLBACK")
                }

                "KEY" -> {
                    val key = parts.getOrNull(1).orEmpty()
                    val keyCode = parts.getOrNull(2)?.toIntOrNull() ?: KeyEvent.KEYCODE_BACK
                    val session = sessions[key]
                    if (session == null) {
                        writeLine(output, "ERR no_session")
                        return
                    }
                    val ok = injectKeyEvent(session.displayId, keyCode)
                    if (ok) {
                        writeLine(output, "OK")
                    } else {
                        val fbOk = execInput("-d", session.displayId.toString(), "keyevent", keyCode.toString())
                        writeLine(output, if (fbOk) "FALLBACK" else "ERR key_failed")
                    }
                }

                "TEXT" -> {
                    val key = parts.getOrNull(1).orEmpty()
                    val text = rawLine.split(' ', limit = 3).getOrNull(2).orEmpty()
                    val session = sessions[key]
                    if (session == null) {
                        writeLine(output, "ERR no_session")
                        return
                    }
                    if (text.isEmpty()) {
                        writeLine(output, "OK")
                        return
                    }
                    // Serialize text injection across synced displays so Android 10 InputDispatcher never interleaves keys
                    synchronized(textInjectLock) {
                        val injected = injectTextEvents(session.displayId, text)
                        if (injected) {
                            writeLine(output, "OK")
                        } else {
                            val encoded = text.replace(" ", "%s")
                            val fbOk = execInput("-d", session.displayId.toString(), "text", encoded)
                            writeLine(output, if (fbOk) "FALLBACK" else "ERR text_failed")
                        }
                    }
                }

                "FULLSCREEN" -> {
                    val key = parts.getOrNull(1).orEmpty()
                    val taskId = parts.getOrNull(2)?.toIntOrNull() ?: -1
                    val session = sessions[key]
                    if (session == null) {
                        writeLine(output, "ERR no_session")
                        return
                    }
                    configureDisplayNoDecorsFullscreen(session.displayId)
                    val taskOk = if (taskId > 0) {
                        val fsOk = forceTaskFullscreenViaBinder(taskId)
                        val rsOk = resizeTaskViaBinder(taskId, 0, 0, session.width, session.height)
                        fsOk || rsOk
                    } else true
                    writeLine(output, if (taskOk) "OK" else "FALLBACK")
                }

                "HIDE_IME" -> {
                    sessions.values.forEach { session ->
                        configureDisplayNoDecorsFullscreen(session.displayId)
                    }
                    writeLine(output, "OK")
                }

                "PUSH_BINDER" -> {
                    val requestedPkg = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: targetAppPkg
                    if (requestedPkg.isEmpty()) {
                        writeLine(output, "ERR missing_pkg")
                        return
                    }
                    targetAppPkg = requestedPkg
                    val ok = pushBinderToApp(requestedPkg)
                    writeLine(output, if (ok) "OK" else "ERR push_failed")
                }

                "SHUTDOWN" -> {
                    writeLine(output, "OK")
                    val toClose = synchronized(createLock) {
                        running.set(false)
                        val list = sessions.values.toList()
                        sessions.clear()
                        list
                    }
                    toClose.forEach { it.close() }
                    try {
                        activeServer?.close()
                    } catch (_: Throwable) {
                    }
                }

                else -> writeLine(output, "ERR unknown_cmd")
            }
        }
    }

    private fun createSession(key: String, width: Int, height: Int, dpi: Int): String {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val surface = reader.surface
        val name = "IceCream_$key"

        val flagCandidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            intArrayOf(
                VIRTUAL_DISPLAY_FLAG_PUBLIC or VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH or VIRTUAL_DISPLAY_FLAG_TRUSTED,
                VIRTUAL_DISPLAY_FLAG_PUBLIC or VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH,
                VIRTUAL_DISPLAY_FLAG_PUBLIC or VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            )
        } else {
            // Android 10 (API 29) and below do not define VIRTUAL_DISPLAY_FLAG_TRUSTED
            intArrayOf(
                VIRTUAL_DISPLAY_FLAG_PUBLIC or VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH,
                VIRTUAL_DISPLAY_FLAG_PUBLIC or VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
            )
        }

        fun registerSession(vd: VirtualDisplay): String {
            val session = DisplaySession(
                key = key,
                displayId = vd.display.displayId,
                width = width,
                height = height,
                dpi = dpi,
                imageReader = reader,
                virtualDisplay = vd,
                releaseFn = {}
            )
            // No eager onImageAvailableListener: frames are pulled on-demand via FRAME to avoid 30-60 FPS JPEG churn
            configureDisplayNoDecorsFullscreen(session.displayId)
            sessions[key] = session
            return "OK ${session.displayId}"
        }

        var lastErr = "unsupported"
        val attempts = mutableListOf<String>()
        val realUid = runCatching { Os.getuid() }.getOrDefault(-1)

        fun fmtErr(tag: String, t: Throwable): String {
            val root = if (t is java.lang.reflect.InvocationTargetException && t.targetException != null) {
                t.targetException
            } else {
                t.cause ?: t
            }
            return "$tag:${root.javaClass.simpleName}:${root.message}"
        }

        // Binder captures calling UID when /dev/binder is first opened, so launching the daemon as
        // uid 1000 (system -> "android") or uid 2000 (shell -> "com.android.shell") is required on Android 10.
        for (flags in flagCandidates) {
            if (realUid == SYSTEM_UID || realUid == 0) {
                val sysResult = withEffectiveUid(SYSTEM_UID) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        try {
                            val vd = tryCreateViaVirtualDisplayConfig(name, width, height, dpi, surface, flags)
                            if (vd != null && vd.display != null && vd.display.displayId > 0) {
                                return@withEffectiveUid registerSession(vd)
                            }
                        } catch (t: Throwable) {
                            lastErr = fmtErr("vdc@1000", t)
                            attempts.add(lastErr)
                        }
                    }

                    try {
                        val vd = tryCreateViaDisplayManagerPublic(name, width, height, dpi, surface, flags)
                        if (vd != null && vd.display != null && vd.display.displayId > 0) {
                            return@withEffectiveUid registerSession(vd)
                        }
                    } catch (t: Throwable) {
                        lastErr = fmtErr("dm@1000", t)
                        attempts.add(lastErr)
                    }

                    try {
                        val vd = tryCreateViaDisplayManagerGlobalLegacy(name, width, height, dpi, surface, flags)
                        if (vd != null && vd.display != null && vd.display.displayId > 0) {
                            return@withEffectiveUid registerSession(vd)
                        }
                    } catch (t: Throwable) {
                        lastErr = fmtErr("dmg@1000", t)
                        attempts.add(lastErr)
                    }

                    try {
                        val direct = tryCreateViaIDisplayManagerBinder(
                            key, name, width, height, dpi, reader, surface, flags, callingPkg = "android"
                        )
                        if (direct != null && direct.displayId > 0) {
                            configureDisplayNoDecorsFullscreen(direct.displayId)
                            sessions[key] = direct
                            return@withEffectiveUid "OK ${direct.displayId}"
                        }
                    } catch (t: Throwable) {
                        lastErr = fmtErr("idm@1000", t)
                        attempts.add(lastErr)
                    }
                    null
                }
                if (sysResult != null) return sysResult
            }

            if (realUid == SHELL_UID || realUid == 0) {
                val shellResult = withEffectiveUid(SHELL_UID) {
                    try {
                        val direct = tryCreateViaIDisplayManagerBinder(
                            key, name, width, height, dpi, reader, surface, flags, callingPkg = "com.android.shell"
                        )
                        if (direct != null && direct.displayId > 0) {
                            configureDisplayNoDecorsFullscreen(direct.displayId)
                            sessions[key] = direct
                            return@withEffectiveUid "OK ${direct.displayId}"
                        }
                    } catch (t: Throwable) {
                        lastErr = fmtErr("idm@2000", t)
                        attempts.add(lastErr)
                    }
                    null
                }
                if (shellResult != null) return shellResult
            }
        }

        try {
            reader.close()
        } catch (_: Throwable) {
        }
        val ctxHint = if (cachedSystemContext == null) {
            "ctx=null(${systemContextError.ifBlank { "unknown" }})"
        } else {
            "ctx=ok"
        }
        val summary = attempts.distinct().takeLast(3).joinToString(" | ").ifBlank { lastErr }
        return "ERR sdk=${Build.VERSION.SDK_INT} uid=$realUid $ctxHint $summary"
    }

    private fun tryCreateViaDisplayManagerPublic(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): VirtualDisplay? {
        val sysCtx = getSystemContext() ?: return null
        val ctxCls = Class.forName("android.content.Context")
        val dm = ctxCls.getMethod("getSystemService", String::class.java).invoke(sysCtx, "display") ?: return null
        val dmCls = dm.javaClass
        val method = dmCls.getMethod(
            "createVirtualDisplay",
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Surface::class.java,
            Int::class.javaPrimitiveType
        )
        return method.invoke(dm, name, width, height, dpi, surface, flags) as? VirtualDisplay
    }

    @Volatile
    private var cachedSystemContext: Any? = null
    @Volatile
    private var systemContextError: String = ""

    private fun initSystemContextOnCurrentThread(): Any? {
        cachedSystemContext?.let { return it }
        return try {
            val atCls = Class.forName("android.app.ActivityThread")
            val currentAt = runCatching { atCls.getMethod("currentActivityThread").invoke(null) }.getOrNull()
                ?: atCls.getMethod("systemMain").invoke(null)
            val ctx = atCls.getMethod("getSystemContext").invoke(currentAt)
            if (ctx != null) {
                cachedSystemContext = ctx
                systemContextError = ""
            } else {
                systemContextError = "getSystemContext_null"
            }
            ctx
        } catch (t: Throwable) {
            systemContextError = "${t.javaClass.simpleName}:${t.cause?.message ?: t.message}".take(80)
            null
        }
    }

    private fun getSystemContext(): Any? {
        cachedSystemContext?.let { return it }
        // If called from a worker thread without Looper, prepare one safely before attempting fallback
        if (Looper.myLooper() == null) {
            runCatching { Looper.prepare() }
        }
        return initSystemContextOnCurrentThread()
    }

    private fun <T> withEffectiveUid(targetUid: Int, block: () -> T): T = synchronized(uidLock) {
        val canSwitch = runCatching { Os.geteuid() == 0 }.getOrDefault(false)
        if (!canSwitch || targetUid == 0) {
            return block()
        }
        var switchedGid = false
        var switchedUid = false
        try {
            // Drop egid first, then euid (root saved-uid stays 0 so we can restore immediately)
            runCatching {
                Os.setegid(targetUid)
                switchedGid = true
            }
            Os.seteuid(targetUid)
            switchedUid = true
            return block()
        } finally {
            // Restore euid first, then egid
            if (switchedUid) {
                runCatching { Os.seteuid(0) }
            }
            if (switchedGid) {
                runCatching { Os.setegid(0) }
            }
        }
    }

    /**
     * Fallback calling IDisplayManager.createVirtualDisplay directly via ServiceManager("display")
     * with a matching callingPkg ("android" for uid 1000, "com.android.shell" for uid 2000).
     */
    private fun tryCreateViaIDisplayManagerBinder(
        key: String,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        reader: ImageReader,
        surface: Surface,
        flags: Int,
        callingPkg: String = "android"
    ): DisplaySession? {
        val smCls = Class.forName("android.os.ServiceManager")
        val binder = smCls.getMethod("getService", String::class.java).invoke(null, "display") as? android.os.IBinder
            ?: return null
        val stubCls = Class.forName("android.hardware.display.IDisplayManager\$Stub")
        val idm = stubCls.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder) ?: return null
        val cbStubCls = Class.forName("android.hardware.display.IVirtualDisplayCallback\$Stub")
        val cbInterfaceCls = Class.forName("android.hardware.display.IVirtualDisplayCallback")
        val callbackBinder = android.os.Binder()
        val cbProxy = java.lang.reflect.Proxy.newProxyInstance(
            cbStubCls.classLoader,
            arrayOf(cbInterfaceCls)
        ) { _, method, _ ->
            when (method.name) {
                "asBinder" -> callbackBinder
                "toString" -> "IceCreamVDCallback($key)"
                "hashCode" -> key.hashCode()
                else -> null
            }
        }
        // Prefer real DisplayManagerGlobal.VirtualDisplayCallback (extends IVirtualDisplayCallback.Stub):
        // Android 11–15 uses (VirtualDisplay.Callback, Executor); older versions use (VirtualDisplay.Callback, Handler)
        val dmgCb = runCatching {
            val cbCls = Class.forName("android.hardware.display.DisplayManagerGlobal\$VirtualDisplayCallback")
            val execCtor = cbCls.declaredConstructors.firstOrNull {
                it.parameterTypes.size == 2 && Executor::class.java.isAssignableFrom(it.parameterTypes[1])
            }
            if (execCtor != null) {
                execCtor.isAccessible = true
                execCtor.newInstance(null, directExecutor)
            } else {
                val handlerCtor = cbCls.declaredConstructors.firstOrNull {
                    it.parameterTypes.size == 2 && Handler::class.java.isAssignableFrom(it.parameterTypes[1])
                } ?: cbCls.declaredConstructors.firstOrNull { it.parameterTypes.size == 2 }
                handlerCtor?.isAccessible = true
                handlerCtor?.newInstance(null, imageHandler)
            }
        }.getOrNull() ?: cbProxy

        val methods = idm.javaClass.methods.filter { it.name == "createVirtualDisplay" }
        var createdDisplayId = -1
        for (m in methods) {
            val pt = m.parameterTypes
            val res = when {
                // Android 9-10 (10 params): (IVirtualDisplayCallback, IMediaProjection, String pkg, String name, int w, int h, int dpi, Surface, int flags, String uniqueId)
                pt.size == 10 && pt[2] == String::class.java && pt[3] == String::class.java ->
                    m.invoke(idm, dmgCb, null, callingPkg, name, width, height, dpi, surface, flags, "ice_$key")
                // Android 8 (9 params): (IVirtualDisplayCallback, IMediaProjection, String pkg, String name, int w, int h, int dpi, Surface, int flags)
                pt.size == 9 && pt[2] == String::class.java && pt[3] == String::class.java ->
                    m.invoke(idm, dmgCb, null, callingPkg, name, width, height, dpi, surface, flags)
                else -> continue
            }
            if (res is Int && res > 0) {
                createdDisplayId = res
                break
            }
        }
        if (createdDisplayId <= 0) return null

        val setSurfaceFn: (Surface?) -> Boolean = { newSurface ->
            try {
                val m = idm.javaClass.methods.firstOrNull {
                    it.name == "setVirtualDisplaySurface" && it.parameterTypes.size == 2
                }
                if (m != null) {
                    m.invoke(idm, dmgCb, newSurface)
                    true
                } else {
                    false
                }
            } catch (_: Throwable) {
                false
            }
        }
        val releaseFn = {
            runCatching {
                val rel = idm.javaClass.methods.firstOrNull {
                    it.name == "releaseVirtualDisplay" && it.parameterTypes.size == 1
                }
                rel?.invoke(idm, dmgCb)
            }
            Unit
        }
        return DisplaySession(
            key = key,
            displayId = createdDisplayId,
            width = width,
            height = height,
            dpi = dpi,
            imageReader = reader,
            virtualDisplay = null,
            releaseFn = releaseFn,
            setSurfaceFn = setSurfaceFn
        )
    }

    private fun tryCreateViaVirtualDisplayConfig(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): VirtualDisplay? {
        val sysCtx = getSystemContext()
        val builderCls = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
        val builder = builderCls.getConstructor(
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        ).newInstance(name, width, height, dpi)
        builderCls.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
        builderCls.getMethod("setFlags", Int::class.javaPrimitiveType).invoke(builder, flags)
        val config = builderCls.getMethod("build").invoke(builder) ?: return null

        // A) Preferred on Android 14+: DisplayManager.createVirtualDisplay(VirtualDisplayConfig)
        if (sysCtx != null) {
            try {
                val ctxCls = Class.forName("android.content.Context")
                val dm = ctxCls.getMethod("getSystemService", String::class.java).invoke(sysCtx, "display")
                if (dm != null) {
                    val m = dm.javaClass.methods.firstOrNull {
                        it.name == "createVirtualDisplay" &&
                            it.parameterTypes.size == 1 &&
                            it.parameterTypes[0].name.endsWith("VirtualDisplayConfig")
                    }
                    val res = m?.invoke(dm, config)
                    if (res is VirtualDisplay) return res
                }
            } catch (_: Throwable) {
                // Fall through to DisplayManagerGlobal
            }
        }

        // B) DisplayManagerGlobal.createVirtualDisplay with real system Context (Android 11-15)
        val dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val dmg = dmgCls.getMethod("getInstance").invoke(null) ?: return null
        val methods = dmgCls.methods.filter { it.name == "createVirtualDisplay" }
        for (m in methods) {
            val pt = m.parameterTypes
            if (pt.size == 5 && pt[2].name.endsWith("VirtualDisplayConfig")) {
                val res = m.invoke(dmg, sysCtx, null, config, null, directExecutor)
                if (res is VirtualDisplay) return res
            } else if (pt.size == 4 && pt[1].name.endsWith("VirtualDisplayConfig")) {
                val res = m.invoke(dmg, sysCtx, config, null, directExecutor)
                if (res is VirtualDisplay) return res
            }
        }
        return null
    }

    private fun tryCreateViaDisplayManagerGlobalLegacy(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): VirtualDisplay? {
        val sysCtx = getSystemContext()
        val dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val dmg = dmgCls.getMethod("getInstance").invoke(null) ?: return null
        val methods = dmgCls.methods.filter { it.name == "createVirtualDisplay" }
        for (m in methods) {
            val pt = m.parameterTypes
            val res = when {
                // 11-param (Android 10 API 29): (Context, MediaProjection, String, int, int, int, Surface, int, Callback, Handler, String)
                pt.size == 11 && pt[2] == String::class.java ->
                    m.invoke(dmg, sysCtx, null, name, width, height, dpi, surface, flags, null, imageHandler, null)
                // 10-param (Android 9/10): (Context, MediaProjection, String, int, int, int, Surface, int, Callback, Handler)
                pt.size == 10 && pt[2] == String::class.java ->
                    m.invoke(dmg, sysCtx, null, name, width, height, dpi, surface, flags, null, imageHandler)
                // 9-param: (Context, MediaProjection, String, int, int, int, Surface, int, Callback)
                pt.size == 9 && pt[2] == String::class.java ->
                    m.invoke(dmg, sysCtx, null, name, width, height, dpi, surface, flags, null)
                // 8-param: (Context, String, int, int, int, Surface, int, Callback) or (Context, MediaProjection, String, ...)
                pt.size == 8 && pt[1] == String::class.java ->
                    m.invoke(dmg, sysCtx, name, width, height, dpi, surface, flags, null)
                // 7-param: (Context, String, int, int, int, Surface, int)
                pt.size == 7 &&
                    pt[1] == String::class.java &&
                    pt[2] == Int::class.javaPrimitiveType &&
                    pt[3] == Int::class.javaPrimitiveType &&
                    pt[4] == Int::class.javaPrimitiveType ->
                    m.invoke(dmg, sysCtx, name, width, height, dpi, surface, flags)
                else -> null
            }
            if (res is VirtualDisplay) return res
        }
        return null
    }

    @Volatile
    private var cachedInjectMethod: Method? = null
    @Volatile
    private var cachedInputManager: Any? = null
    @Volatile
    private var cachedSetDisplayIdMethod: Method? = null
    @Volatile
    private var cachedKeySetDisplayIdMethod: Method? = null

    private fun resolveInputManagerAndInject(): Pair<Any, Method>? {
        val im = cachedInputManager ?: run {
            val candidates = listOf(
                "android.hardware.input.InputManager",
                "android.hardware.input.InputManagerGlobal"
            )
            var resolved: Any? = null
            for (clsName in candidates) {
                try {
                    val cls = Class.forName(clsName)
                    val inst = cls.getMethod("getInstance").invoke(null)
                    if (inst != null) {
                        resolved = inst
                        break
                    }
                } catch (_: Throwable) {
                }
            }
            resolved?.also { cachedInputManager = it }
        } ?: return null
        val inject = cachedInjectMethod ?: im.javaClass
            .getMethod("injectInputEvent", android.view.InputEvent::class.java, Int::class.javaPrimitiveType)
            .also { cachedInjectMethod = it }
        return im to inject
    }

    private fun injectKeyEvent(displayId: Int, keyCode: Int): Boolean = try {
        val (im, inject) = resolveInputManagerAndInject() ?: return false
        val setDisp = cachedKeySetDisplayIdMethod ?: KeyEvent::class.java
            .getMethod("setDisplayId", Int::class.javaPrimitiveType)
            .also { cachedKeySetDisplayIdMethod = it }
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(
            now,
            now,
            KeyEvent.ACTION_DOWN,
            keyCode,
            0,
            0,
            android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD
        )
        setDisp.invoke(down, displayId)
        val okDown = inject.invoke(im, down, INJECT_INPUT_EVENT_MODE_ASYNC) == true
        SystemClock.sleep(16L)
        val up = KeyEvent(
            now,
            SystemClock.uptimeMillis(),
            KeyEvent.ACTION_UP,
            keyCode,
            0,
            0,
            android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD
        )
        setDisp.invoke(up, displayId)
        val okUp = inject.invoke(im, up, INJECT_INPUT_EVENT_MODE_ASYNC) == true
        okDown && okUp
    } catch (_: Throwable) {
        false
    }

    @Suppress("DEPRECATION")
    private fun injectTextEvents(displayId: Int, text: String): Boolean = try {
        val (im, inject) = resolveInputManagerAndInject() ?: return false
        val setDisp = cachedKeySetDisplayIdMethod ?: KeyEvent::class.java
            .getMethod("setDisplayId", Int::class.javaPrimitiveType)
            .also { cachedKeySetDisplayIdMethod = it }
        val kcm = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
        var sentAny = false
        var allOk = true
        val unicodeBuf = StringBuilder()

        fun flushUnicode() {
            if (unicodeBuf.isEmpty()) return
            val chunk = unicodeBuf.toString()
            unicodeBuf.setLength(0)
            val now = SystemClock.uptimeMillis()
            val multi = KeyEvent(now, chunk, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0)
            setDisp.invoke(multi, displayId)
            val ok = runCatching {
                inject.invoke(im, multi, INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH) == true
            }.getOrElse {
                inject.invoke(im, multi, INJECT_INPUT_EVENT_MODE_ASYNC) == true
            }
            if (ok) sentAny = true else allOk = false
            SystemClock.sleep(10L)
        }

        for (ch in text) {
            val mapped = runCatching { kcm.getEvents(charArrayOf(ch)) }.getOrNull()
            if (mapped != null && mapped.isNotEmpty()) {
                flushUnicode()
                val baseTime = SystemClock.uptimeMillis()
                val keyDownTimes = HashMap<Int, Long>(4)
                for (rawEv in mapped) {
                    val eventTime = maxOf(SystemClock.uptimeMillis(), baseTime)
                    val downTime = if (rawEv.action == KeyEvent.ACTION_DOWN) {
                        keyDownTimes[rawEv.keyCode] = eventTime
                        eventTime
                    } else {
                        keyDownTimes[rawEv.keyCode] ?: baseTime
                    }
                    val ev = KeyEvent(
                        downTime,
                        eventTime,
                        rawEv.action,
                        rawEv.keyCode,
                        rawEv.repeatCount,
                        rawEv.metaState,
                        android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,
                        rawEv.scanCode,
                        rawEv.flags,
                        InputDevice.SOURCE_KEYBOARD
                    )
                    setDisp.invoke(ev, displayId)
                    val ok = runCatching {
                        inject.invoke(im, ev, INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH) == true
                    }.getOrElse {
                        inject.invoke(im, ev, INJECT_INPUT_EVENT_MODE_ASYNC) == true
                    }
                    if (ok) sentAny = true else allOk = false
                    SystemClock.sleep(8L)
                }
            } else {
                unicodeBuf.append(ch)
            }
        }
        flushUnicode()
        sentAny && allOk
    } catch (_: Throwable) {
        false
    }

    private fun injectMotionEvent(
        displayId: Int,
        action: Int,
        x: Float,
        y: Float,
        downTimeMs: Long
    ): Boolean = try {
        val now = SystemClock.uptimeMillis()
        val ev = MotionEvent.obtain(downTimeMs, now, action, x, y, 0)
        try {
            ev.source = InputDevice.SOURCE_TOUCHSCREEN
            val setDisp = cachedSetDisplayIdMethod ?: MotionEvent::class.java
                .getMethod("setDisplayId", Int::class.javaPrimitiveType)
                .also { cachedSetDisplayIdMethod = it }
            setDisp.invoke(ev, displayId)

            val (im, inject) = resolveInputManagerAndInject() ?: return false
            val res = inject.invoke(im, ev, INJECT_INPUT_EVENT_MODE_ASYNC)
            res == true
        } finally {
            ev.recycle()
        }
    } catch (_: Throwable) {
        false
    }

    private fun injectSwipe(
        displayId: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Int
    ): Boolean = try {
        val steps = (durationMs / 16).coerceIn(4, 24)
        val stepSleepMs = (durationMs / steps).coerceIn(4, 40).toLong()
        val downTime = SystemClock.uptimeMillis()
        if (!injectMotionEvent(displayId, MotionEvent.ACTION_DOWN, x1, y1, downTime)) return false
        for (i in 1..steps) {
            val t = i.toFloat() / steps.toFloat()
            val x = x1 + (x2 - x1) * t
            val y = y1 + (y2 - y1) * t
            if (stepSleepMs > 0L) Thread.sleep(stepSleepMs)
            injectMotionEvent(displayId, MotionEvent.ACTION_MOVE, x, y, downTime)
        }
        injectMotionEvent(displayId, MotionEvent.ACTION_UP, x2, y2, downTime)
    } catch (_: Throwable) {
        false
    }

    private val WIN_HEADER_REGEX = Regex("""\bWindow\{[^\s}]+\s+u\d+\s+([^\s}:]+)\}""")
    private val WIN_DISPLAY_REGEX = Regex("""\bmDisplayId=(\d+)""")
    private val WIN_FRAME_REGEX = Regex("""(?<!\w)(?:mFrame|frame)=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
    private val WIN_CONTENT_REGEX = Regex("""(?<!\w)content=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
    private val WIN_VISIBLE_REGEX = Regex("""(?<!\w)visible=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
    private val WIN_BOUNDS_REGEX = Regex("""\bmBounds=Rect\((-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\)""")
    private val WIN_KEY_SANITIZE_REGEX = Regex("""[^A-Za-z0-9._-]""")
    private val WIN_IGNORE_TOKENS = listOf(
        "StatusBar", "NavigationBar", "Wallpaper", "InputMethod",
        "EdgeBack", "Toast", "Recents", "Launcher", "DecorCaption", "Splash", "Starting"
    )

    private fun refreshWindowCropsIfNeeded(forceQuick: Boolean = false) {
        val ttlMs = if (forceQuick) 2_000L else CROP_REFRESH_TTL_MS
        val now = System.currentTimeMillis()
        if (now - lastCropRefreshMs < ttlMs) return
        synchronized(cropRefreshLock) {
            if (System.currentTimeMillis() - lastCropRefreshMs < ttlMs) return
            lastCropRefreshMs = System.currentTimeMillis()
            val activeSessions = sessions.values.toList()
            if (activeSessions.isEmpty()) return
            val byDisplay = activeSessions.associateBy { it.displayId }
            val dump = readDumpsysWindowWindows() ?: return
            val bestArea = HashMap<Int, Long>()
            val bestRect = HashMap<Int, IntArray>()

            var curDisplayId = -1
            var curPkgKey = ""
            var curIgnored = false
            var curHidden = false
            var curFrame: IntArray? = null
            var curContent: IntArray? = null
            var curVisible: IntArray? = null

            fun flushWindow() {
                if (curDisplayId <= 0 || curIgnored || curHidden) return
                val session = byDisplay[curDisplayId] ?: return
                if (curPkgKey.isEmpty() || curPkgKey != session.key) return
                val frame = curFrame ?: return
                val fw = frame[2] - frame[0]
                val fh = frame[3] - frame[1]
                if (fw < 40 || fh < 24) return
                var chosen = frame
                val content = curContent
                if (content != null) {
                    val cl = maxOf(content[0], chosen[0])
                    val ct = maxOf(content[1], chosen[1])
                    val cr = minOf(content[2], chosen[2])
                    val cb = minOf(content[3], chosen[3])
                    val cw = cr - cl
                    val ch = cb - ct
                    if (cw >= 40 && ch >= 24 && cw >= fw * 0.6f && ch >= fh * 0.5f) {
                        chosen = intArrayOf(cl, ct, cr, cb)
                    }
                }
                val visible = curVisible
                if (visible != null) {
                    val vl = maxOf(visible[0], chosen[0])
                    val vt = maxOf(visible[1], chosen[1])
                    val vr = minOf(visible[2], chosen[2])
                    val vb = minOf(visible[3], chosen[3])
                    val vw = vr - vl
                    val vh = vb - vt
                    if (vw >= 40 && vh >= 24 && vw >= fw * 0.6f && vh >= fh * 0.5f) {
                        chosen = intArrayOf(vl, vt, vr, vb)
                    }
                }
                val l = chosen[0].coerceIn(0, session.width - 1)
                val t = chosen[1].coerceIn(0, session.height - 1)
                val r = chosen[2].coerceIn(l + 1, session.width)
                val b = chosen[3].coerceIn(t + 1, session.height)
                val area = (r - l).toLong() * (b - t).toLong()
                if (area > (bestArea[curDisplayId] ?: 0L)) {
                    bestArea[curDisplayId] = area
                    bestRect[curDisplayId] = intArrayOf(l, t, r, b)
                }
            }

            for (rawLine in dump.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.startsWith("Window #")) {
                    flushWindow()
                    curDisplayId = -1
                    curPkgKey = ""
                    curIgnored = WIN_IGNORE_TOKENS.any { trimmed.contains(it, ignoreCase = true) }
                    curHidden = false
                    curFrame = null
                    curContent = null
                    curVisible = null
                    val token = WIN_HEADER_REGEX.find(trimmed)?.groupValues?.getOrNull(1).orEmpty()
                    val pkg = token.substringBefore('/')
                    if (pkg.isNotEmpty() && pkg.contains('.')) {
                        curPkgKey = WIN_KEY_SANITIZE_REGEX.replace(pkg, "_")
                    }
                    continue
                }
                if (curIgnored) continue
                if (curDisplayId <= 0) {
                    WIN_DISPLAY_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                        curDisplayId = it
                    }
                }
                if (trimmed.contains("mHasSurface=false") ||
                    trimmed.contains("mViewVisibility=0x4") ||
                    trimmed.contains("mViewVisibility=0x8")
                ) {
                    curHidden = true
                }
                if (curFrame == null) {
                    val m = WIN_FRAME_REGEX.find(trimmed) ?: WIN_BOUNDS_REGEX.find(trimmed)
                    if (m != null) {
                        val l = m.groupValues[1].toIntOrNull()
                        val t = m.groupValues[2].toIntOrNull()
                        val r = m.groupValues[3].toIntOrNull()
                        val b = m.groupValues[4].toIntOrNull()
                        if (l != null && t != null && r != null && b != null && r > l && b > t) {
                            curFrame = intArrayOf(l, t, r, b)
                        }
                    }
                }
                if (curContent == null) {
                    val mc = WIN_CONTENT_REGEX.find(trimmed)
                    if (mc != null) {
                        val l = mc.groupValues[1].toIntOrNull()
                        val t = mc.groupValues[2].toIntOrNull()
                        val r = mc.groupValues[3].toIntOrNull()
                        val b = mc.groupValues[4].toIntOrNull()
                        if (l != null && t != null && r != null && b != null && r > l && b > t) {
                            curContent = intArrayOf(l, t, r, b)
                        }
                    }
                }
                if (curVisible == null) {
                    val mv = WIN_VISIBLE_REGEX.find(trimmed)
                    if (mv != null) {
                        val l = mv.groupValues[1].toIntOrNull()
                        val t = mv.groupValues[2].toIntOrNull()
                        val r = mv.groupValues[3].toIntOrNull()
                        val b = mv.groupValues[4].toIntOrNull()
                        if (l != null && t != null && r != null && b != null && r > l && b > t) {
                            curVisible = intArrayOf(l, t, r, b)
                        }
                    }
                }
            }
            flushWindow()

            for (session in activeSessions) {
                val rect = bestRect[session.displayId]
                if (rect != null) {
                    cropRectByDisplay[session.displayId] = rect
                } else {
                    cropRectByDisplay.remove(session.displayId)
                }
            }
        }
    }

    private fun readDumpsysWindowWindows(): String? {
        var proc: Process? = null
        return try {
            val p = ProcessBuilder("dumpsys", "window", "windows")
                .redirectErrorStream(false)
                .start()
            proc = p
            val out = StringBuilder(32 * 1024)
            val readerThread = Thread {
                runCatching {
                    p.inputStream.bufferedReader(StandardCharsets.UTF_8).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            if (out.length < 512 * 1024) {
                                out.append(line).append('\n')
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val finished = p.waitFor(2L, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                p.destroyForcibly()
                return null
            }
            readerThread.join(300L)
            if (p.exitValue() == 0 && out.isNotEmpty()) out.toString() else null
        } catch (_: Throwable) {
            runCatching { proc?.destroyForcibly() }
            null
        }
    }

    private fun configureDisplayNoDecorsFullscreen(displayId: Int) {
        if (displayId <= 0) return
        runCatching {
            val wm = resolveWindowManagerService() ?: return@runCatching
            val cls = wm.javaClass
            runCatching {
                cls.getMethod("setShouldShowSystemDecors", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                    .invoke(wm, displayId, false)
            }
            runCatching {
                cls.getMethod("setShouldShowIme", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                    .invoke(wm, displayId, false)
            }
            // Must be called AFTER setShouldShowIme(false) so Android 11+ overrides FALLBACK_DISPLAY (1) with HIDE (2)
            runCatching {
                cls.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(wm, displayId, DISPLAY_IME_POLICY_HIDE)
            }
            for (name in listOf("setWindowingMode", "setDisplayWindowingMode", "setForcedDisplayWindowingMode")) {
                runCatching {
                    cls.getMethod(name, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                        .invoke(wm, displayId, 1)
                }
            }
        }
    }

    private fun forceTaskFullscreenViaBinder(taskId: Int): Boolean {
        if (taskId <= 0) return false
        val serviceCandidates = listOf(
            "activity_task" to "android.app.IActivityTaskManager\$Stub",
            "activity" to "android.app.IActivityManager\$Stub"
        )
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val getSvc = sm.getMethod("getService", String::class.java)
            for ((svcName, stubName) in serviceCandidates) {
                val binder = runCatching { getSvc.invoke(null, svcName) as? android.os.IBinder }.getOrNull() ?: continue
                val iface = runCatching {
                    val stub = Class.forName(stubName)
                    stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
                }.getOrNull() ?: continue
                val methods = iface.javaClass.methods.filter { it.name == "setTaskWindowingMode" }
                for (m in methods) {
                    val pt = m.parameterTypes
                    val invoked = when {
                        pt.size == 3 && pt[0] == Int::class.javaPrimitiveType &&
                            pt[1] == Int::class.javaPrimitiveType && pt[2] == Boolean::class.javaPrimitiveType ->
                            runCatching { m.invoke(iface, taskId, 1, false); true }.getOrDefault(false)
                        pt.size == 2 && pt[0] == Int::class.javaPrimitiveType &&
                            pt[1] == Int::class.javaPrimitiveType ->
                            runCatching { m.invoke(iface, taskId, 1); true }.getOrDefault(false)
                        else -> false
                    }
                    if (invoked) return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun resizeTaskViaBinder(taskId: Int, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        if (taskId <= 0 || right <= left || bottom <= top) return false
        val rect = Rect(left, top, right, bottom)
        val serviceCandidates = listOf(
            "activity_task" to "android.app.IActivityTaskManager\$Stub",
            "activity" to "android.app.IActivityManager\$Stub"
        )
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val getSvc = sm.getMethod("getService", String::class.java)
            for ((svcName, stubName) in serviceCandidates) {
                val binder = runCatching { getSvc.invoke(null, svcName) as? android.os.IBinder }.getOrNull() ?: continue
                val iface = runCatching {
                    val stub = Class.forName(stubName)
                    stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
                }.getOrNull() ?: continue
                val methods = iface.javaClass.methods.filter { it.name == "resizeTask" }
                for (m in methods) {
                    val pt = m.parameterTypes
                    val invoked = when {
                        pt.size == 3 && pt[0] == Int::class.javaPrimitiveType &&
                            pt[1] == Rect::class.java && pt[2] == Int::class.javaPrimitiveType ->
                            runCatching { m.invoke(iface, taskId, rect, 0); true }.getOrDefault(false)
                        pt.size == 2 && pt[0] == Int::class.javaPrimitiveType &&
                            pt[1] == Rect::class.java ->
                            runCatching { m.invoke(iface, taskId, rect); true }.getOrDefault(false)
                        else -> false
                    }
                    if (invoked) return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveWindowManagerService(): Any? = try {
        val wmg = Class.forName("android.view.WindowManagerGlobal")
        wmg.getMethod("getWindowManagerService").invoke(null)
    } catch (_: Throwable) {
        try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "window") as? android.os.IBinder
                ?: return null
            val stub = Class.forName("android.view.IWindowManager\$Stub")
            stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
        } catch (_: Throwable) {
            null
        }
    }

    private fun execInput(vararg args: String): Boolean {
        val bin = if (java.io.File("/system/bin/input").exists()) "/system/bin/input" else "input"
        var proc: Process? = null
        return try {
            val pb = ProcessBuilder(listOf(bin) + args)
                .redirectErrorStream(true)
            val devNull = java.io.File("/dev/null")
            if (devNull.exists()) {
                pb.redirectOutput(devNull)
            }
            proc = pb.start()
            runCatching { proc.outputStream.close() }
            if (!devNull.exists()) {
                runCatching { proc.inputStream.close() }
            }
            val finished = proc.waitFor(2L, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (_: Throwable) {
            runCatching { proc?.destroyForcibly() }
            false
        }
    }

    private fun readLineAscii(input: DataInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
            if (baos.size() > 4096) break
        }
        return baos.toString("UTF-8")
    }

    private fun writeLine(output: DataOutputStream, text: String) {
        output.write((text + "\n").toByteArray(StandardCharsets.UTF_8))
        output.flush()
    }

    private fun tokenMatches(supplied: String): Boolean {
        val expected = authToken
        if (expected.isEmpty()) return true
        return MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.UTF_8),
            supplied.toByteArray(StandardCharsets.UTF_8)
        )
    }

    /**
     * Strong Binder endpoint exposed to the Ice Cream app process via [VirtualDisplayBinderProvider].
     * Enables direct zero-copy GPU [Surface] attach/detach without JPEG encoding or socket copies.
     */
    private val daemonBinder: IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != TX_ATTACH_SURFACE && code != TX_DETACH_SURFACE && code != TX_GET_SESSION_INFO) {
                return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(BINDER_DESCRIPTOR)
            val suppliedToken = data.readString().orEmpty()
            if (authToken.isNotEmpty() && !tokenMatches(suppliedToken)) {
                reply?.writeException(SecurityException("Unauthorized vdisp binder token"))
                return true
            }
            val key = data.readString().orEmpty()
            when (code) {
                TX_ATTACH_SURFACE -> {
                    val deathToken = runCatching { data.readStrongBinder() }.getOrNull()
                    val hasSurface = data.readInt() != 0
                    val incomingSurface = if (hasSurface) {
                        runCatching { Surface.CREATOR.createFromParcel(data) }.getOrNull()
                    } else null
                    val session = sessions[key]
                    if (session == null || incomingSurface == null) {
                        runCatching { incomingSurface?.release() }
                        reply?.writeNoException()
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                        return true
                    }
                    val ok = session.attachDirectSurface(incomingSurface, deathToken)
                    if (ok) {
                        refreshWindowCropsIfNeeded(forceQuick = true)
                    }
                    val crop = cropRectByDisplay[session.displayId]
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    reply?.writeInt(session.width)
                    reply?.writeInt(session.height)
                    if (crop != null && crop.size == 4) {
                        reply?.writeInt(crop[0])
                        reply?.writeInt(crop[1])
                        reply?.writeInt(crop[2])
                        reply?.writeInt(crop[3])
                    } else {
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                        reply?.writeInt(session.width)
                        reply?.writeInt(session.height)
                    }
                    return true
                }

                TX_DETACH_SURFACE -> {
                    sessions[key]?.detachDirectSurface()
                    reply?.writeNoException()
                    reply?.writeInt(1)
                    return true
                }

                TX_GET_SESSION_INFO -> {
                    val session = sessions[key]
                    if (session != null) {
                        refreshWindowCropsIfNeeded(forceQuick = false)
                    }
                    reply?.writeNoException()
                    if (session == null) {
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                    } else {
                        val crop = cropRectByDisplay[session.displayId]
                        reply?.writeInt(1)
                        reply?.writeInt(session.width)
                        reply?.writeInt(session.height)
                        reply?.writeInt(if (session.canAttachDirectSurface()) 1 else 0)
                        if (crop != null && crop.size == 4) {
                            reply?.writeInt(crop[0])
                            reply?.writeInt(crop[1])
                            reply?.writeInt(crop[2])
                            reply?.writeInt(crop[3])
                        } else {
                            reply?.writeInt(0)
                            reply?.writeInt(0)
                            reply?.writeInt(session.width)
                            reply?.writeInt(session.height)
                        }
                    }
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    /**
     * Pushes [daemonBinder] into the app's [VirtualDisplayBinderProvider] using
     * `IActivityManager.getContentProviderExternal`, which works on Android 10–15
     * from both uid 1000 (system) and uid 2000 (shell).
     */
    private fun pushBinderToApp(appPkg: String): Boolean {
        if (appPkg.isBlank() || !appPkg.matches(Regex("^[A-Za-z0-9._]+$"))) return false
        val authority = "$appPkg.vdisp.binder"
        val realUid = runCatching { Os.getuid() }.getOrDefault(-1)
        fun execPush(): Boolean {
            var am: Any? = null
            val providerToken = Binder()
            var acquired = false
            try {
                val amCls = Class.forName("android.app.ActivityManager")
                am = amCls.getMethod("getService").invoke(null) ?: return false
                val holder = invokeGetContentProviderExternal(am, authority, providerToken) ?: return false
                acquired = true
                val provider = holder.javaClass.getField("provider").get(holder) ?: return false
                val euid = runCatching { Os.geteuid() }.getOrDefault(realUid)
                val callingPkg = when (euid) {
                    SYSTEM_UID -> "android"
                    SHELL_UID -> "com.android.shell"
                    else -> appPkg
                }
                val extras = Bundle().apply {
                    putString(EXTRA_TOKEN, authToken)
                    putBinder(EXTRA_BINDER, daemonBinder)
                }
                val res = invokeProviderCall(provider, callingPkg, authority, METHOD_REGISTER_BINDER, extras)
                return res?.getBoolean("ok", false) == true
            } catch (_: Throwable) {
                return false
            } finally {
                val amRef = am
                if (acquired && amRef != null) {
                    runCatching {
                        val m = amRef.javaClass.methods.firstOrNull {
                            it.name == "removeContentProviderExternal" && it.parameterTypes.size == 2
                        }
                        m?.invoke(amRef, authority, providerToken)
                    }
                }
            }
        }
        return if (realUid == 0) {
            withEffectiveUid(SYSTEM_UID) { execPush() }
        } else {
            execPush()
        }
    }

    private fun invokeGetContentProviderExternal(am: Any, authority: String, token: IBinder): Any? {
        for (m in am.javaClass.methods.filter { it.name == "getContentProviderExternal" }) {
            val pt = m.parameterTypes
            val res = runCatching {
                when {
                    // Android 10+: (String name, int userId, IBinder token, String tag)
                    pt.size == 4 && pt[0] == String::class.java && pt[1] == Int::class.javaPrimitiveType ->
                        m.invoke(am, authority, 0, token, "ice_vdisp")
                    // Android 9: (String name, int userId, IBinder token)
                    pt.size == 3 && pt[0] == String::class.java && pt[1] == Int::class.javaPrimitiveType ->
                        m.invoke(am, authority, 0, token)
                    else -> null
                }
            }.getOrNull()
            if (res != null) return res
        }
        return null
    }

    private fun invokeProviderCall(
        provider: Any,
        callingPkg: String,
        authority: String,
        method: String,
        extras: Bundle
    ): Bundle? {
        val methods = provider.javaClass.methods.filter { it.name == "call" }
        // Android 12+ (API 31+): call(AttributionSource, String authority, String method, String arg, Bundle extras)
        if (Build.VERSION.SDK_INT >= 31) {
            val attrSource = runCatching {
                val builderCls = Class.forName("android.content.AttributionSource\$Builder")
                val b = builderCls.getConstructor(Int::class.javaPrimitiveType).newInstance(Os.geteuid())
                builderCls.getMethod("setPackageName", String::class.java).invoke(b, callingPkg)
                builderCls.getMethod("build").invoke(b)
            }.getOrNull()
            if (attrSource != null) {
                for (m in methods) {
                    val pt = m.parameterTypes
                    if (pt.size == 5 && pt[0].name == "android.content.AttributionSource") {
                        val res = runCatching {
                            m.invoke(provider, attrSource, authority, method, null, extras) as? Bundle
                        }.getOrNull()
                        if (res != null) return res
                    }
                }
            }
        }
        // Android 11 (API 30): call(String callingPkg, String attributionTag, String authority, String method, String arg, Bundle extras)
        for (m in methods) {
            val pt = m.parameterTypes
            if (pt.size == 6 && pt.take(5).all { it == String::class.java }) {
                val res = runCatching {
                    m.invoke(provider, callingPkg, null, authority, method, null, extras) as? Bundle
                }.getOrNull()
                if (res != null) return res
            }
        }
        // Android 10 (API 29): call(String callingPkg, String authority, String method, String arg, Bundle extras)
        for (m in methods) {
            val pt = m.parameterTypes
            if (pt.size == 5 && pt.take(4).all { it == String::class.java }) {
                val res = runCatching {
                    m.invoke(provider, callingPkg, authority, method, null, extras) as? Bundle
                }.getOrNull()
                if (res != null) return res
            }
        }
        // Android 9 (API 28): call(String callingPkg, String method, String arg, Bundle extras)
        for (m in methods) {
            val pt = m.parameterTypes
            if (pt.size == 4 && pt.take(3).all { it == String::class.java }) {
                val res = runCatching {
                    m.invoke(provider, callingPkg, method, null, extras) as? Bundle
                }.getOrNull()
                if (res != null) return res
            }
        }
        return null
    }
}
