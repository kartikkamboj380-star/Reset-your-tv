# SECURITY.md — TV Reset Bridge Security Architecture & Threat Model

## 1. Core Security Principles

1. **Local-Network-Only Isolation:** The TV Companion server never exposes ports to the public internet, UPnP/NAT-PMP gateways, cloud relays, or cellular WAN interfaces.
2. **Zero Unauthenticated Management or Reset Endpoints:** Every diagnostic, storage, package-list, cache-cleaning, app-shortcut, and reset route requires an active authenticated session signed per request.
3. **Strict Android Privilege Honesty:** TV Reset Bridge never attempts root exploits, hidden binder bypasses, or SELinux circumvention. Programmatic factory reset is exposed **only** when the Android OS explicitly grants an authorized privilege (`DevicePolicyManager` Device Owner or OEM `signature|privileged` system permissions).
4. **Physical Presence & Confirmation Defense-in-Depth:** Pairing requires reading a short-lived 6-digit code displayed physically on the TV screen, and destructive operations trigger a mandatory on-TV confirmation screen (`ConfirmActionActivity`) whose D-pad focus defaults safely to **Cancel**.

---

## 2. Network Isolation (`LanSecurityValidator`)

* **Interface Filtering:** Cellular/tunnel interfaces (`rmnet*`, `ccmni*`, `pdp*`, `wwan*`, `tun*`, `ppp*`) are explicitly excluded during LAN address discovery.
* **Peer Address Validation:** Both `BridgeHttpServer` (at `SSLServerSocket.accept()` before reading any payload) and `BridgeHttpClient` (before `connect()`) enforce RFC 1918 (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), RFC 3927 (`169.254.0.0/16`), IPv6 link-local (`fe80::/10`), and IPv6 ULA (`fc00::/7`) private ranges. Public routable IPs, multicast, broadcast, and carrier-grade NAT (`100.64.0.0/10`) are rejected immediately.
* **Cleartext Traffic Disabled:** Both apps enforce `android:usesCleartextTraffic="false"` in `AndroidManifest.xml`.

---

## 3. Transport Encryption & MITM-Resistant Pairing (`SelfSignedTlsProvider` + `BridgeCrypto`)

Because local LAN IPs cannot obtain public CA-issued X.509 certificates, TV Reset Bridge combines **TLS 1.3 / TLS 1.2** with **certificate-bound mutual PBKDF2 authentication**:

1. **Ephemeral ECDSA P-256 TLS Identity:** On startup, the TV generates an EC `secp256r1` keypair and self-signed X.509v3 certificate (`SHA256withECDSA`), disabling SSLv3, TLS 1.0, TLS 1.1, and weak/anonymous cipher suites.
2. **Pairing Code Generation & Expiration:** A 6-digit code is generated from `java.security.SecureRandom` with a strict **5-minute (300 s) TTL**.
3. **Three-Strike Brute-Force Burn & Cooldown:** After **3 invalid pairing proofs**, the active 6-digit code is immediately destroyed, a new 6-digit code is rotated onto the TV screen, and the offending client IP is locked out for **15 seconds**.
4. **Certificate-Pinned Mutual Proof (`PBKDF2-HMAC-SHA256`):**
   * Phone sends `clientNonce` to `POST /api/v1/pair/challenge` over TLS and records the leaf X.509 certificate SHA-256 digest (`certFp`).
   * Both sides derive a 256-bit key using 20,000 iterations of RFC 8018 `PBKDF2-HMAC-SHA256`:
     `derivedKey = PBKDF2(pairingCode, "TVResetBridge-v1|" + challengeId + "|" + serverNonce + "|" + clientNonce + "|" + certFp)`
   * Phone proves knowledge of the 6-digit code via `clientProof = HMAC-SHA256(derivedKey, "CLIENT_PROOF|...")`.
   * TV verifies `clientProof` in constant time (`MessageDigest.isEqual`), rotates the used 6-digit code immediately so it cannot be reused, masks the 256-bit `sessionSecret` using `HMAC-SHA256(derivedKey, "SESSION_MASK|...")`, and returns `serverProof = HMAC-SHA256(derivedKey, "SERVER_PROOF|...")`.
   * Phone verifies `serverProof` (preventing rogue-TV spoofing), unmasks `sessionSecret`, and **pins `certFp` inside its `X509TrustManager`** for the remainder of the session. An active Wi-Fi MITM substituting its own TLS certificate causes `certFp` to differ, breaking `derivedKey` during pairing and failing TLS pinning thereafter.

---

## 4. Per-Request Authentication & Anti-Replay Protection (`PairingSessionManager`)

Every authenticated HTTP-over-TLS request carries five security headers:
* `X-Bridge-Session`: Active 128-bit `sessionId` (bound to the paired phone's LAN IP; expires after 30 minutes of inactivity or immediately when TV Companion closes).
* `X-Bridge-Timestamp`: Unix timestamp in milliseconds, calibrated with handshake `clockOffsetMs` and enforced within a **±60-second** window.
* `X-Bridge-Seq`: Strictly monotonically increasing sequence counter (`seq > lastAcceptedSeq`).
* `X-Bridge-Nonce`: 128-bit random hex nonce checked against a bounded 256-entry ring buffer.
* `X-Bridge-Signature`: Constant-time verified `HMAC-SHA256(sessionSecret, METHOD|PATH|TIMESTAMP|SEQ|NONCE|SHA256(BODY)|CERT_FP)`.

---

## 5. Multi-Layer Factory Reset Safeguards

Even when `ResetCapabilityInspector` confirms an authorized reset privilege (e.g., provisioned `DevicePolicyManager` Device Owner):
1. Phone must call `POST /api/v1/reset/prepare` to obtain a **single-use 60-second confirmation token** bound to the active `sessionId` and verified `ResetMethodType`.
2. User on Phone must explicitly type `RESET` in uppercase into the confirmation dialog.
3. TV re-verifies OS privileges in real time, consumes the single-use token, and launches **`ConfirmActionActivity` on the physical TV screen** (with D-pad default focus on **Cancel** and a 30-second auto-abort timer) before invoking `DevicePolicyManager.wipeData` / `wipeDevice` or `ACTION_FACTORY_RESET`.

---

## 6. Key Management Notice

The repository includes an evaluation keystore (`keystore/tv-reset-bridge-dist.p12`) solely so local Android Studio and evaluation builds produce signed, installable APKs without manual setup. **Do not use the bundled evaluation key for commercial OEM firmware or enterprise MDM deployments.** Generate a dedicated private keystore stored outside version control and inject it via `TV_BRIDGE_KEYSTORE_*` environment variables or GitHub Actions Secrets as documented in [`BUILD.md`](BUILD.md).
