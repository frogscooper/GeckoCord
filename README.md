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

Not yet: background voice foreground service, closed-app push notifications, official token bridge.

## Build

- Android Studio / JDK 17+
- minSdk 26, targetSdk 36 (compileSdk 37.2)
- GeckoView from `https://maven.mozilla.org/maven2/`

```bash
./gradlew :app:assembleDebug
```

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
