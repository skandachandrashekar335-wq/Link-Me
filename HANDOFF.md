# Link-Me (`v3.1.1`) — Project Handoff & Technical Context

> **Last Updated:** November 29, 2026  
> **Repository:** `https://github.com/skandachandrashekar335-wq/Link-Me.git`  
> **Latest Release:** `v3.1.1`  
> **Git Remote:** `linkme` (`linkme-main` -> `linkme/main`). *Note: `origin` points to an external repo (`SUTRA.git`); NEVER push to `origin`.*

---

## 1. Project Overview & Vision

**Link-Me** is a private, zero-cloud desktop continuity and phone-mirroring suite connecting macOS (Apple Silicon / Intel, macOS 14+) and Android (Android 8.0+, API 26-35).

It delivers an Apple **iPhone Mirroring**-style experience for Android phones on macOS:

- A borderless, floating desktop phone chassis window (`PhoneMirrorPanel`) with 1-to-1 aspect ratio, rounded corners, hardware chrome, and liquid glass styling.
- Real-time mouse click, drag/scroll gestures, and Mac keyboard typing forwarded to Android.
- Stealth display blackout mode (phone screen stays dark/sleeps while operated from Mac).
- Zero reliance on external servers: all communication happens strictly peer-to-peer over **Bluetooth Classic RFCOMM** and **Wi-Fi mTLS 1.3**.
- Published as two production assets: `MacBridge-v3.0.0.dmg` and `AndroidBridge-v3.0.0.apk`.

---

## 2. System Architecture

```
┌────────────────────────────────────────────────────────┐
│                    macOS (MacBridge)                   │
│  Swift 6 • AppKit • SwiftUI • Liquid Glass UI Engine  │
└────────────┬───────────────────────────────┬───────────┘
             │                               │
    Bluetooth Classic (SPP)            Wi-Fi (mTLS 1.3)
      RFCOMM Stream Socket             LAN Turbo Channel
   (Pairing, Control, Clipboard,        (60 FPS Screen Mirror,
       Notifications, Media)              Large File Beams)
             │                               │
┌────────────┴───────────────────────────────┴───────────┐
│                 Android (AndroidBridge)                │
│   Kotlin 2.0 • Jetpack Compose • Shizuku • CameraX    │
└────────────────────────────────────────────────────────┘
```

### Module Structure

1. **`macos/` (Swift Package Manager Target):**
   - **`MacBridgeCore`**: Pure headless library containing crypto (`PairingCrypto.swift`, `TrustStore.swift`, `IdentityManager.swift`), wire protocol (`WireFrame.swift`), RFCOMM transport (`MacBtRfcommTransport.swift`), Wi-Fi mTLS (`WifiTlsServer.swift`, `WifiTlsClient.swift`), dual-transport router (`TransportManager.swift`), and features (`ClipboardSyncManager`, `FileTransferManager`, `ScreenMirrorManager`, `TelemetryFeature`, `MacNotificationManager`).
   - **`MacBridgeApp`**: Native desktop UI (`MacBridgeApp.swift`, `BridgeStudioWindow.swift`, `PhoneMirrorWindowController.swift`, `ScreenMirrorView.swift`, `PairingView.swift`, `MenuBarDashboardView.swift`).
   - **`MacBridgeCoreTests`**: Unit and integration test suites.
2. **`android/` (Gradle Single-Module Project):**
   - **`:app`**: Unified single APK (`com.linkme.androidbridge`). Contains Jetpack Compose UI (`MainActivity.kt`, `BridgeHomeScreen.kt`, `PairingScreen.kt`), the Bluetooth pairing client (`core/transport/PairingGattClient.kt`), Foreground Service (`BridgeForegroundService.kt`), Shizuku-backed notification mirroring (`BridgeNotificationListener.kt` → `ShizukuNotificationMirror`), MediaProjection Screen Mirror (`ScreenMirrorService.kt`), and Shizuku Cursor/Keyboard injection (`RemoteControlExecutor.kt`).
   - *Note: The legacy `:notify-addon` module was merged into `:app` in `v3.0.0`. In `v3.1.1` the merged `NotificationListenerService` declaration was removed as well: it required `BIND_NOTIFICATION_LISTENER_SERVICE`, which makes Google Play Protect Enhanced Fraud Protection hard-block sideloaded APKs. Mirroring is now read-only through Shizuku. `:app` is the only artifact — no second APK exists or may be reintroduced.*
   - **Play Protect policy (never regress):** `android/app/src/main/AndroidManifest.xml` must stay free of `BIND_NOTIFICATION_LISTENER_SERVICE`, `BIND_ACCESSIBILITY_SERVICE`, `BIND_DEVICE_ADMIN`, `REQUEST_INSTALL_PACKAGES`, `SYSTEM_ALERT_WINDOW`, `QUERY_ALL_PACKAGES`, SMS/CALL_LOG/CONTACTS reads and legacy storage/media permissions. `./gradlew :app:verifyPlayProtectCompliance` enforces this on the merged manifests, CI runs it, and the Release workflow greps `aapt2 dump permissions`/`dump xmltree` on the signed APK before publishing. The only permitted `BIND_*` is `BIND_QUICK_SETTINGS_TILE` (Quick Settings tile). Release APKs must keep the certificate pinned in `android/keystore/EXPECTED_CERT_SHA256.txt` so updates install in place.
3. **`protocol/`**:
   - `schema.json`: Formal JSON Schema for all wire message payloads.
   - `test_vectors.json`: Cross-platform test vectors for framing, crypto, and replay tests.

---

## 3. Core Subsystems & Technical Details

### A. Dual-Link Wireless Transport Router
