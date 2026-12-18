# คู่มือการส่ง p2pecho ขึ้น Google Play Console (Personal Account)

คู่มือนี้จัดทำขึ้นสำหรับการนำ **p2pecho** (flavor `play`, ไฟล์ `.aab`) ขึ้นเผยแพร่บน **Google Play Console** สำหรับ **บัญชีนักพัฒนาบุคคล (Personal Account)** ควบคู่กับการแจกจ่าย GitHub APK (flavor `foss`)

---

## 1. Key Architecture & Play App Signing

แนะนำให้เปิดใช้งาน **Play App Signing** โดยให้ Google Play เป็นผู้ถือ App Signing Key ใหม่ และสร้าง **Upload Key** แยกต่างหากจากกุญแจ Release ของ GitHub APK (`p2pecho-release.jks`) เพื่อความปลอดภัยและลดความเสี่ยงหากกุญแจหลุด:

1. สร้าง Upload Keystore ไว้นอก repository (เช่น `D:\tunnel\secrets\p2pecho-play-upload.jks`):
   ```powershell
   keytool -genkeypair -v `
     -keystore D:\tunnel\secrets\p2pecho-play-upload.jks `
     -alias p2pecho-play-upload `
     -keyalg RSA -keysize 4096 -validity 10000
   ```
2. แปลงเป็น Base64 (ห้าม commit ไฟล์ `.jks` หรือ paste ลงรายงาน):
   ```powershell
   [Convert]::ToBase64String([IO.File]::ReadAllBytes("D:\tunnel\secrets\p2pecho-play-upload.jks")) | Set-Clipboard
   ```
3. ตั้งค่า **GitHub Actions Secrets** 4 ตัวสำหรับ workflow `.github/workflows/ci-release.yml`:
   - `ANDROID_PLAY_UPLOAD_KEYSTORE_BASE64`
   - `ANDROID_PLAY_UPLOAD_KEYSTORE_PASSWORD`
   - `ANDROID_PLAY_UPLOAD_KEY_ALIAS`
   - `ANDROID_PLAY_UPLOAD_KEY_PASSWORD`
4. **การย้ายข้อมูลระหว่าง GitHub APK (`foss`) ↔ Google Play (`play`):**
   - เนื่องจากลายเซ็นแอปทั้งสองช่องทางต่างกัน Android จะไม่อนุญาตให้ติดตั้งทับกันโดยตรง
   - ผู้ใช้สามารถเปิดแอปเดิม -> สร้างไฟล์สำรองข้อมูลแบบเข้ารหัส (`.p2pecho-backup`) -> ถอนการติดตั้งเวอร์ชันเดิม -> ติดตั้งเวอร์ชันใหม่ -> นำเข้า `.p2pecho-backup` เพื่อย้ายข้อมูลทั้งหมดได้อย่างปลอดภัย

---

## 2. Closed Testing (กฎบังคับบัญชี Personal)

บัญชีบุคคลที่สร้างใหม่ต้องผ่านข้อกำหนด Closed Testing ก่อนเปิด Production:
1. สร้าง Track **Closed testing** และอัปโหลด `p2pecho-android-<version>-play-release.aab`
2. เพิ่มผู้ทดสอบอย่างน้อย **12 คน** (อีเมลบัญชี Google) และส่งลิงก์ Opt-in ให้กดเข้าร่วม
3. ผู้ทดสอบต้อง **ติดตั้งแอปและคงไว้บนอุปกรณ์อย่างน้อย 14 วันติดต่อกัน**
4. ตรวจสอบ **Android Vitals** (Crash rate, ANR rate) และเก็บ feedback เพื่อกรอกในแบบสอบถามขอ Production Access

---

## 3. App Access, Content Rating, Ads & Target Audience

- **App Access:** เลือก *"All functionality is available without special access"* (ไม่มี login/account/paywall)
- **Ads:** เลือก *"No, my app does not contain ads"*
- **Content Rating (IARC):** ระบุตามจริงว่ามี **User-to-User Interaction** (การแชท/โทรแบบ P2P) และไม่มีความรุนแรง/เนื้อหาสำหรับผู้ใหญ่
- **News App / COVID-19 / Financial / Health:** เลือก *"No"* ทั้งหมด
- **Target Audience:** แนะนำ `18+` (หรือ `16+` / `13+` หากผ่านข้อกำหนด Families Policy; ห้ามรวมเด็กต่ำกว่า 13 ปีโดยไม่จำเป็น)

---

## 4. Data Safety Form (คำตอบรายข้อ)

อ้างอิงตาม `docs/PRIVACY_POLICY.md`:
- **Does your app collect or share any of the required user data types?** → **No**
  - คำอธิบาย: แอปไม่มีเซิร์ฟเวอร์เก็บข้อมูลผู้ใช้ ข้อความ/เสียง/ไฟล์แนบถูกเข้ารหัสแบบ End-to-End และส่งแบบ Peer-to-Peer ระหว่างอุปกรณ์ของผู้ใช้โดยตรง (metadata ระดับเครือข่ายที่ relay เห็นเป็นการส่งผ่านชั่วคราวและไม่ได้เก็บหรือแชร์โดยผู้พัฒนา)
- **Privacy Policy URL:**
  - `https://github.com/incognitums/p2pecho/blob/main/docs/PRIVACY_POLICY.md`

---

## 5. Sensitive Permissions & Foreground Service Declarations

คัดลอกข้อความภาษาอังกฤษด้านล่างไปกรอกในหน้า **App content -> Sensitive app permissions / Foreground service permissions** พร้อมแนบวิดีโอสาธิตความยาว ~20–30 วินาที:

### `FOREGROUND_SERVICE_REMOTE_MESSAGING`
> **Justification (Copy/Paste):**  
> p2pecho is a peer-to-peer encrypted voice calling and messaging app that does not rely on centralized push notification servers (such as FCM). Users may opt in to standby mode, which uses a `remoteMessaging` foreground service to maintain peer reachability and deliver incoming calls and messages reliably while the app is in the background. Users can stop standby mode at any time from the notification or in-app settings.

*แนวทางอัดคลิปสาธิต:* เปิดแอป -> เปิดโหมดรอรับสาย (Standby) -> กดออกหน้า Home -> แสดงแถบแจ้งเตือน Standby -> ส่งข้อความหรือโทรเข้าจากอีกเครื่องให้แจ้งเตือนเด้ง

### `FOREGROUND_SERVICE_MICROPHONE`
> **Justification (Copy/Paste):**  
> Used exclusively during active, user-initiated end-to-end encrypted voice calls (and stopped immediately when the call ends) so audio capture continues reliably when the screen turns off or the user switches apps.

*แนวทางอัดคลิปสาธิต:* เริ่มโทร/รับสาย -> สลับไปหน้า Home ระหว่างสนทนา -> แสดงแจ้งเตือน Active Call -> กดวางสายและแสดงว่าแจ้งเตือนหายไป

### `USE_FULL_SCREEN_INTENT`
> **Justification (Copy/Paste):**  
> p2pecho's core functionality includes real-time peer-to-peer voice calling. When an incoming call arrives while the device is locked, a full-screen incoming call alert is shown so the user can immediately answer or decline the call.

---

## 6. Encryption / EAR Export Compliance

- **p2pecho** เป็นซอฟต์แวร์โอเพนซอร์สภายใต้สัญญาอนุญาต **`GPL-3.0-or-later`** และเผยแพร่ source code ต่อสาธารณะที่ `https://github.com/incognitums/p2pecho`
- การใช้การเข้ารหัส (`X25519`, `ML-KEM-768`, `Ed25519`, `ML-DSA-65`, `AES-256-GCM`) จึงเข้าข่ายหมวด **Publicly Available Encryption / TSU (Technology and Software Unrestricted)** ตามแนวทาง Export Compliance ของสหรัฐฯ (ควรตรวจสอบข้อกำหนดเพิ่มเติมหากมีการเปลี่ยนแปลงรูปแบบสัญญาอนุญาตหรือการแจกจ่ายในอนาคต)

---

## 7. Store Listing Visual Checklist

เตรียมไฟล์ภาพสำหรับอัปโหลดใน Play Console:
- **App icon:** `512 × 512 px` (PNG 32-bit, ไม่เกิน 1 MB)
- **Feature graphic:** `1024 × 500 px` (PNG หรือ JPEG)
- **Phone screenshots:** อย่างน้อย **2 รูป** (แนะนำ 4–6 รูป สัดส่วน 9:16 หรือ 16:9)
- **คำอธิบายแอป EN/TH:** สามารถนำข้อความจาก `fastlane/metadata/android/` มาใช้งานต่อได้ทันที
