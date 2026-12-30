# GeckoCord On-Device Smoke Test Checklist

Run this checklist on a real device or Android emulator (API 26+; also test API 33+ for notification/predictive back and API 31+ for communication audio device routing) before tagging a release.

## 1. Core Launch & Navigation
- [ ] Cold launch opens `https://discord.com/app` and shows the 2dp Blurple top progress bar while loading.
- [ ] Login persists across app restart and process kill.
- [ ] Mobile layout reshapes channel list and chat into separate screens.
- [ ] Edge-swipe and system Back (including predictive back gesture on API 33+) navigate cleanly between member list → chat → channel list → exit.
- [ ] Disconnecting Wi-Fi/cellular shows the `offline_overlay`; tapping Retry reloads the session once reconnected.
- [ ] Killing/crashing the GeckoView content process recovers cleanly without crashing the app.

## 2. Files, Links & Share Sheet
- [ ] Uploading an image/file from the message composer opens the system picker and attaches the file.
- [ ] Downloading an attachment/file triggers a system download.
- [ ] Tapping an external link opens outside the app with tracking parameters (`utm_*`, `fbclid`, `gclid`, etc.) stripped.
- [ ] Opening a `discord.com/channels/...`, `discord.com/invite/...`, or `discord.gg/...` deep link routes into GeckoCord.
- [ ] Sharing text or images from another app via Android Share Sheet populates the composer / queues the file upload.
- [ ] Tapping a notification while the app is open performs an in-app SPA jump to the target channel/message without a full reload.

## 3. Mods, CSS & Settings
- [ ] Long-pressing the **You** tab opens native `SettingsActivity`.
- [ ] Installing **Vencord** (`devbuild`) downloads, extracts safely, registers `file://` built-in extension, and loads after reload.
- [ ] Installing **Equicord** (`latest`) works the same way and switches cleanly without conflicts.
- [ ] Sideloading a custom Firefox extension `.zip` URL installs and persists across restarts.
- [ ] CSS presets (**AMOLED**, **Hide Upsells**, **Compact Chat**) and custom CSS inject live into `<style id="gc-custom-css">`.
- [ ] User-Agent toggle switches between desktop Firefox UA and default, taking effect on reload.
- [ ] Telemetry blocker toggles blocking of `/api/*/science` requests.
- [ ] Cache clear completes cleanly; GitHub Releases update checker reports current/newer version accurately.

## 4. Security & Push Notifications
- [ ] Enabling opt-in session token grab reads the token only when explicitly triggered and stores it encrypted via AndroidKeyStore (`TokenVault`).
- [ ] Enabling `GatewayService` starts the `remoteMessaging` foreground service, connects to Discord Gateway v10, and posts DM/mention/reply notifications while the app is closed.
- [ ] Rebooting the device restarts `GatewayService` via `BootReceiver` when enabled.
- [ ] `UnifiedPushReceiver` handles incoming push broadcasts when registered with a distributor.
- [ ] Enabling Biometric/PIN app lock prompts via `BiometricPrompt` on launch/resume.

## 5. Voice & Picture-in-Picture
- [ ] Joining a voice channel starts `VoiceService` (`microphone` foreground service) and keeps audio alive when backgrounded.
- [ ] Notification actions (**Mute**, **Deafen**, **Audio**, **Stop**) sync with Discord UI (`aria-checked`) and **Stop** disconnects the call.
- [ ] Audio output cycling routes cleanly between speaker, Bluetooth, and wired/headset on API 31+.
- [ ] Leaving the app during an active voice call enters Picture-in-Picture mode and returns cleanly when tapped.
- [ ] Active web notifications forward tap (`click()`) and swipe-dismiss (`dismiss()`).

## Automated Checks
```bash
./gradlew :app:runUnitTests :app:assembleDebug --no-daemon
```
