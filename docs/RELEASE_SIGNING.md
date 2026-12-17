# Android Release Signing & Verification Guide (`p2pecho`)

`p2pecho` never signs release APKs with the Android debug keystore. When release signing credentials are omitted, `:app:assembleRelease` produces an unsigned APK (`app-release-unsigned.apk`). When credentials are supplied via environment variables or `android/keystore.properties`, Gradle produces a signed release APK (`app-release.apk`).

---

## 1. Generate a Release Keystore (Outside Git)

Run `scripts/gen-release-keystore.ps1` from PowerShell to generate a 4096-bit RSA PKCS12 keystore outside the repository (default: `D:\tunnel\secrets\p2pecho-release.jks`):

```powershell
pwsh -File D:\tunnel\p2pecho\scripts\gen-release-keystore.ps1
```

Optional flags:
- `-OutPath "D:\tunnel\secrets\p2pecho-release.jks"` — Target keystore path (never inside `D:\tunnel\p2pecho`).
- `-Alias "p2pecho"` — Signing key alias.
- `-DName "CN=p2pecho, O=Incognitums, L=Bangkok, C=TH"` — Certificate distinguished name.
- `-ValidityDays 10000` — Certificate validity in days.
- `-Force` — Overwrite an existing keystore file.

The script prints the **SHA-256 certificate fingerprint** (publish this in release notes so users can pin/verify updates) and shows how to copy the Base64-encoded keystore to the clipboard without printing secrets.

---

## 2. Local Release Build Configuration

### Option A: Environment Variables (Recommended)

```powershell
$env:P2PECHO_KEYSTORE_PATH = "D:\tunnel\secrets\p2pecho-release.jks"
$env:P2PECHO_KEYSTORE_PASSWORD = "<your-keystore-password>"
$env:P2PECHO_KEY_ALIAS = "p2pecho"
$env:P2PECHO_KEY_PASSWORD = "<your-key-password>"

Set-Location D:\tunnel\p2pecho\android
gradle --no-daemon --console=plain :app:assembleRelease
```

### Option B: `android/keystore.properties` (Git-Ignored)

Create `D:\tunnel\p2pecho\android\keystore.properties` (ignored by `.gitignore` — **never commit this file**):

```properties
storeFile=D:/tunnel/secrets/p2pecho-release.jks
storePassword=<your-keystore-password>
keyAlias=p2pecho
keyPassword=<your-key-password>
```

> `storeFile` accepts either an absolute path or a path relative to `android/`.

---

## 3. GitHub Actions CI & Release Secrets

Configure these 4 repository secrets in **Settings → Secrets and variables → Actions** for `.github/workflows/ci-release.yml`:

| Secret Name | Description |
| :--- | :--- |
| `ANDROID_KEYSTORE_BASE64` | Base64-encoded contents of `p2pecho-release.jks` (`[Convert]::ToBase64String([IO.File]::ReadAllBytes('D:\tunnel\secrets\p2pecho-release.jks'))`) |
| `ANDROID_KEYSTORE_PASSWORD` | Password protecting the PKCS12 keystore |
| `ANDROID_KEY_ALIAS` | Key alias inside the keystore (e.g., `p2pecho`) |
| `ANDROID_KEY_PASSWORD` | Password protecting the private key entry |

- On `push` / `pull_request` to `main` without secrets (e.g., forks), CI still compiles `:app:assembleRelease` in unsigned mode so R8 shrinking/obfuscation rules are verified on every change.
- On tag pushes matching `v*`, CI builds the signed release APK, generates `SHA256SUMS.txt`, deletes the temporary keystore (`if: always()`), and attaches the artifacts to a GitHub Release.

---

## 4. End-User APK Verification

Users downloading `p2pecho` from GitHub Releases can verify both file integrity and the signing certificate before installation:

1. **Verify SHA-256 checksum:**
   ```bash
   sha256sum -c SHA256SUMS.txt
   ```
2. **Verify APK signature and certificate SHA-256 digest:**
   ```bash
   apksigner verify --print-certs p2pecho-android-0.5.0-arm64-v8a-release.apk
   ```
   Confirm that the printed signer details match the official `p2pecho` release signing certificate (`v0.2.0+`):
   - **Subject DN:** `CN=p2pecho, O=Incognitums, L=Bangkok, C=TH`
   - **SHA-256 (`apksigner`):** `4e403797f416466de8f893170f9fc0cf030ca8e093b888b8880ab3a93b65a0ae`
   - **SHA-256 (`keytool`):** `4E:40:37:97:F4:16:46:6D:E8:F8:93:17:0F:9F:C0:CF:03:0C:A8:E0:93:B8:88:B8:88:0A:B3:A9:3B:65:A0:AE`
