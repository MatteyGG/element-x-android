# Deployment Log

## 2026-03-13

- Issue: real device (USB) shows an in-app notification error dialog.
- Symptom text: `An error occurred, you may not receive notifications for new messages.`
- Reason shown by app: `No distributors available.`
- Scope observed: reproduced on emulator and on a real Android phone.
- Impact: push/notification delivery may be unavailable; call/screen share testing can continue.
- Follow-up: investigate F-Droid push distributor setup and notification provider configuration.

## 2026-03-13 (Screen Share Prototype)

- Built and installed `fdroidDebug` to device `10839153CM012725`.
- Confirmed permission flow works end-to-end:
  - `Native screen-share permission result: granted=true`
  - `MediaProjection permission result stored by bridge service`
  - `Dispatching screen-share permission result to WebView JS: granted=true`
- Confirmed current blocker in WebView runtime:
  - `no screen-share controls method found` (Element Call controls has no screen-share API exposed)
  - `getDisplayMedia is unavailable`
  - `native fallback result=false`
- Added JS-side interception for `io.element.device_mute` in `WebViewWidgetMessageInterceptor` + `CallScreenView` bridge to avoid forwarding this host-handled action to Matrix driver.
- Added UX fix: temporary screen-share status text now auto-hides after 2.5 seconds.

## 2026-03-13 (Screen Share Canvas Bridge)

- Implemented native frame bridge from `MediaProjection` to WebView:
  - Added `NativeScreenFrameStore` for latest JPEG frame (base64).
  - Updated `NativeScreenCaptureSession` to encode sampled RGBA frames into JPEG and publish to the store.
- Implemented JS fallback in `CallScreenView` when `getDisplayMedia` is unavailable:
  - Creates hidden `canvas`, starts `canvas.captureStream(8)`.
  - Replaces outgoing WebRTC sender video track with canvas stream track.
  - Polls native frames via `screenShareBridge.pollLatestJpegBase64()` and draws to canvas.
- Added JS bridge methods:
  - `screenShareBridge.pollLatestJpegBase64()`
  - `screenShareBridge.isCaptureActive()`
- Build and install status:
  - `:features:call:impl:compileDebugKotlin` — success.
  - `:app:assembleFdroidDebug` — success.
  - Installed to USB device `10839153CM012725` using `adb install -r -d`.

## 2026-03-13 02:14:45
- End-to-end on real device confirmed: MediaProjection permission flow completes and native capture runs (storeSeq increments).
- JS bridge path confirmed: permission result dispatched to WebView, direct canvas invocation executed, status callbacks received.
- Current blocker: ScreenShareBridgeJS: canvas attach failed: no sender/addTrack path (no attachable outbound video sender/pc in current widget state).
- Added retries + global RTCPeerConnection discovery in CallScreenView bridge logic; further validation blocked by unstable UI navigation automation (AFK room row taps intermittently ignored).

## 2026-03-13 02:27:00
- Rebuilt and installed latest `fdroidDebug` with expanded screen-share attach strategy.
- Confirmed on-device permission flow again with positive grant:
  - `Dispatching screen-share permission result to WebView JS: granted=true`
- Confirmed persistent runtime blocker after grant:
  - `canvas attach ... pcs=0`
  - `canvas attach no livekit participants found`
  - `canvas attach failed: no sender/addTrack path`
- Implemented additional JS probing in `CallScreenView`:
  - Added same-origin iframe window discovery (`__elementXGetCandidateWindows`).
  - Extended peer-connection and LiveKit participant scanning across discovered windows.
  - Applied `setOutputEnabled(true)` retry across discovered windows before attach retries.
- Current status: MediaProjection + native bridge path is alive; outgoing WebRTC/LiveKit publish target still not discovered in active widget context.
- Next step after device reconnect: rerun call flow and check if cross-frame discovery now finds sender/participant; if still empty, hook directly into widget-level screen-share control/state path in embedded app.

## 2026-03-13 10:55:00
- Switched from the external WebView-only prototype path to a forked local `element-call` flow:
  - local substitution is enabled through `settings.gradle.kts`
  - Android app now consumes `_ext_element_call/embedded/android` instead of the remote `element-call-embedded` artifact
- Patched the forked `element-call` so Android WebView screen share can use the native bridge when browser `getDisplayMedia()` is unavailable:
  - `src/state/CallViewModel/localMember/LocalMember.ts`
  - `src/@types/global.d.ts`
- Confirmed native screen capture is real and visible in app via `Native preview`.
- Confirmed end-to-end screen share works on real device and is visible to a second user on PC.
- Important runtime confirmations observed in logs during successful runs:
  - `Native screen capture started`
  - `Dispatching screen-share permission result to WebView JS: granted=true`
  - `toggleScreenSharing called. Switching On`
  - `Local track published`
  - remote user visibly receives the shared phone screen
- Stabilization fixes applied in host Android app:
  - removed duplicate auto-start / duplicate permission-result dispatch paths that caused `On -> Off` self-toggle behavior
  - wired the native floating button to trigger the embedded Element Call screen-share flow instead of directly forcing canvas publish logic
- Known remaining cleanup:
  - debug logs are still verbose
  - `Native preview` overlay should be hidden or feature-flagged before release
  - stop/unshare and repeated start/stop cycles still need dedicated verification
