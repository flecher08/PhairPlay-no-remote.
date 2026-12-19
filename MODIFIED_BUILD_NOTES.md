# PhairPlay – reduced-permissions Google TV build

This source tree is based on the uploaded `PhairPlay-main.zip` project.

## Changes

- Removed the `PhairPlayAccessibilityService` declaration from the Android manifest.
- Replaced the accessibility implementation with a no-op compatibility shim so existing call sites compile without exposing an Android AccessibilityService.
- Removed the device-admin receiver and implementation.
- Removed device-admin screen locking from the HomeKit power-off path. HomeKit can still end the active playback session.
- Updated Settings actions to explain that system-wide accessibility remote control and device-admin screen locking are not included.
- Kept the AirPlay, DLNA, media, HomeKit pairing and playback code otherwise intact.

## Build

Open this project in Android Studio with the Android SDK and required Gradle toolchain installed, then build the `googletvRelease` variant. Alternatively, from the project root run:

```bash
./gradlew assembleGoogletvRelease
```

The expected output is under:

```text
app/build/outputs/apk/googletv/release/
```

A local build without release signing credentials may produce an unsigned release APK. For a test build, `assembleGoogletvDebug` is normally signed with the local Android debug key.

## Important limitations

This environment did not have an Android SDK or a cached Gradle distribution, and outbound network access to `services.gradle.org` was unavailable. Therefore the modified source has **not** been compiled or runtime-tested here, and this archive is not an installable APK. Build and test it before installing on a TV.

Removing the accessibility service and device-admin receiver removes those capabilities from the app manifest. It cannot guarantee that Google Play Protect will allow sideloading; Play Protect may still show a generic warning for apps installed outside Google Play.
