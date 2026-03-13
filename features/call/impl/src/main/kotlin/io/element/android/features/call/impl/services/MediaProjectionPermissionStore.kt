/*
 * Copyright (c) 2026 Element Creations Ltd.
 * Copyright 2026 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.call.impl.services

import android.content.Intent

/**
 * In-memory holder for the latest MediaProjection grant.
 * The next step of the prototype can consume it to create a virtual display.
 */
object MediaProjectionPermissionStore {
    @Volatile
    private var permissionResult: Pair<Int, Intent>? = null

    fun save(resultCode: Int, resultData: Intent) {
        permissionResult = resultCode to Intent(resultData)
    }

    fun peek(): Pair<Int, Intent>? {
        return permissionResult?.let { (resultCode, resultData) ->
            resultCode to Intent(resultData)
        }
    }

    fun clear() {
        permissionResult = null
    }
}
