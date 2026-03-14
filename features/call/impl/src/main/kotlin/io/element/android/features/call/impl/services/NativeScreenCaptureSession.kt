/*
 * Copyright (c) 2026 Element Creations Ltd.
 * Copyright 2026 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.call.impl.services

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
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.graphics.Point
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Locale

internal object NativeScreenCaptureSession {
    private const val CAPTURE_NAME = "ElementXNativeScreenCapture"
    private const val LOG_EVERY_N_FRAMES = 120L
    private const val ENCODE_EVERY_N_FRAMES = 6L
    private val lock = Any()
    @Volatile
    private var qualityPreset: ScreenShareQualityPreset = ScreenShareQualityPreset.Balanced

    private var isRunning = false
    private var frameCount = 0L
    private var startRealtimeMs = 0L

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var currentDisplaySpec: DisplaySpec? = null
    private var currentDensityDpi: Int = 1

    fun start(
        context: Context,
        resultCode: Int,
        resultData: Intent,
        onCaptureStopped: (() -> Unit)? = null,
    ) {
        synchronized(lock) {
            stopLocked()

            val appContext = context.applicationContext
            val projectionManager = appContext.getSystemService(MediaProjectionManager::class.java)
            if (projectionManager == null) {
                Timber.w("MediaProjectionManager is unavailable, cannot start native screen capture")
                return
            }
            currentDensityDpi = appContext.resources.displayMetrics.densityDpi.coerceAtLeast(1)
            val initialDisplaySpec = getDisplaySpec(appContext)

            runCatching {
                captureThread = HandlerThread("ElementXScreenCaptureThread").also { it.start() }
                captureHandler = Handler(requireNotNull(captureThread).looper)

                mediaProjection = projectionManager.getMediaProjection(resultCode, Intent(resultData))
                val projection = requireNotNull(mediaProjection) {
                    "MediaProjection is null after permission grant"
                }

                projectionCallback = object : MediaProjection.Callback() {
                    override fun onStop() {
                        Timber.w("Native screen capture stopped by MediaProjection callback")
                        stop()
                        onCaptureStopped?.invoke()
                    }
                }
                projection.registerCallback(requireNotNull(projectionCallback), requireNotNull(captureHandler))

                displayManager = appContext.getSystemService(DisplayManager::class.java)
                currentDisplaySpec = initialDisplaySpec
                reconfigureCaptureLocked(initialDisplaySpec, clearFrameStore = true)
                registerDisplayListenerLocked()

                frameCount = 0L
                startRealtimeMs = SystemClock.elapsedRealtime()
                isRunning = true
                Timber.d(
                    "Native screen capture started: ${initialDisplaySpec.width}x${initialDisplaySpec.height}@${initialDisplaySpec.densityDpi}dpi rotation=${initialDisplaySpec.rotation}"
                )
            }.onFailure {
                Timber.e(it, "Failed to start native screen capture session")
                stopLocked()
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    fun isActive(): Boolean {
        synchronized(lock) {
            return isRunning
        }
    }

    fun setQualityPreset(preset: ScreenShareQualityPreset) {
        qualityPreset = preset
        Timber.d("Native screen capture quality preset changed to ${preset.name}")
    }

    fun getQualityPreset(): ScreenShareQualityPreset = qualityPreset

    private fun stopLocked() {
        if (!isRunning && mediaProjection == null && virtualDisplay == null && imageReader == null) return

        runCatching {
            displayListener?.let { listener ->
                displayManager?.unregisterDisplayListener(listener)
            }
            virtualDisplay?.release()
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
            projectionCallback?.let { callback ->
                mediaProjection?.unregisterCallback(callback)
            }
            mediaProjection?.stop()
        }.onFailure {
            Timber.w(it, "Failed while releasing native screen capture resources")
        }

        runCatching {
            captureThread?.quitSafely()
        }.onFailure {
            Timber.w(it, "Failed to stop native screen capture thread")
        }

        projectionCallback = null
        mediaProjection = null
        virtualDisplay = null
        imageReader = null
        displayListener = null
        displayManager = null
        currentDisplaySpec = null
        currentDensityDpi = 1
        captureHandler = null
        captureThread = null
        frameCount = 0L
        startRealtimeMs = 0L
        NativeScreenFrameStore.clear()
        isRunning = false
        Timber.d("Native screen capture stopped")
    }

    private fun registerDisplayListenerLocked() {
        val manager = displayManager ?: return
        if (displayListener != null) return
        val handler = requireNotNull(captureHandler)
        displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                synchronized(lock) {
                    if (!isRunning || mediaProjection == null) return
                    val newSpec = getDisplaySpecFromManager(manager)
                    val oldSpec = currentDisplaySpec
                    if (oldSpec == newSpec) return
                    Timber.d(
                        "Display geometry changed for screen share: ${oldSpec?.width}x${oldSpec?.height}@${oldSpec?.rotation} -> ${newSpec.width}x${newSpec.height}@${newSpec.rotation}"
                    )
                    currentDisplaySpec = newSpec
                    reconfigureCaptureLocked(newSpec, clearFrameStore = false)
                }
            }
        }
        manager.registerDisplayListener(requireNotNull(displayListener), handler)
    }

    private fun reconfigureCaptureLocked(
        displaySpec: DisplaySpec,
        clearFrameStore: Boolean,
    ) {
        val handler = requireNotNull(captureHandler)
        val projection = requireNotNull(mediaProjection)

        runCatching {
            virtualDisplay?.release()
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()

            imageReader = ImageReader.newInstance(
                displaySpec.width,
                displaySpec.height,
                PixelFormat.RGBA_8888,
                2
            )
            imageReader?.setOnImageAvailableListener(
                { reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        frameCount += 1
                        if (frameCount % ENCODE_EVERY_N_FRAMES == 0L) {
                            encodeImageToJpegBase64(image)?.let { NativeScreenFrameStore.update(it) }
                        }
                        if (frameCount % LOG_EVERY_N_FRAMES == 0L) {
                            val elapsedMs = (SystemClock.elapsedRealtime() - startRealtimeMs).coerceAtLeast(1L)
                            val fps = frameCount * 1000f / elapsedMs
                            Timber.d(
                                "Native screen capture running: frames=$frameCount elapsedMs=$elapsedMs approxFps=${String.format(Locale.US, "%.1f", fps)} storeSeq=${NativeScreenFrameStore.sequence()}"
                            )
                        }
                    } finally {
                        image.close()
                    }
                },
                handler
            )

            virtualDisplay = projection.createVirtualDisplay(
                CAPTURE_NAME,
                displaySpec.width,
                displaySpec.height,
                displaySpec.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                requireNotNull(imageReader).surface,
                null,
                handler
            )

            if (clearFrameStore) {
                NativeScreenFrameStore.clear()
            }
            Timber.d(
                "Native screen capture reconfigured: ${displaySpec.width}x${displaySpec.height}@${displaySpec.densityDpi}dpi rotation=${displaySpec.rotation}"
            )
        }.onFailure {
            Timber.e(it, "Failed to reconfigure native screen capture session")
        }
    }

    private data class DisplaySpec(
        val width: Int,
        val height: Int,
        val densityDpi: Int,
        val rotation: Int,
    )

    private fun getDisplaySpec(context: Context): DisplaySpec {
        val manager = context.getSystemService(DisplayManager::class.java)
        return getDisplaySpecFromManager(manager, context.resources.displayMetrics.densityDpi.coerceAtLeast(1))
    }

    @Suppress("DEPRECATION")
    private fun getDisplaySpecFromManager(
        manager: DisplayManager?,
        densityDpi: Int = currentDensityDpi,
    ): DisplaySpec {
        val display = manager?.getDisplay(Display.DEFAULT_DISPLAY)
        val size = Point()
        if (display != null) {
            display.getRealSize(size)
        }
        val width = size.x.coerceAtLeast(1)
        val height = size.y.coerceAtLeast(1)
        return DisplaySpec(
            width = width,
            height = height,
            densityDpi = densityDpi.coerceAtLeast(1),
            rotation = display?.rotation ?: 0,
        )
    }

    private fun encodeImageToJpegBase64(image: android.media.Image): String? {
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null

        val plane = image.planes.firstOrNull() ?: return null
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (pixelStride != 4) {
            Timber.w("Unexpected pixelStride=$pixelStride for RGBA image")
            return null
        }

        val sourceBuffer = plane.buffer ?: return null
        val rgbaBytes = ByteArray(width * height * 4)
        val rowBuffer = ByteArray(width * 4)
        val rowStart = plane.buffer.position()
        for (row in 0 until height) {
            sourceBuffer.position(rowStart + row * rowStride)
            sourceBuffer.get(rowBuffer, 0, rowBuffer.size)
            System.arraycopy(rowBuffer, 0, rgbaBytes, row * rowBuffer.size, rowBuffer.size)
        }

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(rgbaBytes))

        val preset = qualityPreset
        val targetWidth = preset.maxWidthPx?.let { width.coerceAtMost(it) } ?: width
        val targetHeight = if (targetWidth == width) height else (height.toFloat() * targetWidth / width).toInt().coerceAtLeast(1)
        val scaledBitmap = if (targetWidth != width || targetHeight != height) {
            Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
        } else {
            bitmap
        }

        val output = ByteArrayOutputStream()
        return runCatching {
            scaledBitmap.compress(Bitmap.CompressFormat.JPEG, preset.jpegQuality, output)
            Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        }.onFailure {
            Timber.w(it, "Failed to encode native screen frame")
        }.getOrNull().also {
            if (scaledBitmap !== bitmap) {
                scaledBitmap.recycle()
            }
            bitmap.recycle()
            output.close()
        }
    }
}

internal enum class ScreenShareQualityPreset(
    val maxWidthPx: Int?,
    val jpegQuality: Int,
) {
    Lossless(maxWidthPx = null, jpegQuality = 100),
    High(maxWidthPx = 1080, jpegQuality = 90),
    Balanced(maxWidthPx = 720, jpegQuality = 70),
    Minimal(maxWidthPx = 480, jpegQuality = 50),
}
