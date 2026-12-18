# USB Switcher

**Version:** 1.40 (`versionCode 41`)  
**Platform:** Android 7.0+ (`minSdk 24`, `targetSdk 36`) — No root required

**USB Switcher** drives a MediaTek **MT7601U** USB Wi-Fi dongle directly from an unrooted Android device using Android's `UsbManager` host APIs, connects to Open or WPA2-PSK Wi-Fi networks in userspace, and routes phone internet traffic through an Android `VpnService` TUN interface.

---

## Supported Hardware

- **MediaTek MT7601U** USB 2.0 802.11b/g/n (2.4 GHz, 20 MHz, 1T1R up to 72.2 Mbps HT MCS7) — **Full Driver (`Mt7601uChipDriver`)**:
  - Wi-Fi mode VID/PID: `148F:7601`
  - Zero-CD / mass-storage boot mode VID/PID: `148F:2878` (automatically mode-switched via SCSI BOT `vendor=0x148F` / `0x04` command to `148F:7601`)
- **Realtek RTL8188FTV / RTL8188FU** (`0BDA:F179`) — **Stage-1 Identification Stub (`Rtl8188ftvStubDriver`)**:
  - Reads USB descriptors, verifies expected bulk endpoints (`IN` + `2x OUT`), and performs read-only EP0 register inspection (`REG_SYS_CFG`, `REG_CR`, `REG_MACID`). Scan, connect, firmware upload, and TX/RX remain disabled until Stage-2/3 support is added.
- Built-in chip lookup table, `WifiChipDriver` registry, remote manifest hook architecture (disabled by default), & USB ID lookup cache in **Advanced → Dongle Info**.
- Requires Android USB Host (OTG) support and a reliable OTG cable with stable 5V USB power.

---

## Key Features (v1.40)

- **App-Wide Glassmorphism UI (`GlassTheme.kt`):**
  - Translucent frosted layered cards (`GlassCard`, `GlassSurface`) with gradient specular borders over an ambient dark mesh backdrop (`GlassMeshBackground`) across Home, Advanced, Dongle Info, Diagnostics, Speed Debug, Per-App Firewall, Settings, Startup, and dialogs.
- **Decluttered Home Screen & Inline Expandable Network List:**
  - Top hero card displays the **full connected Wi-Fi name (no truncation)** plus **signal dBm**, **channel**, **link speed / PHY mode**, **IPv4 address**, and **VPN status**, with one-tap **Disconnect**.
  - Scanned Wi-Fi list shows signal, channel, security, and SSID; tapping a row expands **only that row inline** with the password field, **Save credentials**, and **Connect** button (open networks connect without a password prompt; **Hidden network** opens a modal dialog).
  - All technical controls, calibration steps (1–17b), logs, and tuning remain cleanly organized in **Advanced**.
- **Dual-Repo GitHub Releases Auto-Updater & APK Installer:**
  - Checks the GitHub Releases API of **both** `tohid2025-cell/Wifi-` and `tohid2025-cell/Wifi-2.0` on startup (configurable toggle in **Advanced → Settings**) and on demand.
  - Compares semver tags + `versionCode` across both repos, compares strictly against the installed APK (`BuildConfig.VERSION_CODE` / `VERSION_NAME`), and only displays `"Update available vX"` when strictly newer.
  - Downloads `.apk` release assets directly, guides `"Install unknown apps"` permission (`REQUEST_INSTALL_PACKAGES`) if needed, installs via `FileProvider`, and handles offline & HTTP `403`/`429` rate-limit errors gracefully.
- **Ranked Failure Diagnostics Engine (`FailureDiagnosticsEngine.kt`):**
  - Whenever any bring-up step, calibration item, Wi-Fi/WPA2 connection, Stage-1 probe, or app update check fails, captures live registers/counters and logs and ranks **all possible causes** (`HIGH`, `MEDIUM`, `LOW`) with actionable fixes and evidence.
  - Shown inline (`FailureDiagnosticsCard`) and automatically appended to **Copy Summary** / **Copy report** (with passwords redacted).
- **Multi-Dongle Driver Framework (`ChipDriverFramework.kt`):**
  - Defines `WifiChipDriver` and `ChipDriverRegistry` (wrapping MT7601U passively without altering its working TX/RX, auth/assoc, WPA2, or VPN logic) plus `Rtl8188ftvStubDriver` for `0BDA:F179` read-only Stage-1 inspection and per-chip bring-up checklists for unsupported dongles.
- **v1.39 Core Preserved:**
  - Matrix Startup Sequencer (11 real checks, zero fake delays, Skip stops animation), low-latency non-aggregated TX/RX defaults (TX/RX/A-MPDU agg OFF), live notification signal bars (1–4 bars + Disconnect action), and bundled `mt7601u.bin` + license.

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
    ├── build.gradle.kts                    # App config (versionCode 41, versionName "1.40")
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
            │   ├── HomeAndStartupUi.kt     # Matrix startup, Home hero card, FailureDiagnosticsCard, Speed card
            │   ├── UsbSwitcherScreen.kt    # Home / Advanced shell, Step 1–17b cards, update dialog & logs
            │   ├── Mt7601uQuickConnectCard.kt # Inline expandable Wi-Fi list & Hidden network modal
            │   ├── DiagnosticsScreen.kt    # Glassmorphic speed, latency, drop counters & agg switches
            │   ├── DebugSpeedScreen.kt     # Glassmorphic TX/RX/A-MPDU toggles & speed test
            │   ├── DongleInfoScreen.kt     # USB descriptor, ChipDriverFramework Stage-1 probe & lookup cache
            │   ├── Mt7601uAppsTab.kt       # Per-app traffic stats & VPN blocklist
            │   └── SettingsScreen.kt       # Auto-update toggle, background persistence & battery tools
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
2. On startup (if enabled) or via **Advanced → Settings → Check app updates**, the app checks `tohid2025-cell/Wifi-` and `tohid2025-cell/Wifi-2.0` GitHub Releases and offers one-tap APK download/install only when a newer release exists.
3. Plug in your **MT7601U** dongle (`148F:2878` or `148F:7601`) over USB OTG and grant the Android USB permission prompt. (Plug in a Realtek `0BDA:F179` or another USB Wi-Fi dongle and open **Advanced → Dongle Info** to run Stage-1 inspection or see driver/firmware requirements.)
4. Tap **Scan Wi-Fi** on **Home**, tap any network row to expand it inline, enter its password if WPA2 (or tap **Connect** directly for Open), and approve the Android VPN prompt when shown.
5. View full SSID, dBm, channel, PHY mode/speed, IP, and VPN status in the top hero card, check **Failure Diagnostics** if any step fails, or use **Copy Summary** to export full diagnostics cleanly.

---

## Known Issues & Physical Phone Test Checklist

- **YouTube Search (`"No internet connection"`):** Open known bug — YouTube video playback works once loaded, while YouTube search still intermittently reports `"No internet connection"` on device and requires further on-hardware capture/diagnosis.
- **2.4 GHz 20 MHz only:** MT7601U hardware supports 2.4 GHz 802.11b/g/n channels 1–13 only (no 5 GHz).
- **Physical OTG hardware verification pending for v1.40:**
  1. Connect MT7601U (`148F:2878` / `148F:7601`) on Android device → verify full connect/WPA2/VPN/notification bars work identically to v1.39, long SSIDs display untruncated on Home hero card, and inline network row expansion connects/disconnects smoothly.
  2. Trigger an intentional failure (e.g., wrong WPA2 password or unplug during scan) → verify `FailureDiagnosticsCard` renders ranked causes and `Copy Summary` appends `=== FAILURE DIAGNOSTICS REPORT ===` without exposing passwords.
  3. Test GitHub update check online, offline (airplane mode), and APK download + `REQUEST_INSTALL_PACKAGES` install prompt when a higher GitHub release exists.
  4. Plug in Realtek `0BDA:F179` (if available) → verify **Advanced → Dongle Info** runs Stage-1 `REG_SYS_CFG`/`REG_CR`/`REG_MACID` inspection cleanly without attempting scan/connect.
