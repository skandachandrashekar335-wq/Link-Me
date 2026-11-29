## 0. Zero Play Protect Fraud Triggers (MANDATORY, enforced by the build)

Google Play Protect **Enhanced Fraud Protection** hard-blocks sideloaded APKs (installed from
`Downloads` or Chrome) that declare sensitive-data access — even when the APK is correctly signed.
The block reads: *"App blocked to protect your device — This app can request access to sensitive
data."*

`AndroidBridge.apk` must therefore **never** declare, in `android/app/src/main/AndroidManifest.xml`
or in any merged manifest:

- `BIND_NOTIFICATION_LISTENER_SERVICE`
- `BIND_ACCESSIBILITY_SERVICE`
- `BIND_DEVICE_ADMIN`
- `REQUEST_INSTALL_PACKAGES`
- `SYSTEM_ALERT_WINDOW`
- `QUERY_ALL_PACKAGES`
- `RECEIVE_SMS`, `READ_SMS`, `READ_CALL_LOG`, `READ_CONTACTS`
- `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`
- `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO`

Rules that follow from this:

1. **One unified APK.** Never reintroduce a notification add-on module or a second APK split. The
   `:app` module is the only artifact (`AndroidBridge-<tag>.apk`).
2. **Notification mirroring uses Shizuku, not a `NotificationListenerService`.** Live notifications
   are read through `ShizukuNotificationMirror` (`dumpsys notification --noredact`); the mirror is
   read-only, so inline replies/dismiss are reported as unsupported rather than re-adding the
   service.
3. **No storage or package-query permissions.** File picking uses the Storage Access Framework
   (`ActivityResultContracts.OpenMultipleDocuments`) and saving uses `MediaStore.Downloads`; both
   need zero permissions.
4. **Automation uses Shizuku.** Cursor/keyboard injection (`RemoteControlExecutor`) and notification
   reads shell out through Shizuku — never an `AccessibilityService` or `DeviceAdminReceiver`.
5. **Only one `BIND_*` permission is allowed:** `BIND_QUICK_SETTINGS_TILE` on
   `.service.ClipboardTileService`, because SystemUI requires it to bind the Quick Settings tile.
6. **Defensive manifest removals stay.** The `<uses-permission ... tools:node="remove"/>` block
   strips these permissions if a transitive AAR tries to merge them in. Do not delete it.

### Enforcement (do not weaken)

- **Gradle:** `:app:verifyPlayProtectCompliance` reads every merged manifest
  (`app/build/intermediates/merged_manifests/**/AndroidManifest.xml`), fails on any forbidden marker
  or disallowed `BIND_*` service permission, and is `finalizedBy` `:app:assembleRelease`.
- **CI (`ci.yml`):** runs `:app:verifyPlayProtectCompliance` and additionally greps
  `aapt2 dump permissions` + `aapt2 dump xmltree` output from the debug APK.
- **Release (`release.yml`):** after signing, greps `aapt2 dump permissions` +
  `aapt2 dump xmltree` on the final `AndroidBridge-<tag>.apk` and aborts the release on any trigger.
- **Signing continuity:** releases must be signed by `android/keystore/linkme-release.p12`
  (or a secret keystore with the same certificate). `release.yml` compares the APK signer
  certificate SHA-256 against `android/keystore/EXPECTED_CERT_SHA256.txt` and fails the release if it
  changed, so users can upgrade `v3.1.1 -> v3.2.0 -> v4.0.0` in place. **Never regenerate the
  keystore** to "fix" a signing error.

If `verifyPlayProtectCompliance` fails, remove the offending manifest entry or move the capability to
Shizuku. Never delete, relax or bypass the task, and never re-tag a release that failed the gate.

### Pairing (Bluetooth code handshake, no QR)

Pairing is a single deterministic link, and the camera is gone for good:

1. The Mac advertises its GATT service (`414D0001-…`) with its alias; the phone scans for it in
   `PairingGattClient` and lists the Macs it can see.
2. The phone (GATT client) writes `PAIR_HELLO` and the Mac answers with its own `PAIR_HELLO` carrying
   the session `nonce`. Both sides derive the same 6-digit SAS from X25519 + HKDF.
3. The Mac displays the code; the user types it on the phone. Only a matching code releases
   `PAIR_COMMIT`, which the Mac verifies with `sasMacHex` before trusting the peer and answering
   `PAIR_ACK`.

Rules: never reintroduce a QR/CameraX scanner, never add a second APK, and never bring back the old
"PAIR_HELLO over the phone's peripheral + LAN TCP + RFCOMM + USB adb-reverse" fallback ladder — it
raced four transports and surfaced only a 20 s timeout. Pairing state lives in `PairingScreen.kt` /
`PairingGattClient.kt` (Android) and `PairingFeature.swift` / `PairingView.swift` (macOS).

---

## 5. Development & Verification Guide

### Local Build Commands

- **macOS:**
  ```bash
  cd macos
  swift build                # Debug build
  swift build -c release     # Release build
  # To run unit tests (requires Xcode 16 active via xcode-select):
  swift test
  ```

- **Android:**
  ```bash
  cd android
  ./gradlew :app:assembleDebug
  ./gradlew :app:testDebugUnitTest
  # Assemble release APK (also runs verifyPlayProtectCompliance):
  ./gradlew :app:assembleRelease
  # Run the Play Protect gate on its own (merged manifests must already exist):
  ./gradlew :app:verifyPlayProtectCompliance
  ```

  Local Android builds (Homebrew JDK 17 + command-line tools):
  ```bash
  export JAVA_HOME=/opt/homebrew/opt/openjdk@17
  export PATH="$JAVA_HOME/bin:$PATH"
  ./gradlew :app:testDebugUnitTest :app:assembleRelease :app:verifyPlayProtectCompliance --no-daemon
  ```

- **Protocol validation:**
  ```bash
  python3 -m json.tool protocol/schema.json > /dev/null
  python3 -m json.tool protocol/test_vectors.json > /dev/null
  ```

- **Permission safety lint (source manifest, fast pre-check):**
  ```bash
  for perm in \
    BIND_NOTIFICATION_LISTENER_SERVICE \
    BIND_ACCESSIBILITY_SERVICE \
    BIND_DEVICE_ADMIN \
    REQUEST_INSTALL_PACKAGES \
    SYSTEM_ALERT_WINDOW \
    QUERY_ALL_PACKAGES \
    READ_EXTERNAL_STORAGE \
    WRITE_EXTERNAL_STORAGE \
    READ_MEDIA_IMAGES \
    READ_MEDIA_VIDEO \
    READ_MEDIA_AUDIO; do
    if grep -q "$perm" android/app/src/main/AndroidManifest.xml; then
      echo "ERROR: Play Protect trigger $perm present!" && exit 1
    fi
  done
  echo "Clean!"
  ```

---

## 6. Git & Release Workflow

### Remotes

- **Git Branch:** `linkme-main`
- **Tracked Remote:** `linkme` (`https://github.com/skandachandrashekar335-wq/Link-Me.git`)
- **Push Commands:**
  ```bash
  git push linkme linkme-main:main
  git push linkme <tag_name>
  ```

- **Important:**
  - NEVER push to `origin` (points to `SUTRA.git`).
  - Never commit untracked folder `projects/`.
  - **No AI attribution, ever.** Commit messages must end at their own last line: no `Co-Authored-By`, no "Generated with" line, no tool or assistant name. The repository's contributor list must contain only its human owner.
  - Releasing a new version requires bumping `versionCode`/`versionName` in `android/app/build.gradle.kts`, `CFBundleShortVersionString`/`CFBundleVersion` in `macos/Resources/Info.plist`, pushing to `linkme linkme-main:main`, and tagging `vX.Y.Z`. CI/Release workflows will automatically assemble and publish the release.
  - Release signing uses the committed `android/keystore/linkme-release.p12` (alias `linkme`, PKCS12, store/key password `linkme-release-v2`). Its certificate SHA-256 is pinned in `android/keystore/EXPECTED_CERT_SHA256.txt`; the release job refuses to publish a differently signed APK.
  - Every release must pass `verifyPlayProtectCompliance` (see §0). A tag whose Release run fails the gate must be fixed and re-tagged, never published around.
