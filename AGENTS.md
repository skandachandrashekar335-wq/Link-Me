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
  # Assemble release APK:
  ./gradlew :app:assembleRelease
  ```

- **Protocol validation:**
  ```bash
  python3 -m json.tool protocol/schema.json > /dev/null
  python3 -m json.tool protocol/test_vectors.json > /dev/null
  ```

- **Permission safety lint:**
  ```bash
  for perm in \
    android.permission.BIND_ACCESSIBILITY_SERVICE \
    android.permission.BIND_DEVICE_ADMIN \
    android.permission.REQUEST_INSTALL_PACKAGES \
    android.permission.SYSTEM_ALERT_WINDOW; do
    if grep -q "$perm" android/app/src/main/AndroidManifest.xml; then
      echo "ERROR: Forbidden permission $perm present!" && exit 1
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
  - Releasing a new version requires bumping `versionCode`/`versionName` in `android/app/build.gradle.kts`, `CFBundleShortVersionString`/`CFBundleVersion` in `macos/Resources/Info.plist`, pushing to `linkme linkme-main:main`, and tagging `vX.Y.Z`. CI/Release workflows will automatically assemble and publish the release.
