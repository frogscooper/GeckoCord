# GeckoCord

Android Discord client that loads `https://discord.com/app` inside **Mozilla GeckoView** instead of Chromium `WebView`.

Inspired by Vendroid / VendroidEnhanced (web Discord + injected client mod), rewritten so the engine is Gecko rather than Android System WebView.

## Why GeckoView

- Engine version is bundled with the APK, not whatever WebView the OEM shipped.
- Full Firefox/Gecko web platform.
- Independent of Google WebView updates and flags.

## Status

Scaffold / MVP:

- GeckoRuntime + GeckoSession hosting Discord web
- Desktop user-agent (Discord mobile site is incomplete), reshaped into a phone layout by a built-in extension (`app/src/main/assets/mobile/`): channel list and chat are separate screens; edge-swipe or Back to move between them, swipe from the right edge for the member list
- Long-press the **You** tab to open native GeckoCord Settings: Vencord/Equicord WebExtension loader, custom CSS injection, User-Agent mode, cache clear, and GitHub Releases update checker
- Microphone foreground service (`VoiceService`) to keep active voice calls alive in the background, plus live in-session notifications via `WebNotificationDelegate`
- Opt-in closed-app push notifications via `GatewayService` (lightweight Discord Gateway v10 WebSocket foreground service with `BootReceiver` auto-start, deep-link tap actions, and no FCM/third-party server)

Not yet: release keystore signing, official token bridge.

## Build

- Android Studio / JDK 17+
- minSdk 26, targetSdk 36 (compileSdk 37.2)
- GeckoView from `https://maven.mozilla.org/maven2/`

```bash
./gradlew :app:runUnitTests
./gradlew :app:assembleDebug
# Optional per-ABI splits (arm64-v8a, armeabi-v7a, x86_64 + universal):
./gradlew :app:assembleDebug -PabiSplits=true
```

For manual release verification on a device or emulator, see the [On-Device Smoke Test Checklist](docs/SMOKE_TEST.md).

Debug builds accept JavaScript from adb, run in the page's content script, with results logged under the `GeckoCordEval` tag:

```bash
adb shell am broadcast -a dev.geckocord.EVAL --es b64 "$(printf 'return document.title' | base64 -w0)"
adb logcat -s GeckoCordEval
```

First GeckoView download is large (~80-150 MB AAR).

## Disclaimer

Unofficial client. Discord ToS does not allow third-party clients. Use an alt.

## License

GPL-3.0
