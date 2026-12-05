# BUILD.md — Building, Testing & Verifying TV Reset Bridge

## 1. Toolchain Requirements

* **JDK:** OpenJDK 17 or OpenJDK 21 LTS
* **Android SDK:** `compileSdk = 34` (Android 14), `minSdk = 24` (Android 7.0 Nougat), `targetSdk = 34`
* **Kotlin:** `1.9.25`
* **Gradle:** `8.10.2` (wrapper included in `gradle/wrapper/`)
* **Android Gradle Plugin (AGP):** `8.7.2`

---

## 2. Building with Android Studio or Gradle CLI

### Open in Android Studio
1. Launch **Android Studio Ladybug (2024.2.1)** or newer.
2. Select **Open** and choose the repository root directory (`Reset-your-tv`).
3. Allow Gradle sync to finish. Select either `tv-app` (for Android TV / Dexan DX32S1) or `phone-app` (for Android phone) in the Run Configuration dropdown.

### Build Signed Release APKs from Command Line
```bash
# Run unit & protocol security tests across :shared-core, :tv-app, and :phone-app
./gradlew test

# Build R8-minified, resource-shrunk, signed release APKs
./gradlew :tv-app:assembleRelease :phone-app:assembleRelease
```

Gradle outputs:
* `tv-app/build/outputs/apk/release/tv-app-release.apk`
* `phone-app/build/outputs/apk/release/phone-app-release.apk`

---

## 3. Standalone SDK CLI Build & Test Scripts

For reproducible builds in minimal CI/container environments, `scripts/run-tests.sh` and `scripts/build-release.sh` run the automated test suite and produce aligned, v2/v3-signed release APKs directly in `releases/`:

```bash
# Run all 15 JUnit 4 unit, TLS end-to-end handshake, replay, and layout tests
./scripts/run-tests.sh

# Full release pipeline: tests -> AAPT2 -> kotlinc -> R8 -> zipalign -> apksigner -> SHA256
./scripts/build-release.sh
```

Generated artifacts in `releases/`:
* `releases/tv-reset-bridge-tv-release.apk` (**91,305 bytes / 89.17 KB**)
* `releases/tv-reset-bridge-phone-release.apk` (**70,786 bytes / 69.13 KB**)
* `releases/SHA256SUMS.txt`
* `releases/build-release.log`

---

## 4. Custom Release Signing Configuration

By default, local builds fall back to the evaluation PKCS#12 keystore at `keystore/tv-reset-bridge-dist.p12` so release builds work immediately out of the box.

For production deployments, supply your own private signing credentials via environment variables (never commit production keys to Git):

```bash
export TV_BRIDGE_KEYSTORE_PATH="/secure/path/production-release.p12"
export TV_BRIDGE_KEYSTORE_PASSWORD="<keystore-password>"
export TV_BRIDGE_KEY_ALIAS="<key-alias>"
export TV_BRIDGE_KEY_PASSWORD="<key-password>"

./gradlew :tv-app:assembleRelease :phone-app:assembleRelease
```

In GitHub Actions (`.github/workflows/android-build.yml`), configure repository secrets:
* `SIGNING_KEYSTORE_BASE64` (`base64 -w0 production-release.p12`)
* `SIGNING_KEYSTORE_PASSWORD`
* `SIGNING_KEY_ALIAS`
* `SIGNING_KEY_PASSWORD`

---

## 5. Verifying Alignment, Signatures & Size Budgets

```bash
# Verify 4-byte alignment (required for uncompressed resources.arsc mmap)
zipalign -c -v 4 releases/tv-reset-bridge-tv-release.apk
zipalign -c -v 4 releases/tv-reset-bridge-phone-release.apk

# Verify cryptographic APK Signature Scheme v2 & v3 certificates
apksigner verify --verbose --print-certs releases/tv-reset-bridge-tv-release.apk
apksigner verify --verbose --print-certs releases/tv-reset-bridge-phone-release.apk

# Verify SHA-256 digests
(cd releases && sha256sum -c SHA256SUMS.txt)
```
