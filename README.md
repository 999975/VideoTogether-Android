# VideoTogether Android

Experimental native Android port scaffold and playback prototype.

## Compatibility target
- Minimum Android version: Android 7.0 (API 24)
- ABI target: ARMv7 and ARM64 (Java playback code is ABI-independent)
- One APK target for Android 7.0 and newer devices

## Playback and cache prototype
- Plays direct HTTP(S) MP4 and HLS (m3u8) video URLs.
- Uses AndroidX Media3 ExoPlayer with a 15–60 second playback buffer.
- Caches streamed media data on disk with a 512 MB least-recently-used limit.
- Cache is temporary application cache and may be cleared by Android; this is not offline download storage.

## Current status and limitations
This is not yet a complete VideoTogether client. The upstream project is a browser extension; its room creation/joining, signaling, and synchronized playback logic still need to be ported. The current player accepts direct video URLs, not arbitrary video website pages. HLS caching depends on the stream's segment behavior and server support.

## Build
GitHub Actions builds a debug APK on every push to `main`, and can also be started manually from the Actions tab.
