/*
 * Copyright (c) 2026 Element Creations Ltd.
 * Copyright 2026 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.call.impl.services

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.element.android.features.call.impl.R
import io.element.android.features.call.impl.ui.ElementCallActivity
import io.element.android.libraries.core.extensions.runCatchingExceptions
import io.element.android.libraries.designsystem.utils.CommonDrawables
import timber.log.Timber

/**
 * Foreground service that keeps MediaProjection permission alive and starts a native screen capturer.
 */
class MediaProjectionBridgeService : Service() {
    companion object {
        private const val EXTRA_RESULT_CODE = "media_projection_result_code"
        private const val EXTRA_RESULT_DATA = "media_projection_result_data"

        fun start(
            context: Context,
            resultCode: Int,
            resultData: Intent,
        ) {
            val intent = Intent(context, MediaProjectionBridgeService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MediaProjectionBridgeService::class.java))
        }
    }

    private lateinit var notificationManagerCompat: NotificationManagerCompat

    override fun onCreate() {
        super.onCreate()

        notificationManagerCompat = NotificationManagerCompat.from(this)
        val channel = NotificationChannelCompat.Builder(
            "call_screen_share_service_channel",
            NotificationManagerCompat.IMPORTANCE_LOW,
        ).setName(
            getString(R.string.call_screen_share_foreground_service_channel_title_android)
                .ifEmpty { "Screen sharing" }
        ).build()
        notificationManagerCompat.createNotificationChannel(channel)

        val pendingIntent = PendingIntentCompat.getActivity(
            this,
            0,
            Intent(this, ElementCallActivity::class.java),
            0,
            false
        )
        val notification = NotificationCompat.Builder(this, channel.id)
            .setSmallIcon(CommonDrawables.ic_notification)
            .setContentTitle(getString(R.string.call_screen_share_foreground_service_title_android))
            .setContentText(getString(R.string.call_screen_share_foreground_service_message_android))
            .setContentIntent(pendingIntent)
            .build()

        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        runCatchingExceptions {
            ServiceCompat.startForeground(this, /* id = */ 33104, notification, serviceType)
        }.onFailure {
            Timber.e(it, "Failed to start MediaProjection bridge foreground service")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val safeIntent = intent ?: run {
            Timber.w("MediaProjectionBridgeService started with null intent")
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = safeIntent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
        val resultData = IntentCompat.getParcelableExtra(safeIntent, EXTRA_RESULT_DATA, Intent::class.java)
        if (resultCode == Int.MIN_VALUE || resultData == null) {
            Timber.w("MediaProjectionBridgeService started without valid projection result")
            stopSelf()
        } else {
            MediaProjectionPermissionStore.save(resultCode, resultData)
            NativeScreenCaptureSession.start(
                context = this,
                resultCode = resultCode,
                resultData = resultData,
                onCaptureStopped = { stopSelf() }
            )
            Timber.d("MediaProjection permission result stored by bridge service and native capture started")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        NativeScreenCaptureSession.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        MediaProjectionPermissionStore.clear()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
