# USB Switcher

**Version:** 1.41 (`versionCode 42`)  
**Platform:** Android 7.0+ (`minSdk 24`, `targetSdk 36`) — No root required

**USB Switcher** drives a MediaTek **MT7601U** USB Wi-Fi dongle directly from an unrooted Android device using Android's `UsbManager` host APIs, connects to Open or WPA2-PSK Wi-Fi networks in userspace, and routes phone internet traffic through an Android `VpnService` TUN interface.

---

## Supported Hardware

- **MediaTek MT7601U** USB 2.0 802.11b/g/n (2.4 GHz, 20 MHz, 1T1R up to 72.2 Mbps HT MCS7) — **Full Driver (`Mt7601uChipDriver`)**:
  - Wi-Fi mode VID/PID: `148F:7601`
  - Zero-CD / mass-storage boot mode VID/PID: `148F:2878` (automatically mode-switched via SCSI BOT `vendor=0x148F` / `0x04` command to `148F:7601`)
- **Realtek RTL8188FTV / RTL8188FU** (`0BDA:F179`) — **Stage-1 Identification Stub (`Rtl8188ftvStubDriver`)**:
  - Reads USB descriptors, verifies expected bulk endpoints (`IN` + `2x OUT`), and performs read-only EP0 register inspection (`REG_SYS_CFG`, `REG_CR`, `REG_EFUSE_CTRL`, `REG_MACID`). Scan, connect, firmware upload, and TX/RX remain disabled until Stage-2/3 support is added.
- Built-in chip lookup table, `WifiChipDriver` registry, remote manifest hook architecture (disabled by default), & USB ID lookup cache in **Advanced → Dongle Info**.
- Requires Android USB Host (OTG) support and a reliable OTG cable with stable 5V USB power.

---

## Key Features (v1.41)

- **Silent Startup Updater & Domain-Filtered Failure Diagnostics:**
  - Startup GitHub Releases check across `tohid2025-cell/Wifi-` and `tohid2025-cell/Wifi-2.0` runs silently in the background: failures show zero cards/banners on **Home**, displaying only a compact dismissible line inside **Advanced → Settings** while reserving full `"Possible Causes"` panels for manual update checks or APK install failures.
  - `FailureDiagnosticsEngine` strictly separates `UPDATE_CHECK`, `APK_INSTALL`, `USB_STAGE1`, and `WIFI_STEP_OR_LINK` domains so offline update checks never emit `"Install unknown apps"` or MT7601U hardware registers (`rate_ctl=0x4007`).
- **Home Layout Polish, Sanitized USB Descriptors & Matrix Bring-Up Overlay:**
  - Sanitized USB descriptor parsing strips corrupted control/non-ASCII glyphs (e.g. `"Љ"` on `148F:2878` storage-mode cards and saved dongle history), fixes `"Wi-Fi Networks (N)"` header wrapping, and removes the duplicate green Connected banner below the hero card.
  - Tapping **Scan** or **Connect** launches a translucent **Matrix Bring-Up Overlay (`BringupMatrixOverlay`)** rendering real hardware initialization steps sliding up from the bottom (`ACCESS GRANTED` / `ACCESS DENIED`), with **Retry**/**Close** on error.
- **Web Loading, DNS `AAAA` Suppression, Optional QUIC Fallback & Web Health:**
  - Bidirectional TCP MSS clamping via `effectiveTcpMssForMtu(mtu)` (`1320` at MTU `1400`, `1420` at MTU `1500`) alongside RFC 1191/4443 IPv4 DF & IPv6 fail-fast handling.
  - DNS `AAAA` (`QTYPE=28`) suppression (`blockDnsAaaaEnabled = true` by default): immediately returns an empty `NOERROR` reply to the TUN on TX `AAAA` queries and strips stray `AAAA` answers from RX DNS responses cleanly with recomputed IPv4/UDP checksums.
  - Optional QUIC (`UDP 443`) fallback toggle (`dropQuicUdp443`, default `false`) injecting ICMP Type 3 Code 3 Port Unreachable to prompt browsers to use TCP/HTTPS.
  - Expanded privacy-safe per-connection TCP breakdown (`txRst`, `rxRst`, `SYN`/`data`/`FIN` timeouts, top ports & packet-size buckets—never storing/logging IPs or domains), larger TX burst queues (`512` VPN / `384` engine) with critical-packet protection and A-MPDU/TX/RX agg still OFF by default, plus a live **Web Health (VPN HTTPS)** probe (`Google`, `YouTube`, `YouTube Search`, `Cloudflare Trace`) in **Advanced → Diagnostics** and **Copy report**.
- **v1.40 Core Preserved:**
  - App-wide glassmorphism UI (`GlassTheme.kt`), full untruncated connected SSID hero card, inline expandable Wi-Fi rows, Matrix 11-step startup checks, notification signal bars + Disconnect action, and bundled `mt7601u.bin` + license.

---

## Project Structure

```
.
├── KNOWN_GOOD.md                           # Frozen firmware uploader baseline & vendor_reset notes
├── README.md                               # Project documentation & known issues
├── CHANGELOG.md                            # Release notes & implementation details
├── docs/DEVELOPMENT.md                     # Bring-up Steps 1–17 engineering notes
├── reference/linux-mt7601u/                # Upstream Linux mt7601u reference driver
└── app/
    ├── build.gradle.kts                    # App config (versionCode 42, versionName "1.41")
    └── src/main/
        ├── AndroidManifest.xml             # USB host, VPN, REQUEST_INSTALL_PACKAGES, FileProvider
        ├── assets/
        │   ├── mt7601u.bin                 # Bundled MT7601U firmware (45,412 B)
        │   └── LICENCE.ralink-a-mediatek-company-firmware
        ├── res/
        │   ├── drawable/                   # ic_wifi_signal_1..4, ic_wifi_signal_disconnected
        │   └── xml/                        # usb_device_filter.xml (incl. 0BDA:F179), file_paths.xml
        └── java/com/example/
            ├── MainActivity.kt             # Edge-to-edge host activity & installer hooks
            ├── update/
            │   └── GitHubUpdateChecker.kt  # Dual-repo GitHub Releases checker & FileProvider APK installer
            ├── ui/
            │   ├── theme/                  # Color.kt, Theme.kt, GlassTheme.kt
            │   ├── HomeAndStartupUi.kt     # Matrix startup, bring-up overlay, Home hero & Speed card
            │   ├── UsbSwitcherScreen.kt    # Home / Advanced shell, Step 1–17b cards, update dialog & logs
            │   ├── Mt7601uQuickConnectCard.kt # Inline expandable Wi-Fi list & Hidden network modal
            │   ├── DiagnosticsScreen.kt    # Web Health HTTPS probe, speed, TCP breakdown & agg switches
            │   ├── DebugSpeedScreen.kt     # Glassmorphic TX/RX/A-MPDU/AAAA/QUIC toggles & speed test
            │   ├── DongleInfoScreen.kt     # USB descriptor, ChipDriverFramework Stage-1 probe & lookup cache
            │   ├── Mt7601uAppsTab.kt       # Per-app traffic stats & VPN blocklist
            │   └── SettingsScreen.kt       # Auto-update toggle, dismissible status line & persistence
            └── usb/                        # MT7601U driver, ChipDriverFramework, FailureDiagnosticsEngine, VPN
```

---

## Build & Test

```bash
# Build debug APK
./gradlew :app:assembleDebug

# Run JVM + Robolectric unit tests (offline Robolectric cache)
JAVA_TOOL_OPTIONS="-Drobolectric.offline=true -Drobolectric.dependency.dir=/home/appuser/.m2/repository/org/robolectric/android-all-instrumented/16-robolectric-13921718-i7" ./gradlew :app:testDebugUnitTest
```

## How to Use

1. Open **USB Switcher**; the Matrix startup screen runs all 11 real checks (`ACCESS GRANTED`) or lets you tap **Skip** to jump straight to **Home**.
2. On startup (if enabled), the app checks `tohid2025-cell/Wifi-` and `tohid2025-cell/Wifi-2.0` GitHub Releases silently in the background; manual checks live under **Advanced → Settings → Check app updates**.
3. Plug in your **MT7601U** dongle (`148F:2878` or `148F:7601`) over USB OTG and grant the Android USB permission prompt. (Plug in a Realtek `0BDA:F179` or another USB Wi-Fi dongle and open **Advanced → Dongle Info** to run Stage-1 inspection or see driver/firmware requirements.)
4. Tap **Scan** or **Connect** on **Home**—the Matrix bring-up overlay tracks live hardware readiness, then lets you expand any network row inline to connect and approve the Android VPN prompt.
5. Open **Advanced → Diagnostics** while connected to run **Check Web Health** (testing Google, YouTube, YouTube Search, and Cloudflare Trace over the VPN) and inspect TCP breakdown & AAAA/QUIC counters.

---

## Known Issues & Physical Phone Test Checklist

- **2.4 GHz 20 MHz only:** MT7601U hardware supports 2.4 GHz 802.11b/g/n channels 1–13 only (no 5 GHz).
- **Physical OTG hardware verification pending for v1.41:**
  1. Launch offline in airplane mode → verify **zero** error banners on **Home**, a compact dismissible line inside **Advanced → Settings**, and full filtered network causes only when manually tapping **Check updates now** (never mentioning `"Install unknown apps"` or `"rate_ctl=0x4007"`).
  2. Plug in a `148F:2878` storage-mode dongle → verify clean status text (no `"Љ"` glyph), `"Wi-Fi Networks (N)"` on a single header row, single connected status hero card, and the glass bottom-up Matrix overlay during Scan/Connect.
  3. Connect over WPA2/VPN → test Google & YouTube Search alongside **Diagnostics → Check Web Health**, test with `blockDnsAaaaEnabled` ON vs OFF and `dropQuicUdp443` ON if any Chromium/YouTube QUIC stalls appear, and share **Copy report**.
  4. Plug in Realtek `0BDA:F179` (if available) → verify **Advanced → Dongle Info** shows `REG_SYS_CFG`, `REG_CR`, `REG_EFUSE_CTRL`, and `REG_MACID` cleanly.
