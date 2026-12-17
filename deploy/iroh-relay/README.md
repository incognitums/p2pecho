# Self-Hosted `iroh-relay` Docker Kit (for `p2pecho`)

Deploy your own private [`iroh-relay`](https://github.com/n0-computer/iroh) (`v1.7.0`, matching `p2pecho`'s `Cargo.lock`) using Docker Compose with automatic Let's Encrypt HTTPS/TLS certificates.

> **ภาษาไทย:** ชุดติดตั้ง `iroh-relay` ส่วนตัวด้วย Docker Compose (Iroh `v1.7.0`) พร้อมใบรับรอง Let's Encrypt อัตโนมัติ สำหรับย้ายการจับคู่และทราฟฟิกสำรองออกจาก public relay มาควบคุมบนเซิร์ฟเวอร์ของคุณเอง

---

## 1. Prerequisites / ข้อกำหนดเบื้องต้น

- A Linux VPS or server with Docker Engine and Docker Compose v2 installed.
- A domain or subdomain (e.g., `relay.example.org`) with DNS **`A`** (and optionally **`AAAA`**) records pointing to your server's public IP address.
- Firewall / Security Group rules allowing inbound traffic on:
  - **TCP `80`** — HTTP / Let's Encrypt ACME HTTP-01 challenge
  - **TCP `443`** — HTTPS relay traffic
  - **UDP `7842`** — QUIC address discovery / relay traffic
  - *(Metrics port `9090` is bound strictly to `localhost` (`127.0.0.1:9090`) and should **not** be opened to the public Internet.)*

---

## 2. Configure & Start (Production) / การตั้งค่าและเริ่มต้นใช้งาน

1. Copy the example config (and optional `.env`):
   ```bash
   cd deploy/iroh-relay
   cp config.toml.example config.toml
   cp .env.example .env
   ```
2. Edit `config.toml` and replace the placeholder values inside `[tls]`:
   - `hostname = "relay.example.org"` → your real relay domain
   - `contact = "admin@example.org"` → your email for Let's Encrypt expiry/security notices
   - Optional: change `access = "everyone"` to `access = "allowlist"` if restricting to a private group (see comments in `config.toml.example`).
3. Start the relay in the background:
   ```bash
   docker compose up -d
   ```
4. Check logs and verify the relay is healthy:
   ```bash
   docker compose ps
   docker compose logs -f iroh-relay
   ```
   You can also query the local-only Prometheus metrics endpoint on port `9090` from the server itself.

### Local / LAN HTTP Test Only

For quick offline/LAN testing **without** TLS certificates:
```bash
docker compose -f docker-compose.dev.yml up -d
```
> **Warning:** `docker-compose.dev.yml` runs plain HTTP on port `3340` (`--dev`). **Never** expose port `3340` directly to the public Internet.

---

## 3. Configure `p2pecho` Android Client / วิธีตั้งค่าในแอป `p2pecho`

1. Open `p2pecho` on your Android device.
2. Go to **Settings → 🔧 Advanced & Diagnostics → Custom iroh-relay URL**.
3. Enter your relay URL (e.g., `https://relay.example.org`) and save.
4. **Per-Profile Isolation:** The custom relay URL is stored **only for the currently active profile** — each Virtual Crypto SIM profile can use its own independent relay configuration.
5. **Important for Peers:** Ask friends or team members you want to connect with through your private relay to enter the exact same URL in their app.

---

## 4. Security & Honest Non-Claims / ความปลอดภัยและข้อจำกัดที่ควรรู้

- **End-to-End Encrypted Content:** `p2pecho` encrypts all voice, chat, and file payloads end-to-end (**`X25519 + ML-KEM-768 + PSK`**, **`Ed25519 + ML-DSA-65`**, and **`AES-256-GCM`**) **before** sending anything over `iroh`. Your relay **cannot read messages, decrypt files, or listen to voice calls**.
- **Metadata Visibility:** A relay server **can** observe connection metadata: source/destination IP addresses, `EndpointId`, packet sizes, and timing. Self-hosting moves this metadata from public relays onto infrastructure you control.
- **No Secret Files in Git:** `.gitignore` blocks `config.toml`, `.env`, `*.pem`, `*.key`, `*.crt`, and `certs/` so real domains, emails, and TLS keys stay off your repository.
