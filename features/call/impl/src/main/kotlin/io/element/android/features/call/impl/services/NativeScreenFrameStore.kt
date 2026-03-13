/*
 * Copyright (c) 2026 Element Creations Ltd.
 * Copyright 2026 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.call.impl.services

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Stores the latest screen frame (JPEG base64) captured by [NativeScreenCaptureSession]
 * so WebView JS can pull it through @JavascriptInterface.
 */
internal object NativeScreenFrameStore {
    private val latestJpegBase64 = AtomicReference<String?>(null)
    private val sequence = AtomicLong(0L)

    fun update(jpegBase64: String) {
        latestJpegBase64.set(jpegBase64)
        sequence.incrementAndGet()
    }

    fun snapshot(): String? = latestJpegBase64.get()

    fun sequence(): Long = sequence.get()

    fun clear() {
        latestJpegBase64.set(null)
        sequence.set(0L)
    }
}

