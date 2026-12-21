# VideoTogether Android

Experimental native Android client prototype based on the public VideoTogether room protocol.

## Compatibility
- Minimum Android version: Android 7.0 (API 24)
- Java implementation; supports ARMv7 and ARM64 devices
- One APK target for Android 7.0 and newer

## Current prototype features
- Direct HTTP(S) MP4 and HLS (m3u8) playback using AndroidX Media3.
- Automatic playback buffering and a 200 MB least-recently-used disk cache. This is temporary cache, not offline download storage.
- Initial VideoTogether room create/join interface using the upstream WebSocket service.
- Host sends playback state periodically; room members apply URL, seek position, pause/play and playback speed updates.
- Room HLS playlist and segment coordination is handled by the app's room synchronization protocol; playback itself connects directly to the media origin.

## Known limitations
- This is an early protocol integration and has not yet been fully tested against the live VideoTogether service or on physical devices.
- It currently plays direct media URLs only; it does not extract video URLs from arbitrary streaming websites.
- Voice chat and chat messages are not implemented.
- Room synchronization may need protocol adjustments after real-device testing.

## Build
GitHub Actions builds a debug APK on pushes to the `main` and `restart-from-run-150` branches. Open the Actions run and download the `VideoTogether-Android-debug` artifact.
