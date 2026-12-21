# VideoTogether Android

Experimental native Android client prototype based on the public VideoTogether room protocol.

## Compatibility
- Minimum Android version: Android 7.0 (API 24)
- Java implementation; supports ARMv7 and ARM64 devices
- One APK target for Android 7.0 and newer

## Current prototype features
- Direct HTTP(S) MP4 and HLS (m3u8) playback using AndroidX Media3.
- Automatic playback buffering and disk cache with a 512 MB least-recently-used limit. This is temporary cache, not offline download storage.
- Initial VideoTogether room create/join interface using the upstream WebSocket service.
- Host sends playback state periodically; room members apply URL, seek position, pause/play and playback speed updates.

## Known limitations
- This is an early protocol integration and has not yet been tested against the live VideoTogether service or on physical devices.
- It currently plays direct media URLs only; it does not extract video URLs from arbitrary streaming websites.
- Voice chat, chat messages, HLS URL relay, advanced member loading coordination and some upstream extension behaviors are not implemented.
- Room synchronization may need protocol adjustments after real-device testing.

## Build
GitHub Actions builds a debug APK on every push to `main`. Open the Actions run and download the `VideoTogether-Android-debug` artifact.
