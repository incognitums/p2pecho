# Privacy Policy for p2pecho

**Last updated:** December 18, 2026  
**Developer:** incognitums  
**Contact / Repository:** https://github.com/incognitums/p2pecho

---

## English

### 1. Overview
**p2pecho** is an open-source (`GPL-3.0-or-later`), peer-to-peer voice calling and messaging app designed to minimize data collection. We do not operate central user-account servers, do not require a phone number or email address, and do not include advertising, tracking, or third-party analytics SDKs.

### 2. Information We Do Not Collect
- No accounts, phone numbers, email addresses, or contact uploads.
- No telemetry, behavioral analytics, advertising identifiers, or crash-reporting SDKs.
- No cloud storage of messages, voice calls, attachments, or contacts operated by the developer.

### 3. Local Data Stored on Your Device
All user data is stored locally inside the app's private storage directory on your device:
- Cryptographic identity (`identity.enc`) and contact/chat records encrypted at rest with **AES-256-GCM**.
- Optional App Lock PIN/biometric preferences (biometric checks are handled locally by Android's `BiometricPrompt` API; biometric data is never accessed or transmitted).
- Optional user-initiated encrypted backups (`.p2pecho-backup`), created and stored only where you choose to export them.
- Android system backup (`android:allowBackup="false"`) is disabled so app data is not automatically uploaded to Google Drive.

### 4. Peer-to-Peer Transport & Relay Metadata
p2pecho connects peers using `iroh` with end-to-end encryption (**X25519 + ML-KEM-768 + PSK**, **Ed25519 + ML-DSA-65**, and **AES-256-GCM**):
- **Content:** Messages, voice audio, and file attachments are encrypted end-to-end on your device before transmission. Relays cannot read, modify, or decrypt your content.
- **Metadata:** When peers connect over the internet (including through default or custom `iroh-relay` servers), network infrastructure and relays can transiently observe connection metadata such as IP addresses, cryptographic `EndpointId`, packet sizes, and timing. Users may configure a self-hosted relay in Settings.

### 5. Distribution Channel Differences
- **Google Play Build (`play`):** Does **not** contain a self-updater or GitHub API client. All app updates are delivered exclusively through Google Play.
- **GitHub FOSS APK Build (`foss`):** Includes an optional GitHub Releases update checker that is **OFF by default**. It only connects to GitHub when you explicitly tap "Check for Updates" or opt in to daily checks.

### 6. Permissions Used
- **Camera (`CAMERA`):** Used only when you scan a friend's QR code.
- **Microphone (`RECORD_AUDIO` / `FOREGROUND_SERVICE_MICROPHONE`):** Used only during active voice calls or voice-note recording.
- **Notifications (`POST_NOTIFICATIONS`) & Full-Screen Call Intent (`USE_FULL_SCREEN_INTENT`):** Used to alert you about incoming calls and messages, including on the lock screen.
- **Foreground Service (`FOREGROUND_SERVICE_REMOTE_MESSAGING`):** Keeps the peer-to-peer listener reachable for incoming calls/messages without using centralized push servers (FCM).
- **Boot Completed (`RECEIVE_BOOT_COMPLETED`):** Restores optional standby listening after device restart if you enabled standby mode.
- **Network (`INTERNET` / `ACCESS_NETWORK_STATE`):** Required for peer-to-peer communication.

### 7. Data Deletion
You control all data on your device. You can delete individual messages, clear chat history, delete profiles inside Settings, or uninstall the app to permanently remove all local data. Because we do not operate central account servers, there is no remote account to delete.

### 8. Changes to This Policy
Updates to this policy will be published in the project repository at `docs/PRIVACY_POLICY.md` with an updated revision date.

---

## ภาษาไทย

### 1. ภาพรวม
**p2pecho** เป็นแอปพลิเคชันโทรด้วยเสียงและแชทแบบ Peer-to-Peer โอเพนซอร์ส (`GPL-3.0-or-later`) ที่ออกแบบให้เก็บข้อมูลให้น้อยที่สุด ผู้พัฒนาไม่มีเซิร์ฟเวอร์บัญชีกลาง ไม่ต้องใช้เบอร์โทรศัพท์หรืออีเมล และไม่มีโฆษณา ระบบติดตาม หรือ SDK วิเคราะห์พฤติกรรมใดๆ

### 2. ข้อมูลที่เราไม่เก็บ
- ไม่เก็บข้อมูลบัญชีผู้ใช้ เบอร์โทรศัพท์ อีเมล หรือรายชื่อผู้ติดต่อบนเซิร์ฟเวอร์
- ไม่มี Telemetry, Analytics, Advertising ID หรือ Crash Reporting SDK
- ไม่มีการเก็บข้อความ เสียงสนทนา ไฟล์แนบ หรือรายชื่อบนคลาวด์ของผู้พัฒนา

### 3. ข้อมูลที่เก็บไว้ในเครื่องของคุณเท่านั้น
ข้อมูลทั้งหมดถูกจัดเก็บไว้ภายในพื้นที่ส่วนตัวของแอปบนอุปกรณ์ของคุณ:
- ข้อมูลประจำตัวเชิงคริปโต (`identity.enc`) และประวัติรายชื่อ/แชทซึ่งเข้ารหัสขณะพักข้อมูลด้วย **AES-256-GCM**
- การตั้งค่าล็อกแอป (PIN / ชีวมิติ ซึ่ง Android `BiometricPrompt` จัดการในเครื่องโดยตรง แอปไม่สามารถเข้าถึงข้อมูลลายนิ้วมือหรือใบหน้าได้)
- ไฟล์สำรองข้อมูลแบบเข้ารหัส (`.p2pecho-backup`) ซึ่งสร้างและบันทึกเฉพาะเมื่อคุณสั่งสำรองข้อมูลด้วยตนเอง
- ปิดการสำรองข้อมูลอัตโนมัติของระบบ (`android:allowBackup="false"`) เพื่อไม่ให้ข้อมูลถูกอัปโหลดขึ้น Google Drive โดยอัตโนมัติ

### 4. การส่งข้อมูลแบบ Peer-to-Peer และ Metadata ของ Relay
p2pecho เชื่อมต่อระหว่างอุปกรณ์ผ่าน `iroh` โดยเข้ารหัสแบบ End-to-End (**X25519 + ML-KEM-768 + PSK**, **Ed25519 + ML-DSA-65**, และ **AES-256-GCM**):
- **เนื้อหา:** ข้อความ เสียงสนทนา และไฟล์แนบถูกเข้ารหัสตั้งแต่ต้นทาง Relay ไม่สามารถอ่านหรือแก้ไขเนื้อหาได้
- **Metadata:** เมื่อเชื่อมต่อผ่านอินเทอร์เน็ตหรือ `iroh-relay` (ทั้งค่าเริ่มต้นหรือ Relay ที่คุณตั้งเอง) โครงสร้างพื้นฐานเครือข่ายและ Relay อาจมองเห็นข้อมูลเชิงเทคนิคชั่วคราว เช่น IP Address, `EndpointId`, ขนาดแพ็กเก็ต และเวลาในการเชื่อมต่อ

### 5. ความแตกต่างตามช่องทางติดตั้ง
- **เวอร์ชัน Google Play (`play`):** **ไม่มี** ระบบอัปเดตตัวเองและไม่เชื่อมต่อ GitHub API โดยจะรับอัปเดตผ่าน Google Play Store เท่านั้น
- **เวอร์ชัน GitHub FOSS APK (`foss`):** มีตัวตรวจสอบอัปเดตจาก GitHub Releases ซึ่ง **ปิดไว้เป็นค่าเริ่มต้น** จะเชื่อมต่อ GitHub เฉพาะเมื่อคุณกดตรวจสอบเองหรือเปิดสวิตช์รับการตรวจสอบรายวัน

### 6. สิทธิ์ (Permissions) ที่ใช้งาน
- **กล้อง (`CAMERA`):** ใช้สำหรับสแกน QR Code เพิ่มเพื่อนเท่านั้น
- **ไมโครโฟน (`RECORD_AUDIO` / `FOREGROUND_SERVICE_MICROPHONE`):** ใช้ระหว่างการสนทนาเสียงหรือบันทึกข้อความเสียงเท่านั้น
- **การแจ้งเตือน (`POST_NOTIFICATIONS`) และสายเรียกเข้าเต็มหน้าจอ (`USE_FULL_SCREEN_INTENT`):** ใช้แจ้งเตือนสายเข้าและข้อความ รวมถึงแสดงหน้าจอรับสายขณะจอล็อก
- **Foreground Service (`FOREGROUND_SERVICE_REMOTE_MESSAGING`):** ใช้คงการเชื่อมต่อรอรับสายและข้อความ P2P โดยไม่พึ่งเซิร์ฟเวอร์ Push กลาง (FCM)
- **เริ่มต้นเมื่อเปิดเครื่อง (`RECEIVE_BOOT_COMPLETED`):** ใช้เปิดโหมดรอรับสายอัตโนมัติหลังรีสตาร์ตเครื่อง (เฉพาะเมื่อคุณเปิดใช้งาน)
- **เครือข่าย (`INTERNET` / `ACCESS_NETWORK_STATE`):** จำเป็นสำหรับการสื่อสารแบบ P2P

### 7. การลบข้อมูล
คุณสามารถลบข้อความ ล้างประวัติแชท ลบโปรไฟล์ภายในหน้าการตั้งค่า หรือถอนการติดตั้งแอปเพื่อลบข้อมูลทั้งหมดออกจากเครื่องได้ทันที เนื่องจากไม่มีเซิร์ฟเวอร์บัญชีกลาง จึงไม่มีบัญชีค้างอยู่บนเซิร์ฟเวอร์ของผู้พัฒนา

### 8. การปรับปรุงนโยบาย
หากมีการแก้ไขนโยบายความเป็นส่วนตัว จะเผยแพร่ฉบับปรับปรุงไว้ที่ `docs/PRIVACY_POLICY.md` ในคลังโค้ดของโครงการพร้อมระบุวันที่อัปเดตล่าสุด
