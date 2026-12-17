# Distribution & Installation Channels (`p2pecho`)

This guide covers all official installation, verification, auto-update, and self-hosting options for `p2pecho`.

> **ภาษาไทย:** คู่มือช่องทางการติดตั้ง การตรวจสอบลายเซ็น APK การอัปเดตอัตโนมัติ ความพร้อมสำหรับ IzzyOnDroid / F-Droid และการตั้งค่า `iroh-relay` ส่วนตัว

---

## 1. Direct Signed APK (GitHub Releases)

Download signed `arm64-v8a` release APKs directly from GitHub Releases (`incognitums/p2pecho`).

Always verify file integrity and the signing certificate before installing:

```bash
sha256sum -c SHA256SUMS.txt
apksigner verify --print-certs p2pecho-android-0.3.0-arm64-v8a-release.apk
```

Expected official release certificate fingerprint (`v0.2.0+`):
- **Subject DN:** `CN=p2pecho, O=Incognitums, L=Bangkok, C=TH`
- **SHA-256 (`apksigner`):** `4e403797f416466de8f893170f9fc0cf030ca8e093b888b8880ab3a93b65a0ae`

See [`docs/RELEASE_SIGNING.md`](RELEASE_SIGNING.md) for full signing, CI, and verification details.

---

## 2. Obtainium Auto-Updater

To receive update notifications directly from GitHub Releases on Android:

1. Install Obtainium (`ImranR98/Obtainium`).
2. Import [`docs/obtainium-p2pecho.json`](obtainium-p2pecho.json) **or** point Obtainium at `incognitums/p2pecho` on GitHub with APK filter regex:
   ```regex
   p2pecho-android-.*-arm64-v8a-release\.apk
   ```
3. You can also perform a manual, opt-in update check inside the app at **Settings → App & Updates → Check for Updates (GitHub)**. The app never queries GitHub automatically on startup or in the background.

---

## 3. IzzyOnDroid & F-Droid Readiness

The repository now includes the baseline metadata and licensing required for third-party open-source Android repositories:

- **Free & Open-Source License:** `GPL-3.0-or-later` (`LICENSE`).
- **Fastlane Android Metadata:** `fastlane/metadata/android/en-US/` and `fastlane/metadata/android/th/` (titles, short/full descriptions, changelogs for `versionCode` `3` and `4`, and `512x512` `icon.png` copied from `docs/logo.png`).
- **Zero Proprietary Trackers / Play Services:** No Google Play Services, Firebase, crash-reporting SDKs, or cloud push providers.
- **Source-Buildable Workflow:** Both Rust (`aarch64-linux-android` `release-android`) and Android Gradle builds are documented and run via GitHub Actions (`.github/workflows/ci-release.yml`).

> **Note:** Official GitHub Release APKs can be submitted to **IzzyOnDroid** (with verified developer signature or reproducible builds) and **F-Droid** in a dedicated submission step after the `v0.4.0` release bump.

---

## 4. Self-Hosted `iroh-relay`

For organizations, families, or privacy-conscious groups who prefer to keep connection metadata off public relays, deploy the Docker Compose kit in [`deploy/iroh-relay/README.md`](../deploy/iroh-relay/README.md).
