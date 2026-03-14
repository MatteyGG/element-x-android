/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2023-2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.call.impl.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.call.impl.R
import io.element.android.features.call.impl.pip.PictureInPictureEvents
import io.element.android.features.call.impl.pip.PictureInPictureState
import io.element.android.features.call.impl.pip.aPictureInPictureState
import io.element.android.features.call.impl.services.NativeScreenCaptureSession
import io.element.android.features.call.impl.services.NativeScreenFrameStore
import io.element.android.features.call.impl.services.ScreenShareQualityPreset
import io.element.android.features.call.impl.utils.InvalidAudioDeviceReason
import io.element.android.features.call.impl.utils.WebViewAudioManager
import io.element.android.features.call.impl.utils.WebViewPipController
import io.element.android.features.call.impl.utils.WebViewWidgetMessageInterceptor
import io.element.android.libraries.architecture.AsyncData
import io.element.android.libraries.designsystem.components.ProgressDialog
import io.element.android.libraries.designsystem.components.dialogs.ErrorDialog
import io.element.android.libraries.designsystem.components.dialogs.ListDialog
import io.element.android.libraries.designsystem.components.list.RadioButtonListItem
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Scaffold
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.ui.strings.CommonStrings
import kotlinx.coroutines.delay
import timber.log.Timber

typealias RequestPermissionCallback = (Array<String>) -> Unit
typealias RequestScreenSharePermissionCallback = (Boolean) -> Unit

interface CallScreenNavigator {
    fun close()
}

@Composable
internal fun CallScreenView(
    state: CallScreenState,
    pipState: PictureInPictureState,
    onConsoleMessage: (ConsoleMessage) -> Unit,
    requestPermissions: (Array<String>, RequestPermissionCallback) -> Unit,
    requestScreenSharePermission: ((RequestScreenSharePermissionCallback) -> Unit),
    startScreenShareCapture: (ScreenShareQualityPreset) -> Boolean = { false },
    modifier: Modifier = Modifier,
) {
    fun handleBack() {
        if (pipState.supportPip) {
            pipState.eventSink.invoke(PictureInPictureEvents.EnterPictureInPicture)
        } else {
            state.eventSink(CallScreenEvents.Hangup)
        }
    }

    Scaffold(
        modifier = modifier,
    ) { padding ->
        BackHandler {
            handleBack()
        }
        if (state.webViewError != null) {
            ErrorDialog(
                content = buildString {
                    append(stringResource(CommonStrings.error_unknown))
                    state.webViewError.takeIf { it.isNotEmpty() }?.let { append("\n\n").append(it) }
                },
                onSubmit = { state.eventSink(CallScreenEvents.Hangup) },
            )
        } else {
            var webViewAudioManager by remember { mutableStateOf<WebViewAudioManager?>(null) }
            var callWebView by remember { mutableStateOf<WebView?>(null) }
            val coroutineScope = rememberCoroutineScope()

            var invalidAudioDeviceReason by remember { mutableStateOf<InvalidAudioDeviceReason?>(null) }
            var isScreenShareRequestInProgress by remember { mutableStateOf(false) }
            var screenShareStatus by remember { mutableStateOf<ScreenShareStatus?>(null) }
            var showScreenShareQualityDialog by remember { mutableStateOf(false) }
            var selectedScreenShareQualityOption by remember { mutableStateOf(2) }
            var nativePreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
            var isNativePreviewVisible by rememberSaveable { mutableStateOf(false) }
            LaunchedEffect(screenShareStatus) {
                if (screenShareStatus != null) {
                    delay(2500)
                    screenShareStatus = null
                }
            }
            LaunchedEffect(isNativePreviewVisible) {
                if (!isNativePreviewVisible) {
                    nativePreviewBitmap = null
                    return@LaunchedEffect
                }
                while (true) {
                    nativePreviewBitmap = if (NativeScreenCaptureSession.isActive()) {
                        NativeScreenFrameStore.snapshot()?.let(::decodePreviewBitmap)
                    } else {
                        null
                    }
                    delay(500)
                }
            }
            invalidAudioDeviceReason?.let {
                InvalidAudioDeviceDialog(invalidAudioDeviceReason = it) {
                    invalidAudioDeviceReason = null
                }
            }

            fun notifyScreenShareResult(granted: Boolean, preset: ScreenShareQualityPreset? = null) {
                screenShareStatus = if (granted) ScreenShareStatus.Granted else ScreenShareStatus.Denied
                Timber.w(
                    "Native screen-share flow result: granted=$granted, preset=${preset?.name ?: "none"}, webViewAttached=${callWebView != null}"
                )
                callWebView?.notifyScreenSharePermissionResult(granted)
            }

            val onScreenSharePermissionResult: (Boolean) -> Unit = { granted ->
                if (!granted) {
                    notifyScreenShareResult(granted = false)
                } else {
                    showScreenShareQualityDialog = true
                }
            }

            fun requestNativeScreenSharePermission() {
                if (isScreenShareRequestInProgress) return
                isScreenShareRequestInProgress = true
                requestScreenSharePermission { granted ->
                    isScreenShareRequestInProgress = false
                    onScreenSharePermissionResult(granted)
                }
            }

            if (showScreenShareQualityDialog) {
                ListDialog(
                    title = stringResource(R.string.call_screen_share_quality_dialog_title_android),
                    subtitle = stringResource(R.string.call_screen_share_quality_dialog_subtitle_android),
                    onSubmit = {
                        val preset = when (selectedScreenShareQualityOption) {
                            0 -> ScreenShareQualityPreset.Lossless
                            1 -> ScreenShareQualityPreset.High
                            2 -> ScreenShareQualityPreset.Balanced
                            else -> ScreenShareQualityPreset.Minimal
                        }
                        showScreenShareQualityDialog = false
                        val started = startScreenShareCapture(preset)
                        notifyScreenShareResult(granted = started, preset = preset)
                    },
                    onDismissRequest = {
                        showScreenShareQualityDialog = false
                        notifyScreenShareResult(granted = false)
                    },
                ) {
                    item {
                        RadioButtonListItem(
                            headline = stringResource(R.string.call_screen_share_quality_lossless_android),
                            selected = selectedScreenShareQualityOption == 0,
                            onSelect = { selectedScreenShareQualityOption = 0 },
                            compactLayout = true,
                        )
                    }
                    item {
                        RadioButtonListItem(
                            headline = stringResource(R.string.call_screen_share_quality_high_android),
                            selected = selectedScreenShareQualityOption == 1,
                            onSelect = { selectedScreenShareQualityOption = 1 },
                            compactLayout = true,
                        )
                    }
                    item {
                        RadioButtonListItem(
                            headline = stringResource(R.string.call_screen_share_quality_balanced_android),
                            selected = selectedScreenShareQualityOption == 2,
                            onSelect = { selectedScreenShareQualityOption = 2 },
                            compactLayout = true,
                        )
                    }
                    item {
                        RadioButtonListItem(
                            headline = stringResource(R.string.call_screen_share_quality_minimal_android),
                            selected = selectedScreenShareQualityOption == 3,
                            onSelect = { selectedScreenShareQualityOption = 3 },
                            compactLayout = true,
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .fillMaxSize(),
            ) {
                CallWebView(
                    modifier = Modifier.fillMaxSize(),
                    url = state.urlState,
                    userAgent = state.userAgent,
                    onPermissionsRequest = { request ->
                        val requestedResources = request.resources.toList()
                        Timber.d("WebView permission request from ${request.origin}: $requestedResources")
                        val unsupportedResources = requestedResources.filterNot {
                            it == PermissionRequest.RESOURCE_AUDIO_CAPTURE || it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                        }
                        if (unsupportedResources.isNotEmpty()) {
                            Timber.w("Unsupported WebView permission resources requested: $unsupportedResources")
                        }
                        val androidPermissions = mapWebkitPermissions(request.resources)
                        val callback: RequestPermissionCallback = { request.grant(it) }
                        requestPermissions(androidPermissions.toTypedArray(), callback)
                    },
                    onConsoleMessage = onConsoleMessage,
                    onCreateWebView = { webView ->
                        callWebView = webView
                        webView.addBackHandler(onBackPressed = ::handleBack)
                        val interceptor = WebViewWidgetMessageInterceptor(
                            webView = webView,
                            onUrlLoaded = { url ->
                                webView.evaluateJavascript("controls.onBackButtonPressed = () => { backHandler.onBackPressed() }", null)
                                webView.evaluateJavascript(
                                    "controls.requestNativeScreenSharePermission = () => { screenShareBridge.requestPermission(); }",
                                    null
                                )
                                webView.evaluateJavascript(
                                    """
                                    (() => {
                                      if (window.__elementXNativeShareInstalled) return;
                                      window.__elementXNativeShareInstalled = true;
                                      const report = (message) => {
                                        try {
                                          if (window.screenShareBridge && typeof window.screenShareBridge.reportStatus === 'function') {
                                            window.screenShareBridge.reportStatus(String(message));
                                          }
                                        } catch (error) {}
                                      };
                                      window.__elementXGetCandidateWindows = () => {
                                        const windows = [window];
                                        const visited = new Set([window]);
                                        const queue = [window];
                                        while (queue.length > 0) {
                                          const current = queue.shift();
                                          let frames = [];
                                          try {
                                            frames = Array.from(current.frames || []);
                                          } catch (_error) {
                                            frames = [];
                                          }
                                          for (const frame of frames) {
                                            if (!frame || visited.has(frame)) continue;
                                            try {
                                              // Accessing href throws for cross-origin frames.
                                              void frame.location.href;
                                            } catch (_error) {
                                              continue;
                                            }
                                            visited.add(frame);
                                            windows.push(frame);
                                            queue.push(frame);
                                          }
                                        }
                                        return windows;
                                      };
                                      const pcs = [];
                                      const NativePC = window.RTCPeerConnection;
                                      if (typeof NativePC === 'function') {
                                        const WrappedPC = function(...args) {
                                          const pc = new NativePC(...args);
                                          try { pcs.push(pc); } catch (e) {}
                                          return pc;
                                        };
                                        WrappedPC.prototype = NativePC.prototype;
                                        Object.setPrototypeOf(WrappedPC, NativePC);
                                        window.RTCPeerConnection = WrappedPC;
                                        console.info('[ElementX] RTCPeerConnection wrapper installed');
                                        report('RTCPeerConnection wrapper installed');
                                      } else {
                                        console.warn('[ElementX] RTCPeerConnection is unavailable');
                                        report('RTCPeerConnection unavailable');
                                      }
                                      window.__elementXGetPeerConnections = () => pcs.filter((pc) => pc && pc.connectionState !== 'closed');
                                      window.__elementXDiscoverPeerConnections = () => {
                                        const discovered = [];
                                        const seen = new Set();
                                        const candidateWindows = window.__elementXGetCandidateWindows
                                          ? window.__elementXGetCandidateWindows()
                                          : [window];
                                        const addPc = (candidate) => {
                                          if (!candidate) return;
                                          if (typeof candidate.getSenders !== 'function') return;
                                          if (typeof candidate.addTrack !== 'function' && typeof candidate.addTransceiver !== 'function') return;
                                          if (seen.has(candidate)) return;
                                          seen.add(candidate);
                                          discovered.push(candidate);
                                        };
                                        // First, use tracked connections created after our hook.
                                        const tracked = window.__elementXGetPeerConnections ? window.__elementXGetPeerConnections() : [];
                                        tracked.forEach(addPc);
                                        // Best-effort scan of global fields for already-created peer connections.
                                        try {
                                          for (const candidateWindow of candidateWindows) {
                                            for (const key of Object.getOwnPropertyNames(candidateWindow)) {
                                              let value;
                                              try {
                                                value = candidateWindow[key];
                                              } catch (_error) {
                                                continue;
                                              }
                                              addPc(value);
                                              if (Array.isArray(value)) {
                                                value.forEach(addPc);
                                              } else if (value && typeof value === 'object') {
                                                const nestedValues = Object.values(value).slice(0, 40);
                                                nestedValues.forEach(addPc);
                                              }
                                            }
                                          }
                                        } catch (error) {
                                          console.warn('[ElementX] peer connection global scan failed', error);
                                        }
                                        return discovered.filter((pc) => pc && pc.connectionState !== 'closed');
                                      };
                                      window.__elementXHandleWidgetAction = (payload) => {
                                        if (!payload || payload.api !== 'fromWidget') return false;
                                        if (payload.action === 'io.element.device_mute') {
                                          const data = payload.data || {};
                                          try {
                                            if (window.controls && typeof window.controls.setAudioEnabled === 'function' && typeof data.audio_enabled === 'boolean') {
                                              window.controls.setAudioEnabled(data.audio_enabled);
                                            }
                                            if (window.controls && typeof window.controls.setOutputEnabled === 'function' && typeof data.video_enabled === 'boolean') {
                                              window.controls.setOutputEnabled(data.video_enabled);
                                            }
                                            postMessage({
                                              ...payload,
                                              response: {}
                                            }, '*');
                                            console.info('[ElementX] handled io.element.device_mute locally');
                                            return true;
                                          } catch (error) {
                                            console.warn('[ElementX] failed to handle io.element.device_mute', error);
                                            postMessage({
                                              ...payload,
                                              response: { error: { message: String(error) } }
                                            }, '*');
                                            return true;
                                          }
                                        }
                                        return false;
                                      };
                                      window.__elementXWait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
                                      window.__elementXDiscoverLiveKitParticipants = () => {
                                        const participants = [];
                                        const seen = new Set();
                                        const candidateWindows = window.__elementXGetCandidateWindows
                                          ? window.__elementXGetCandidateWindows()
                                          : [window];
                                        const addParticipant = (candidate) => {
                                          if (!candidate || typeof candidate !== 'object') return;
                                          if (typeof candidate.publishTrack !== 'function') return;
                                          if (seen.has(candidate)) return;
                                          seen.add(candidate);
                                          participants.push(candidate);
                                        };
                                        try {
                                          const queue = [];
                                          for (const candidateWindow of candidateWindows) {
                                            for (const key of Object.getOwnPropertyNames(candidateWindow)) {
                                              let value;
                                              try {
                                                value = candidateWindow[key];
                                              } catch (_error) {
                                                continue;
                                              }
                                              queue.push(value);
                                            }
                                          }
                                          const visited = new Set();
                                          const maxNodes = 2000;
                                          while (queue.length > 0 && visited.size < maxNodes) {
                                            const current = queue.shift();
                                            if (!current || (typeof current !== 'object' && typeof current !== 'function')) continue;
                                            if (visited.has(current)) continue;
                                            visited.add(current);
                                            addParticipant(current);
                                            let values = [];
                                            try {
                                              values = Object.values(current);
                                            } catch (_error) {
                                              values = [];
                                            }
                                            for (const next of values.slice(0, 30)) {
                                              if (next && (typeof next === 'object' || typeof next === 'function')) {
                                                queue.push(next);
                                              }
                                            }
                                          }
                                        } catch (error) {
                                          console.warn('[ElementX] LiveKit participant discovery failed', error);
                                        }
                                        return participants;
                                      };
                                      window.__elementXAttachTrackViaLiveKit = async (track, label) => {
                                        const participants = window.__elementXDiscoverLiveKitParticipants
                                          ? window.__elementXDiscoverLiveKitParticipants()
                                          : [];
                                        if (!participants.length) {
                                          report((label || 'attach') + ' no livekit participants found');
                                          return false;
                                        }
                                        for (const participant of participants) {
                                          try {
                                            const publications = participant.trackPublications
                                              ? (
                                                typeof participant.trackPublications.values === 'function'
                                                  ? Array.from(participant.trackPublications.values())
                                                  : Object.values(participant.trackPublications)
                                              )
                                              : [];
                                            for (const publication of publications) {
                                              const pubTrack = publication && publication.track;
                                              if (!pubTrack || pubTrack === track) continue;
                                              if (pubTrack.kind === 'video' && typeof participant.unpublishTrack === 'function') {
                                                try {
                                                  await participant.unpublishTrack(pubTrack);
                                                } catch (_error) {}
                                              }
                                            }
                                          } catch (_error) {}
                                          try {
                                            await participant.publishTrack(track);
                                            report((label || 'attach') + ' success via livekit publishTrack');
                                            return true;
                                          } catch (error) {
                                            console.warn('[ElementX] LiveKit publishTrack failed', error);
                                          }
                                        }
                                        report((label || 'attach') + ' livekit publishTrack failed');
                                        return false;
                                      };
                                      window.__elementXAttachTrackToPeerConnections = async (track, label) => {
                                        const tryAttachOnce = async (attemptLabel) => {
                                          const peerConnections = window.__elementXDiscoverPeerConnections ? window.__elementXDiscoverPeerConnections() : [];
                                          let replaced = 0;
                                          let added = 0;
                                          for (const pc of peerConnections) {
                                            const senders = pc.getSenders ? pc.getSenders() : [];
                                            let sender = senders.find((s) => s && s.track && s.track.kind === 'video');
                                            if (!sender) {
                                              sender = senders.find((s) => s && !s.track && typeof s.replaceTrack === 'function');
                                            }
                                            if (sender && typeof sender.replaceTrack === 'function') {
                                              await sender.replaceTrack(track);
                                              replaced += 1;
                                              continue;
                                            }
                                            try {
                                              if (typeof pc.addTrack === 'function') {
                                                pc.addTrack(track, new MediaStream([track]));
                                                added += 1;
                                                continue;
                                              }
                                              if (typeof pc.addTransceiver === 'function') {
                                                pc.addTransceiver(track, { direction: 'sendonly' });
                                                added += 1;
                                              }
                                            } catch (error) {
                                              console.warn('[ElementX] failed to attach track with addTrack/addTransceiver', error);
                                            }
                                          }
                                          if (replaced > 0 || added > 0) {
                                            report((label || 'attach') + ' success replaced=' + replaced + ' added=' + added + ' attempt=' + attemptLabel + ' pcs=' + peerConnections.length);
                                            return true;
                                          }
                                          report((label || 'attach') + ' no sender on attempt=' + attemptLabel + ' pcs=' + peerConnections.length);
                                          return false;
                                        };
                                        if (await tryAttachOnce('initial')) return true;
                                        const candidateWindows = window.__elementXGetCandidateWindows
                                          ? window.__elementXGetCandidateWindows()
                                          : [window];
                                        for (const candidateWindow of candidateWindows) {
                                          if (candidateWindow.controls && typeof candidateWindow.controls.setOutputEnabled === 'function') {
                                            try {
                                              candidateWindow.controls.setOutputEnabled(true);
                                              await window.__elementXWait(300);
                                            } catch (error) {
                                              console.warn('[ElementX] setOutputEnabled retry failed', error);
                                            }
                                          }
                                        }
                                        if (await tryAttachOnce('after-setOutputEnabled')) return true;
                                        for (let attempt = 1; attempt <= 20; attempt += 1) {
                                          await window.__elementXWait(500);
                                          if (await tryAttachOnce('retry-' + attempt)) return true;
                                        }
                                        const publishedViaLiveKit = await window.__elementXAttachTrackViaLiveKit(track, label);
                                        if (publishedViaLiveKit) return true;
                                        report((label || 'attach') + ' failed: no sender/addTrack path');
                                        return false;
                                      };
                                      window.__elementXStartNativeScreenShareFallback = async () => {
                                        try {
                                          if (!(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia)) {
                                            console.warn('[ElementX] getDisplayMedia is unavailable, trying canvas bridge');
                                            report('getDisplayMedia unavailable, trying canvas bridge');
                                            if (typeof window.__elementXStartCanvasScreenShare === 'function') {
                                              return await window.__elementXStartCanvasScreenShare();
                                            }
                                            return false;
                                          }
                                          const stream = await navigator.mediaDevices.getDisplayMedia({ video: true, audio: false });
                                          const track = stream?.getVideoTracks?.()[0];
                                          if (!track) {
                                            console.warn('[ElementX] getDisplayMedia returned no video track');
                                            report('getDisplayMedia returned no track');
                                            return false;
                                          }
                                          const replaced = await window.__elementXAttachTrackToPeerConnections(track, 'getDisplayMedia attach');
                                          if (!replaced) {
                                            console.warn('[ElementX] no sender available for replaceTrack');
                                            return false;
                                          }
                                          console.info('[ElementX] native fallback replaceTrack success');
                                          report('replaceTrack success via getDisplayMedia');
                                          return true;
                                        } catch (error) {
                                          console.warn('[ElementX] native fallback failed', error);
                                          report('native fallback failed: ' + String(error));
                                          if (typeof window.__elementXStartCanvasScreenShare === 'function') {
                                            return await window.__elementXStartCanvasScreenShare();
                                          }
                                          return false;
                                        }
                                      };
                                      window.__elementXStartCanvasScreenShare = async () => {
                                        try {
                                          if (!window.screenShareBridge || !window.screenShareBridge.pollLatestJpegBase64) {
                                            console.warn('[ElementX] screenShareBridge is unavailable');
                                            report('screenShareBridge unavailable');
                                            return false;
                                          }
                                          const current = window.__elementXNativeCanvasShare;
                                          if (current && current.active) {
                                            console.info('[ElementX] canvas screen share already active');
                                            report('canvas screen share already active');
                                            return true;
                                          }
                                          const canvas = document.createElement('canvas');
                                          canvas.width = 720;
                                          canvas.height = 1280;
                                          canvas.style.position = 'fixed';
                                          canvas.style.left = '-99999px';
                                          canvas.style.top = '-99999px';
                                          document.body.appendChild(canvas);
                                          const ctx = canvas.getContext('2d');
                                          if (!ctx) {
                                            console.warn('[ElementX] failed to get canvas 2d context');
                                            report('failed to get canvas 2d context');
                                            return false;
                                          }
                                          const stream = canvas.captureStream(8);
                                          const track = stream?.getVideoTracks?.()[0];
                                          if (!track) {
                                            console.warn('[ElementX] canvas captureStream returned no track');
                                            report('canvas captureStream returned no track');
                                            return false;
                                          }
                                          const replaced = await window.__elementXAttachTrackToPeerConnections(track, 'canvas attach');
                                          if (!replaced) {
                                            console.warn('[ElementX] canvas share could not find a sender');
                                            track.stop();
                                            stream.getTracks().forEach((t) => t.stop());
                                            canvas.remove();
                                            return false;
                                          }
                                          let lastFrame = null;
                                          let drawCount = 0;
                                          const image = new Image();
                                          const poll = setInterval(() => {
                                            try {
                                              const b64 = window.screenShareBridge.pollLatestJpegBase64();
                                              if (!b64 || b64 === lastFrame) return;
                                              lastFrame = b64;
                                              image.onload = () => {
                                                if (canvas.width !== image.naturalWidth || canvas.height !== image.naturalHeight) {
                                                  canvas.width = image.naturalWidth;
                                                  canvas.height = image.naturalHeight;
                                                }
                                                ctx.drawImage(image, 0, 0, canvas.width, canvas.height);
                                                drawCount += 1;
                                                if (drawCount % 30 === 0) {
                                                  console.info('[ElementX] canvas bridge frame=' + drawCount);
                                                  report('canvas bridge frame=' + drawCount);
                                                }
                                              };
                                              image.src = 'data:image/jpeg;base64,' + b64;
                                            } catch (error) {
                                              console.warn('[ElementX] canvas bridge polling error', error);
                                            }
                                          }, 120);
                                          window.__elementXNativeCanvasShare = {
                                            active: true,
                                            stop: () => {
                                              clearInterval(poll);
                                              stream.getTracks().forEach((t) => t.stop());
                                              track.stop();
                                              canvas.remove();
                                              window.__elementXNativeCanvasShare = null;
                                            }
                                          };
                                          console.info('[ElementX] canvas bridge share started');
                                          report('canvas bridge share started');
                                          return true;
                                        } catch (error) {
                                          console.warn('[ElementX] canvas bridge share failed', error);
                                          report('canvas bridge share failed: ' + String(error));
                                          return false;
                                        }
                                      };
                                    })();
                                    """.trimIndent(),
                                    null
                                )
                                webView.evaluateJavascript(
                                    """
                                    (() => {
                                      const hasGetDisplayMedia = !!(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia);
                                      const controlKeys = window.controls ? Object.keys(window.controls).join(",") : "no-controls";
                                      console.info(`[ElementX] getDisplayMedia=${'$'}{hasGetDisplayMedia}; controls=${'$'}{controlKeys}`);
                                    })();
                                    """.trimIndent(),
                                    null
                                )
                                if (webViewAudioManager?.isInCallMode?.get() == false) {
                                    Timber.d("URL $url is loaded, starting in-call audio mode")
                                    webViewAudioManager?.onCallStarted()
                                } else {
                                    Timber.d("Can't start in-call audio mode since the app is already in it.")
                                }
                            },
                            onError = { state.eventSink(CallScreenEvents.OnWebViewError(it)) },
                        )
                        webViewAudioManager = WebViewAudioManager(
                            webView = webView,
                            coroutineScope = coroutineScope,
                            onInvalidAudioDeviceAdded = { invalidAudioDeviceReason = it },
                        )
                        webView.addJavascriptInterface(
                            object {
                                @Suppress("unused")
                                @JavascriptInterface
                                fun requestPermission() {
                                    requestNativeScreenSharePermission()
                                }

                                @Suppress("unused")
                                @JavascriptInterface
                                fun pollLatestJpegBase64(): String? {
                                    return NativeScreenFrameStore.snapshot()
                                }

                                @Suppress("unused")
                                @JavascriptInterface
                                fun isCaptureActive(): Boolean {
                                    return NativeScreenCaptureSession.isActive()
                                }

                                @Suppress("unused")
                                @JavascriptInterface
                                fun isPreviewVisible(): Boolean {
                                    return isNativePreviewVisible
                                }

                                @Suppress("unused")
                                @JavascriptInterface
                                fun setPreviewVisible(visible: Boolean) {
                                    isNativePreviewVisible = visible
                                }

                                @Suppress("unused")
                                @JavascriptInterface
                                fun reportStatus(message: String?) {
                                    Timber.w("ScreenShareBridgeJS: ${message.orEmpty()}")
                                }
                            },
                            "screenShareBridge"
                        )
                        state.eventSink(CallScreenEvents.SetupMessageChannels(interceptor))
                        val pipController = WebViewPipController(webView)
                        pipState.eventSink(PictureInPictureEvents.SetPipController(pipController))
                    },
                    onDestroyWebView = { webView ->
                        // Reset audio mode
                        webViewAudioManager?.onCallStopped()
                        if (callWebView === webView) {
                            callWebView = null
                        }
                    }
                )

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp),
                    horizontalAlignment = Alignment.End,
                ) {
                    if (isNativePreviewVisible) {
                        nativePreviewBitmap?.let { bitmap ->
                            AndroidView(
                                modifier = Modifier
                                    .padding(bottom = 8.dp)
                                    .size(width = 120.dp, height = 200.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .border(1.dp, ElementTheme.colors.borderAccentSubtle, RoundedCornerShape(16.dp))
                                    .background(ElementTheme.colors.bgSubtleSecondary),
                                factory = { context ->
                                    ImageView(context).apply {
                                        scaleType = ImageView.ScaleType.FIT_CENTER
                                    }
                                },
                                update = { imageView ->
                                    imageView.setImageBitmap(bitmap)
                                }
                            )
                        }
                    }
                    screenShareStatus?.let { status ->
                        if (status == ScreenShareStatus.Denied) {
                            Text(
                                modifier = Modifier.padding(bottom = 8.dp),
                                text = stringResource(R.string.call_screen_share_action_denied_android),
                                color = ElementTheme.colors.textPrimary,
                                style = ElementTheme.typography.fontBodySmMedium,
                            )
                        }
                    }
                }
            }
            when (state.urlState) {
                AsyncData.Uninitialized,
                is AsyncData.Loading ->
                    ProgressDialog(text = stringResource(id = CommonStrings.common_please_wait))
                is AsyncData.Failure -> {
                    Timber.e(state.urlState.error, "WebView failed to load URL: ${state.urlState.error.message}")
                    ErrorDialog(
                        content = state.urlState.error.message.orEmpty(),
                        onSubmit = { state.eventSink(CallScreenEvents.Hangup) },
                    )
                }
                is AsyncData.Success -> Unit
            }
        }
    }
}

private fun WebView.notifyScreenSharePermissionResult(granted: Boolean) {
    val jsGranted = if (granted) "true" else "false"
    post {
        Timber.w("Dispatching screen-share permission result to WebView JS: granted=$granted")
        evaluateJavascript(
            """
            (() => {
              const granted = $jsGranted;
              window.dispatchEvent(new CustomEvent('elementx:screenshare-permission-result', { detail: { granted } }));
              if (window.controls && typeof window.controls.onNativeScreenSharePermissionResult === 'function') {
                window.controls.onNativeScreenSharePermissionResult(granted);
              }
              return 'dispatched';
            })();
            """.trimIndent(),
            { result ->
                Timber.w("WebView JS permission dispatch completed with result: $result")
            }
        )
    }
}

private enum class ScreenShareStatus {
    Granted,
    Denied,
}

private fun decodePreviewBitmap(base64: String): Bitmap? {
    return runCatching {
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()
}

@Composable
private fun InvalidAudioDeviceDialog(
    invalidAudioDeviceReason: InvalidAudioDeviceReason,
    onDismiss: () -> Unit,
) {
    ErrorDialog(
        content = when (invalidAudioDeviceReason) {
            InvalidAudioDeviceReason.BT_AUDIO_DEVICE_DISABLED -> {
                stringResource(R.string.call_invalid_audio_device_bluetooth_devices_disabled)
            }
        },
        onSubmit = onDismiss,
    )
}

@Composable
private fun CallWebView(
    url: AsyncData<String>,
    userAgent: String,
    onPermissionsRequest: (PermissionRequest) -> Unit,
    onConsoleMessage: (ConsoleMessage) -> Unit,
    onCreateWebView: (WebView) -> Unit,
    onDestroyWebView: (WebView) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (LocalInspectionMode.current) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text("WebView - can't be previewed")
        }
    } else {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                WebView(context).apply {
                    onCreateWebView(this)
                    setup(
                        userAgent = userAgent,
                        onPermissionsRequested = onPermissionsRequest,
                        onConsoleMessage = onConsoleMessage,
                    )
                }
            },
            update = { webView ->
                if (url is AsyncData.Success && webView.url != url.data) {
                    webView.loadUrl(url.data)
                }
            },
            onRelease = { webView ->
                onDestroyWebView(webView)
                webView.destroy()
            }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun WebView.setup(
    userAgent: String,
    onPermissionsRequested: (PermissionRequest) -> Unit,
    onConsoleMessage: (ConsoleMessage) -> Unit,
) {
    layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
    )

    with(settings) {
        javaScriptEnabled = true
        allowContentAccess = true
        allowFileAccess = true
        domStorageEnabled = true
        mediaPlaybackRequiresUserGesture = false
        @Suppress("DEPRECATION")
        databaseEnabled = true
        loadsImagesAutomatically = true
        userAgentString = userAgent
    }

    webChromeClient = object : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) {
            onPermissionsRequested(request)
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            onConsoleMessage(consoleMessage)
            return true
        }
    }
}

private fun WebView.addBackHandler(onBackPressed: () -> Unit) {
    addJavascriptInterface(
        object {
            @Suppress("unused")
            @JavascriptInterface
            fun onBackPressed() = onBackPressed()
        },
        "backHandler"
    )
}

@PreviewsDayNight
@Composable
internal fun CallScreenViewPreview(
    @PreviewParameter(CallScreenStateProvider::class) state: CallScreenState,
) = ElementPreview {
    CallScreenView(
        state = state,
        pipState = aPictureInPictureState(),
        requestPermissions = { _, _ -> },
        requestScreenSharePermission = {},
        onConsoleMessage = {},
    )
}

@PreviewsDayNight
@Composable
internal fun InvalidAudioDeviceDialogPreview() = ElementPreview {
    InvalidAudioDeviceDialog(invalidAudioDeviceReason = InvalidAudioDeviceReason.BT_AUDIO_DEVICE_DISABLED) {}
}
