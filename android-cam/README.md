# Scrcpy Cam (`android-cam`)

Companion Android TCP receiver and LSPosed virtual camera module for `scrcpy-mobile`.

## Features
- **SCAM v1 TCP Receiver Foreground Service**: Listens on `0.0.0.0:19527` (configurable) for live H.264 Annex-B or JPEG frames pushed from iOS `Scrcpy Remote` over Wi-Fi or EasyTier/Tailscale VPN.
- **Transparent Physical-Camera Bypass**: Exposes a fast local loopback relay (`127.0.0.1:19528`). When no iPhone stream is active (disconnected, idle >3000ms, or master switch turned off), target apps bypass the hook in <5ms and use the real physical camera natively.
- **Camera1 + Camera2 / CameraX Virtual Camera**:
  - Draws oriented, aspect-preserved frames to preview `Surface` / `SurfaceTexture` targets.
  - Feeds exact-dimension **NV21** frames to Camera1 `PreviewCallback` / `PreviewCallbackWithBuffer` / `OneShotPreviewCallback`.
  - Tracks Camera2 / CameraX `ImageReader` instances and injects stride-aligned **YUV_420_888** frames via `ImageWriter` (for QR code scanners such as WeChat, Alipay, ZXing, MLKit) plus **JPEG** still captures.

## Build Locally
```bash
cd android-cam
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

## Installation & Testing on Rooted Android (LSPosed)
1. Install `scrcpy-cam-release.apk` (or `scrcpy-cam-debug.apk`) on the Android phone.
2. Open **LSPosed Manager** -> **Modules** -> enable **Scrcpy Cam**.
3. In the module's scope list, enable:
   - `Scrcpy Cam` (`com.fengkaobanli.scrcpycam`) — for active status self-check
   - Target apps (e.g., WeChat `com.tencent.mm`, Alipay `com.eg.android.AlipayGphone`, Camera, browser)
4. Force-stop the target apps (or reboot once).
5. Open **Scrcpy Cam**, confirm **LSPosed Active**, tap **Start Receiver Service**, and copy the displayed `IP:19527` address (EasyTier/VPN or Wi-Fi).
6. Start camera streaming from iOS `Scrcpy Remote` to that `IP:19527` and verify the live preview inside **Scrcpy Cam**.
7. Open WeChat Scan / Alipay Scan / Camera — the iPhone camera feed appears and decodes QR codes. Stop streaming on iPhone and reopen the scanner to confirm physical camera bypass is restored automatically.
