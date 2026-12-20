# VideoTogether Android

Experimental native Android port scaffold for VideoTogether.

## Compatibility target
- Minimum Android version: Android 7.0 (API 24)
- ABI target: ARMv7 and ARM64 (the current Java-only scaffold is ABI-independent)
- One APK target for Android 7.0 and newer devices

## Current status
This repository currently contains the Android Gradle project scaffold and a GitHub Actions debug-APK build. It is **not yet a functional VideoTogether client**. The upstream project is a browser extension (Manifest V3); its extension APIs and playback synchronization logic still need to be ported to Android.

## Build
GitHub Actions builds a debug APK on every push to `main`, and can also be started manually from the Actions tab.
