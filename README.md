# TV Reset Bridge

**Lightweight Android TV Companion + Phone Controller System**

TV Reset Bridge is a native two-application Kotlin/Android system engineered for ultra-constrained Android TVs — specifically targeting the **Dexan DX32S1** (**Android 11**, **512 MB RAM**, **4 GB eMMC internal storage**, firmware `20240605_234635`) while maintaining full compatibility with Android 7.0 (API 24) through Android 15.

---

## Actual Measured Release Deliverables

| Deliverable | Package ID | Actual Release Size | Target Budget | SHA-256 Checksum |
| :--- | :--- | :--- | :--- | :--- |
| **TV Companion App** (`releases/tv-reset-bridge-tv-release.apk`) | `com.tvresetbridge.tv` | **91,305 bytes (89.17 KB / 0.087 MB)** | ≤ 5.00 MB | `71464611aa37eb6b300878b4f6aa836641ac6b1ef5dbafeb7568065f099ec8bc` |
| **Phone Controller App** (`releases/tv-reset-bridge-phone-release.apk`) | `com.tvresetbridge.phone` | **70,786 bytes (69.13 KB / 0.068 MB)** | ≤ 10.00 MB | `b888c99e2844369daee7630223c5065bd86030eb68f69c66d07d4772b76fbe91` |

* Checksums file: [`releases/SHA256SUMS.txt`](releases/SHA256SUMS.txt)
* Full build & verification log: [`releases/build-release.log`](releases/build-release.log)
* **Direct One-Click APK Downloads (`main`):**
  * [Download TV Companion APK (`tv-reset-bridge-tv-release.apk`)](https://github.com/kartikkamboj380-star/Reset-your-tv/raw/refs/heads/main/releases/tv-reset-bridge-tv-release.apk)
  * [Download Phone Controller APK (`tv-reset-bridge-phone-release.apk`)](https://github.com/kartikkamboj380-star/Reset-your-tv/raw/refs/heads/main/releases/tv-reset-bridge-phone-release.apk)
* Both release APKs are R8-minified, resource-shrunk, 4-byte `zipalign`-aligned (`resources.arsc` stored uncompressed for direct OS `mmap` on 512 MB RAM devices), and cryptographically signed (APK Signature Scheme v2 + v3).

---

## Important Security & Factory Reset Honesty Statement

**A standard user-installed Android application cannot perform a privileged factory reset.** Android enforces strict kernel/SELinux and framework privilege checks around wiping `/data`.

TV Reset Bridge **never** fakes a reset and **never** attempts to bypass Android security restrictions. At runtime, `ResetCapabilityInspector` inspects five real Android reset mechanisms:

| Investigated Mechanism | Required Android Privilege | Standard Sideloaded APK | Authorized Provisioning / OEM Build |
| :--- | :--- | :--- | :--- |
| **1. `DevicePolicyManager` (`wipeData` / `wipeDevice`)** | Provisioned **Device Owner** (`dpm set-device-owner`) | Not Supported | **Supported & Authorized** |
| **2. Legacy `DeviceAdminReceiver` Wipe Policy** | Active Device Admin on pre-Android 10 (`SDK < 29`) | Blocked by OS on Android 10/11+ | Supported only on legacy API 24–28 |
| **3. `ACTION_FACTORY_RESET` System Broadcast** | `android.permission.MASTER_CLEAR` (`signature\|privileged`) | Not Supported | **Supported** (OEM `/system/priv-app`) |
| **4. `RecoverySystem.rebootWipeUserData`** | `android.permission.RECOVERY` + `REBOOT` (`signature\|privileged`) | Not Supported | **Supported** (OEM platform key) |
| **5. Manufacturer / TV SoC Reset Service** | OEM vendor permission (Dexan / MStar / Amlogic / Realtek / Allwinner) | Not Supported unless permitted | **Supported** only if caller holds vendor permission |

When no authorized mechanism is active:
1. Both TV and Phone clearly display **`Factory Reset Not Supported`** and explain the exact missing permissions.
2. The **Master Factory Reset** button on the Phone Controller (`btnMasterReset`) and TV Companion (`btnAuthorizedReset`) is **completely hidden (`View.GONE`)**.
3. Diagnostics, live storage/RAM monitoring, cache cleaning, background RAM reclamation, installed app inspection, app management shortcuts, and opening TV System Settings for manual user navigation continue working normally.

---

## Project Architecture

```text
Reset-your-tv/
├── shared-core/        # Shared zero-dependency Kotlin protocol, TLS X.509v3 ECDSA generator,
│                       # PBKDF2-HMAC-SHA256 mutual pairing, replay defense, LAN IP validator, JSON codec
├── tv-app/             # TV Companion App (10-foot dark UI, D-pad navigation, NSD publisher,
│                       # hardware/storage/RAM/package inspector, ResetCapabilityInspector, confirmation UI)
├── phone-app/          # Phone Controller App (premium dark UI, NSD Wi-Fi scanner, TLS-pinned client,
│                       # storage/RAM dashboards, app shortcuts, diagnostics export, gated reset controls)
├── scripts/
│   ├── run-tests.sh    # Compiles & runs automated JUnit 4 protocol, security & layout test suites
│   └── build-release.sh# Full release APK build, R8 shrink, zipalign, apksigner sign/verify & SHA256
├── releases/           # Signed release APKs, SHA256SUMS.txt, and build-release.log
├── .github/workflows/  # GitHub Actions CI pipeline (tests + signed APKs + size gates)
├── BUILD.md            # Build & verification guide
└── SECURITY.md         # Threat model, protocol cryptography & privilege boundaries
```

---

## Hardware Optimizations for Dexan DX32S1 (512 MB RAM / 4 GB Flash)

* **Microscopic Footprint (89 KB TV APK):** Pure Android SDK + Kotlin with zero bulky UI/network frameworks (no AppCompat, Material, Compose, OkHttp, Retrofit, or Gson). Leaves maximum `/data` headroom on 4 GB eMMC TVs.
* **Universal Pure-DEX Architecture:** Zero native `.so` libraries; automatically detects CPU ABI (`armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`) and board platform (`ro.board.platform`, e.g., MStar/MediaTek/Allwinner/Amlogic).
* **512 MB Low-RAM Safeguards:**
  * `android:largeHeap="false"` to respect Android Go / Low-RAM `heapgrowthlimit`.
  * Zero `Drawable` icon bitmap decoding when listing installed TV applications (prevents 30–50 MB bitmap heap spikes and LMK kills).
  * Zero persistent background `Service`, `WorkManager`, or SQLite database; TLS server uses a 2-thread daemon pool with 64 KB request caps and shuts down cleanly when the TV app closes.
  * Uncompressed, 4-byte aligned `resources.arsc` for direct kernel `mmap`.
* **Offline TV Clock-Skew Calibration:** Low-cost TVs on offline Wi-Fi often boot with an uncalibrated RTC (e.g., stuck at firmware date `2024-06-05`). The pairing handshake calibrates `clockOffsetMs` automatically and pins the X.509 SHA-256 certificate fingerprint so TLS + ±60s replay protection work reliably without internet NTP.

---

## Installation Instructions

### 1. Verify Downloaded / Built APKs

```bash
cd releases
sha256sum -c SHA256SUMS.txt
```

Expected output:
```text
tv-reset-bridge-tv-release.apk: OK
tv-reset-bridge-phone-release.apk: OK
```

### 2. Install TV Companion App on Dexan DX32S1 (or Any Android 7.0+ TV)

#### Method A — Via USB Flash Drive (No PC Required)
1. Copy `releases/tv-reset-bridge-tv-release.apk` onto a FAT32-formatted USB flash drive.
2. Insert the USB drive into the USB port on the **Dexan DX32S1** TV.
3. Open the TV's built-in **File Manager / Media Browser** and select `tv-reset-bridge-tv-release.apk`.
4. If prompted on Android 11, allow *Install unknown apps* for File Manager, then confirm **Install**.
5. Launch **TV Reset Bridge** from the Android TV Apps row (supports both Leanback TV launcher and standard Android launchers).

#### Method B — Via ADB over Local Wi-Fi or USB
1. On the TV, open **Settings → System → About** and press **OK** 7 times on **Build** (`20240605_234635`) to enable **Developer options**.
2. Enable **USB debugging** / **Network debugging** in **Developer options**.
3. From your computer on the same LAN:
   ```bash
   adb connect <TV_LOCAL_IP>:5555
   adb install -r releases/tv-reset-bridge-tv-release.apk
   ```

#### Optional — Authorized Device Owner Provisioning (Enables Programmatic Factory Reset)
If you manage the TV and want to authorize `DevicePolicyManager` programmatic factory reset (only supported on a freshly set up TV with **no Google/user accounts** added yet, and only if the TV firmware includes `android.software.device_admin`):
```bash
adb shell dpm set-device-owner com.tvresetbridge.tv/.admin.TvDeviceAdminReceiver
```
Once provisioned, **TV Reset Bridge** automatically detects `isDeviceOwnerApp == true` and unlocks the double-confirmed **Authorized Factory Reset** workflow. Without this step (or OEM `priv-app` signing), the app honestly displays **`Factory Reset Not Supported`**.

### 3. Install Phone Controller App on Android Phone (Android 7.0+)

Transfer `releases/tv-reset-bridge-phone-release.apk` to your phone or install via ADB:
```bash
adb install -r releases/tv-reset-bridge-phone-release.apk
```

### 4. Pairing & Remote Management Workflow

1. Connect both the **Dexan DX32S1 TV** and your **Android Phone** to the **same local Wi-Fi / LAN** (internet access is **not** required).
2. Open **TV Reset Bridge** on the TV. A cryptographically random **6-digit pairing code** (valid for 5 minutes) and local TLS endpoint (`<LAN_IP>:9443`) are displayed prominently.
3. Open **TV Bridge Controller** on your phone:
   * Tap **Scan Wi-Fi** to discover the TV automatically via Android NSD (`_tvresetbridge._tcp.`), **or** type the TV's LAN IP and port manually if your Wi-Fi router isolates multicast traffic.
   * Enter the **6-digit pairing code** displayed on the TV and tap **Pair & Connect over Encrypted TLS**.
4. Use the controller tabs:
   * **Overview:** View live TV model/firmware/ABI, internal `/data` storage usage, Clean Bridge Cache, launch Android's OS Cache Cleaner on TV, monitor 512 MB RAM pressure, and reclaim background RAM.
   * **Apps:** Browse/search installed TV apps and trigger one-tap shortcuts on the TV (**Open App Info** to clear cache/force-stop, **Launch App**, or **Prompt Uninstall**).
   * **Diag:** Run TLS RTT latency probes, inspect kernel/SELinux/Wi-Fi/heap metrics, review security audit logs, and copy the full diagnostic report to the clipboard.
   * **Reset:** Review all 5 reset capability checks, open TV System Settings for manual user navigation, or (only when an authorized reset privilege exists) initiate a double-confirmed factory reset that also requires approval on the TV's confirmation screen.
