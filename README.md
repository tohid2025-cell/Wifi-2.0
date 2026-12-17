# USB Switcher

**Version:** 1.38 (`versionCode 39`)  
**Platform:** Android 7.0+ (`minSdk 24`, `targetSdk 36`) — No root required

**USB Switcher** drives a MediaTek **MT7601U** USB Wi-Fi dongle directly from an unrooted Android device using Android's `UsbManager` host APIs, connects to Open or WPA2-PSK Wi-Fi networks in userspace, and routes phone internet traffic through an Android `VpnService` TUN interface.

---

## Supported Hardware

- **MediaTek MT7601U** USB 2.0 802.11b/g/n (2.4 GHz, 20 MHz, 1T1R up to 72.2 Mbps HT MCS7):
  - Wi-Fi mode VID/PID: `148F:7601`
  - Zero-CD / mass-storage boot mode VID/PID: `148F:2878` (automatically mode-switched via SCSI BOT `vendor=0x148F` / `0x04` command to `148F:7601`)
- Built-in chip lookup table & USB ID lookup cache in **Advanced → Dongle Info**.
- Requires Android USB Host (OTG) support and a reliable OTG cable with stable 5V USB power.

---

## Key Features (v1.38)

- **Zero-Download Bundled Firmware (`assets/mt7601u.bin`):**
  - `mt7601u.bin` (`45,412` bytes) and its redistribution license (`LICENCE.ralink-a-mediatek-company-firmware`) are bundled inside the APK and loaded automatically at startup without manual downloads.
- **Animated Startup Sequencer & Clean Dark UI:**
  - Startup checks (USB Host, bundled firmware & license, encrypted vault, dongle/tunnel state) slide up card-by-card with spinner / green check / red Retry controls before opening **Home**.
  - **Home** is clean and focused: status, scanned network list (Open + WPA2-PSK), encrypted password field/prompt, Connect/Disconnect, live Mbps + server-confirmed Speed Test, and **Open fast.com**.
  - **Advanced** contains manual Steps 1–17b, `Run All`, Raw Live Logs, Diagnostics, Speed Debug toggles, Dongle Info, Per-App Firewall, and Settings under one unified dark Material 3 palette.
- **Low-Latency Tuning & Default-Off Aggregation:**
  - TX USB bulk aggregation, RX USB DMA aggregation, and A-MPDU Block Ack all default **OFF** with runtime toggles for clean, predictable throughput (~12+ Mbps) without `~105 ms` queue bufferbloat or `usbfs` TX contention resets.
  - Bounded TX queues (`64` data / `96` urgent) with zero artificial spin/park stalls, safe async URB pool handling (no mixing sync `bulkTransfer` onto an active async URB endpoint), and tightened `AdaptiveSessionRateController` filtering.
- **Dongle-Bound Server-Confirmed Speed Test:**
  - Requires an active MT7601U Wi-Fi + VPN tunnel, binds HTTP sockets directly via the active VPN `Network`, and credits upload bytes **only** after the server confirms each batch with HTTP `200..299` — plus an **Open fast.com** browser check button.
- **Background Service & Per-App Firewall:**
  - Persistent `connectedDevice` foreground service (`Mt7601uSessionService`), `PARTIAL_WAKE_LOCK` / `WifiLock`, encrypted Android KeyStore credential vault (`PassphraseKeystore`), per-UID traffic stats & app blocklist, and RFC 4443 ICMPv6 fail-fast inside `Mt7601uVpnService`.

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
    ├── build.gradle.kts                    # App config (versionCode 39, versionName "1.38")
    └── src/main/
        ├── assets/
        │   ├── mt7601u.bin                 # Bundled MT7601U firmware (45,412 B)
        │   └── LICENCE.ralink-a-mediatek-company-firmware
        └── java/com/example/
            ├── MainActivity.kt             # Dark edge-to-edge host activity
            ├── ui/                         # Jetpack Compose Material 3 Dark UI
            │   ├── HomeAndStartupUi.kt     # Animated startup cards, Home screen, fast.com & Speed card
            │   ├── UsbSwitcherScreen.kt    # Home / Advanced shell, Step 1–17b manual cards & logs
            │   ├── Mt7601uQuickConnectCard.kt # Scan list, Open/WPA2 prompt, Connect/Disconnect
            │   ├── DiagnosticsScreen.kt    # Speed, latency, queue drops, A-MPDU & agg switches
            │   ├── DebugSpeedScreen.kt     # TX/RX/A-MPDU toggles & speed test controls
            │   ├── DongleInfoScreen.kt     # USB descriptor & chip catalog inspector
            │   ├── Mt7601uAppsTab.kt       # Per-app traffic stats & VPN blocklist
            │   └── SettingsScreen.kt       # Background persistence & battery optimization shortcuts
            └── usb/                        # Userspace MT7601U driver, crypto, session & VPN engine
```

---

## Build & Test

```bash
# Build debug APK
./gradlew :app:assembleDebug

# Run JVM + Robolectric unit tests
./gradlew :app:testDebugUnitTest
```

## How to Use

1. Open **USB Switcher**; the startup cards verify USB host, load the bundled `mt7601u.bin`, unlock saved networks, and proceed automatically to **Home**.
2. Plug in your **MT7601U** dongle (`148F:2878` or `148F:7601`) over USB OTG and grant the Android USB permission prompt.
3. Tap **Scan Wi-Fi** on **Home**, select a network (enter password if WPA2, or connect directly if Open), and tap **Connect (Wi-Fi + VPN)**.
4. Approve the Android VPN prompt when shown. Use the **Speed** card or **Open fast.com** to test real dongle throughput, or switch to **Advanced** for raw logs, diagnostics, and per-step hardware tools.

---

## Known Issues

- **YouTube Search (`"No internet connection"`):** Open known bug — YouTube video playback works once loaded, while YouTube search still intermittently reports `"No internet connection"` on device and requires further on-hardware capture/diagnosis.
- **2.4 GHz 20 MHz only:** MT7601U hardware supports 2.4 GHz 802.11b/g/n channels 1–13 only (no 5 GHz).
- **Physical OTG hardware verification pending for v1.38:** Default-off TX/RX/A-MPDU aggregation stability, USB URB pool contention fix, server-confirmed upload accuracy, and YouTube search behavior require live hardware testing on a physical MT7601U adapter.
