# USB Switcher

**Version:** 1.39 (`versionCode 40`)  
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

## Key Features (v1.39)

- **Matrix Startup Sequencer (11 Real Checks, Zero Fake Delays):**
  - Renders an animated Matrix-style green code rain canvas during initialization, then immediately stops animation on completion or **Skip** to save battery.
  - Verifies **11 real startup checks** (`USB Host`, `mt7601u.bin`, `License`, `Android Keystore Vault`, `Per-App Firewall`, `Chip Catalog & History`, `USB Bus Scan`, `Default-Off Aggregation Policy`, `Foreground Notification Channel`, `MT7601U MCU Probe`, `VPN Bridge`) sliding up card-by-card with **`ACCESS GRANTED`** (green) or **`ACCESS DENIED`** (red) + **Retry**.
- **Low-Latency Non-Aggregated TX/RX Throughput Fixes:**
  - Keeps TX USB aggregation, RX USB DMA aggregation, and A-MPDU Block Ack **OFF by default** (`false`).
  - Eliminates USB TX URB pool starvation (`TX_URB_IN_FLIGHT_COUNT` `4 → 16`, VO `2 → 8`, queue depth `64 → 128`, RX URB pool `8/48 → 12/64`), programs hardware `MT_EDCA_CFG_AC0` (`0x1300`) TXOP burst (`0x60`) matching Linux `mt7601u`, reduces `MT_TX_STAT_FIFO` EP0 `ctrlLock` polling contention (`15 ms → 30 ms`), and removes per-packet allocations (`cachedVpnLinkInfo`, `resolveIpv4DestMacFromPacket`, `16 KB` TUN read buffer, hoisted RX checksum listener & static IV shift arrays).
- **Live Status Bar Signal Icon & Notification Controls:**
  - Foreground notification small icon dynamically reflects live MT7601U RX RSSI signal strength (**1–4 Wi-Fi bars** while connected; **crossed Wi-Fi icon** when disconnected/connecting/reconnecting).
  - Shows active SSID, link & TX/RX speed, and a **Disconnect** button directly in the notification shade.
- **Clean Dark Material 3 Home & Advanced Workspace:**
  - **Home:** Status, scanned networks, password field/dialog, Connect/Disconnect, live Mbps + server-confirmed Speed Test + **Open fast.com**.
  - **Advanced:** Manual Steps 1–17b, `Run All`, Raw Live Logs, Diagnostics, Speed Debug toggles, Dongle Info, Per-App Firewall, and Settings.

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
    ├── build.gradle.kts                    # App config (versionCode 40, versionName "1.39")
    └── src/main/
        ├── assets/
        │   ├── mt7601u.bin                 # Bundled MT7601U firmware (45,412 B)
        │   └── LICENCE.ralink-a-mediatek-company-firmware
        ├── res/drawable/
        │   ├── ic_wifi_signal_1.xml .. 4   # 1..4 bar notification signal icons
        │   └── ic_wifi_signal_disconnected.xml
        └── java/com/example/
            ├── MainActivity.kt             # Dark edge-to-edge host activity
            ├── ui/                         # Jetpack Compose Material 3 Dark UI
            │   ├── HomeAndStartupUi.kt     # Matrix startup rain, 11 step cards, Home Speed card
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

1. Open **USB Switcher**; the Matrix startup screen runs all 11 real checks (`ACCESS GRANTED`) or lets you tap **Skip** to jump straight to **Home**.
2. Plug in your **MT7601U** dongle (`148F:2878` or `148F:7601`) over USB OTG and grant the Android USB permission prompt.
3. Tap **Scan Wi-Fi** on **Home**, select a network (enter password if WPA2, or connect directly if Open), and tap **Connect (Wi-Fi + VPN)**.
4. Approve the Android VPN prompt when shown. Monitor live RSSI signal bars & TX/RX rates in the notification bar (or tap **Disconnect** there), test real throughput via the **Speed** card or **Open fast.com**, and open **Advanced** for raw logs, diagnostics, and hardware debug tools.

---

## Known Issues

- **YouTube Search (`"No internet connection"`):** Open known bug — YouTube video playback works once loaded, while YouTube search still intermittently reports `"No internet connection"` on device and requires further on-hardware capture/diagnosis.
- **2.4 GHz 20 MHz only:** MT7601U hardware supports 2.4 GHz 802.11b/g/n channels 1–13 only (no 5 GHz).
- **Physical OTG hardware verification pending for v1.39:** 16-URB TX pipelining, `MT_EDCA_CFG_AC0` TXOP `0x60` burst timing, live notification signal bar updates from RXWI RSSI, and YouTube search behavior require live testing on a physical MT7601U adapter.
