# MT7601U Development & Bring-Up Guide (Steps 1–17)

This document records the 17-step hardware bring-up architecture implemented in **USB Switcher**, the hardware/protocol problems uncovered during implementation (grounded directly in source comments and `KNOWN_GOOD.md`), and the verified working register/USB settings.

Reference kernel driver sources used for register offsets, initialization tables, calibration math, and frame formats live in `/reference/linux-mt7601u/`.

---

## Bring-Up Steps Overview (Steps 1–17)

| Step | Name | Primary Code File(s) | Summary |
|---|---|---|---|
| **Step 1** | Zero-CD Mode Switch | `ScsiBotProtocol.kt`, `UsbSwitcherViewModel.kt` | Detects `148F:2878` mass-storage descriptor and issues SCSI CBW vendor command to re-enumerate as `148F:7601`. |
| **Step 2** | USB Interface & Regs Probe | `Mt7601uProtocol.kt`, `UsbSwitcherViewModel.kt` | Claims USB interface 0, enumerates EP IN (`0x84`, `0x85`) & EP OUT (`0x04`–`0x09`), reads `MT_MAC_CSR0` (`0x7601xxxx`). |
| **Step 3** | Firmware Load (`mt7601u.bin`) | `FirmwareLoaderKnownGood.kt` *(frozen)*, `Mt7601uFirmwareManager.kt` | Parses `45,412 B` firmware, powers chip on, skips `vendor_reset`, streams 12 ILM chunks (`4096 B` each, last `260 B`) on `EP 0x08`, sends `64 B` IVB, polls `MT_MCU_COM_REG0 == 1`. |
| **Step 4** | eFuse EEPROM & MAC Read | `Mt7601uEepromReader.kt` | Reads 256-byte EEPROM via eFuse registers (`0x0580`/`0x0590`) to extract hardware MAC address, RF version, TX power per channel, and RSSI/temp calibration offsets. |
| **Step 5** | MCU In-Band Command Test | `Mt7601uMcuTester.kt` | Verifies MCU ring/FCE in-band command submissions and `EP 0x85` MCU command completion responses. |
| **Step 6** | MAC Initialization | `Mt7601uMacInitializer.kt` | Verifies `COM_REG0 == 1` & WPDMA idle, programs `MT_MAC_ADDR_DW0`/`DW1`, writes Linux `mac_common_vals` + `mac_chip_vals` + `MT_AUX_CLK_CFG`, prepares RX DMA on `EP 0x84` while keeping TX/RX OFF. |
| **Step 7** | BBP Check & WCID/Key Clear | `Mt7601uBbpWcidInitializer.kt` | Polls BBP ready (`MT_BBP_CSR_CFG` `0x101C` R0), clears 128 WCID slots (`0x1800`), key memory (`0x8000`), WCID attributes (`0xA800`), shared keys (`0xAC00`/`0xB000`), and counters. |
| **Step 8** | BBP Register Initialization | `Mt7601uBbpInitializer.kt` | Writes mainline Linux `bbp_common_vals` & `bbp_chip_vals` via BBP CSR serial/parallel interface. |
| **Step 9** | RF Initialization | `Mt7601uRfInitializer.kt` | Programs RF Banks 0, 4, and 5 per Linux `initvals_phy.h` using MCU/RF CSR commands. |
| **Step 10** | PHY / RF Calibration (Part 1) | `Mt7601uCalibrator.kt` | Runs bootup temperature read, `CAL_R`, VCO cal, `CAL_TXDCOC`, `CAL_BW`, `CAL_LOFT`, `CAL_TXIQ`, `CAL_RXIQ`, `CAL_DPD`, `TSSI` gain cal, temperature compensation, and 20 MHz BW setup (leaves `MT_MAC_SYS_CTRL == 0`). |
| **Step 11** | RXDC Calibration | `Mt7601uRxdcCalibrator.kt` | Executes full `mt7601u_init_cal()` order (`a..n`) inserting `mt7601u_rxdc_cal()` at `(e)` and `(k)` with transient `ENABLE_RX (0x08)`, guaranteeing `MT_MAC_SYS_CTRL = 0x00000000` in `finally`. |
| **Step 12** | Passive Beacon Scan | `Mt7601uPassiveScanner.kt` | Configures RX filter (`0x00017F93`, other BSS enabled), USB RX DMA (`MT_USB_DMA_CFG`), switches channels, parses USB RX segments (DMA hdr + RXInfo + 28 B RXWI + MPDU + 4 B FCE), and decodes Beacon IEs (including HT Caps Tag 45). |
| **Step 13** | Active Probe Scan (Ch 1–13) | `Mt7601uActiveScanner.kt`, `Mt7601uMgmtFrames.kt` | Transmits broadcast Probe Request frames on all 13 channels using TXWI headers and collects Beacon + Probe Response AP entries + `apHtSummary`. |
| **Step 14** | Open Auth + Assoc | `Mt7601uOpenAuthenticator.kt`, `Mt7601uMgmtFrames.kt` | Sends 802.11 Open Authentication (`seq=1` → expects `seq=2`, status 0) and Association Request (merged CCK+OFDM rates + optional Tag 45 HT Capabilities). |
| **Step 15a** | WPA2 Crypto Self-Test | `Mt7601uWpa2Crypto.kt` | Validates PBKDF2-HMAC-SHA1 (PMK), PRF-384 (PTK: KCK/KEK/TK), EAPOL-Key MIC verification, AES Key Unwrap (GTK), and software CCMP vector parity. |
| **Step 15b** | WPA2 4-Way Handshake | `Mt7601uWpa2Frames.kt`, `Mt7601uWpa2Authenticator.kt` | Verifies RSN IE negotiation and M1 → M2 → M3 → M4 EAPOL-Key exchange without retaining keys. |
| **Step 15c** | Full WPA2 + HW Keys + ARP | `Mt7601uWpa2Connector.kt`, `Mt7601uWpa2CompleteFrames.kt` | Programs PTK into WCID 1 (`0x8000`) + `MT_WCID_ATTR` (`AES-CCMP`, pairwise) and GTK into WCID 126 + Shared Key (`0xAC00`/`0xB000`) so HW inserts 8 B CCMP IV & MIC when `WIV=0`. Verifies end-to-end encrypted ARP. |
| **Step 16a/b/c** | DHCP + ARP + ICMP Ping | `Mt7601uDhcpFrames.kt`, `Mt7601uDhcpClient.kt`, `Mt7601uDhcpPingClient.kt` | Completes encrypted DHCP `DISCOVER→OFFER→REQUEST→ACK`, router ARP resolution, and 3× ICMP pings to router + `8.8.8.8`. |
| **Step 17a** | Continuous Session Engine | `Mt7601uSessionEngine.kt`, `Mt7601uSessionFrames.kt`, `Mt7601uSessionService.kt` | Runs Open or WPA2 association, A-MPDU `ADDBA` negotiation, HT/OFDM rate control, parallel bulk IN/OUT USB URBs, DHCP renewal, Group M1/M2 rekey, keepalive Null-Data frames, and sticky `connectedDevice` foreground service. |
| **Step 17b** | Android `VpnService` Bridge | `Mt7601uVpnService.kt`, `Mt7601uVpnPackets.kt` | Creates TUN interface, bridges IPv4 TUN⇄802.11, clamps TCP MSS (`1380`), fragments >MTU IPv4, fails fast on IPv6 (`ICMPv6 Type 1 Code 1`), tracks connection failures, and decouples RX→TUN writes. |

---

## Problems Encountered & Verified Fixes

### 1. `vendor_reset` (`MT_VEND_DEV_MODE wValue=0x0001`) Hang Near `0x8000`
- **Symptom:** Firmware ILM DMA writes consistently stalled (`bulkTransfer` / control transfer returned `-1`) as destination addresses approached/crossed `0x00008000`.
- **Fix (`KNOWN_GOOD.md` / `FirmwareLoaderKnownGood.kt`):** Skip `MT_VEND_DEV_MODE_RESET` (`skipVendorReset = true`) after USB OTG enumeration. `FirmwareLoaderKnownGood.kt` is frozen to protect this discovery.

### 2. Wrong Register Confusion (`0x101C` vs `0x1200`)
- **Finding (`Mt7601uPassiveScanner.kt:81`):** `0x101C` is `MT_BBP_CSR_CFG`, **not** `MT_MAC_STATUS`.
- **Fix:** Always poll `MT_MAC_STATUS = 0x1200` for TX/RX MAC idle status before configuration changes or teardown.

### 3. Hardware CCMP Encryption vs. Unencrypted Control (`WIV` Flag)
- **Finding (`Mt7601uWpa2Connector.kt`):** When hardware cipher keys are installed in WCID/SKEY memory and `WIV=0`, the MT7601U MAC automatically generates and inserts the 8-byte CCMP IV/EIV (from `MT_WCID_IV`) and 8-byte MIC on TX.
- **Fix:**
  - Encrypted data/EAPOL/ARP MPDUs carry **no 8-byte IV slot** and use `WIV=0`.
  - Unencrypted Null-Data keepalives (`FC = 0x0148`) **must** set `WIV=1` so hardware skips key/IV lookup.
  - Note: Open Wi-Fi sessions use `MT_CIPHER_NONE` and `protectedBit = false` with 24 B / 26 B unencrypted MPDUs.

### 4. Bulk OUT Endpoint Stalls (`85 ms` Transfers) → TX EP Split & Multi-URB Pipeline
- **Finding:** Pushing bulk data and interactive ACKs/DNS through a single synchronous bulk OUT pipe caused ~85 ms head-of-line blocking, large TX queue buildup, and `queueFull` drops.
- **Fix (`Mt7601uSessionEngine.kt`):**
  - Split TX across separate hardware AC bulk OUT endpoints (high-priority `AC_VO` `EP 0x05` for TCP ACKs, DNS, DoT 853, ARP, EAPOL, ADDBA/DELBA, keepalive; `AC_BE` `EP 0x08` for bulk data).
  - Run async multi-URB in-flight transfers (`UsbRequest` pool) with reserved critical slack (`32` slots) in `PrioritizedTxQueue` so critical ACKs and DNS packets avoid eviction across every enqueue path.

### 5. MT7601U RX Checksum Offload False Positives (`csumErr`)
- **Finding (`Mt7601uSessionFrames.kt`):** Hardware `MT_RXINFO` / `MT_FCE` checksum error bits flagged valid packets (over 650 false positives during browsing).
- **Fix:** Recompute IPv4 header + TCP/UDP/ICMP pseudo-header checksums in software (`checkIpv4AndL4Checksum`) before dropping, recording `[HW_FALSE_POS]` vs. genuine `[SW_CORRUPT]` samples cleanly.

### 6. USB Cable / Power Disconnect Misdiagnosis
- **Finding:** Hardware OTG voltage droop or loose cables appeared identical to queue drops under load.
- **Fix (`SpeedDebugConfig.kt`, `DiagnosticsEngine.kt`):** Added per-second USB bulk error/timeout/short-read tracking and bulk max-packet count mode checks to clearly flag `"possible USB cable/power issue"`.

### 7. YouTube Videos Play While YouTube Search Reports "No Internet Connection" (`v1.37`)
- **Root Causes (`Mt7601uVpnService.kt`):**
  1. `.setUnderlyingNetworks(null)` without `.setMetered(false)` caused Android to treat the VPN as metered / unvalidated.
  2. Router-supplied private DNS IP (`192.168.x.x`) bypassed public fallback DNS (`1.1.1.1` / `8.8.8.8`), exposing `HTTPS` (Type 65), Private DNS (`TCP/853`), and large UDP DNS lookups to router resolver drops.
  3. Silently dropping IPv6 packets stalled Chromium/Cronet Happy Eyeballs sockets waiting on IPv6 connection/QUIC timeouts.
- **Fix:** Set `.setUnderlyingNetworks(emptyArray())`, `.setMetered(false)`, prioritize public DNS (`1.1.1.1`/`8.8.8.8`), protect port `853` as critical, and inject RFC 4443 ICMPv6 Type 1 Code 1 back into TUN.

### 8. Low USB Packet Aggregation (`1.1 pkts/xfer`) & RX Queue Drops (`v1.37`)
- **Fix:** Added 802.11n **A-MPDU / Block Ack** (`ADDBA`, `DELBA`, `MT_MAX_LEN_CFG = 0x000A3FFF`, 26-byte QoS Data TID 0 with `MT_TXWI_FLAGS_AMPDU` & `BA_WINDOW`), short `350 µs` busy-only URB coalescing, `MT_USB_DMA_CFG` RX bulk aggregation toggle, RX->TUN writer thread decoupling (`384` slots), and bounded TX `NORMAL` backpressure.

---

## Verified Working Settings

| Parameter | Verified Setting | Notes |
|---|---|---|
| `skipVendorReset` | `true` | Mandatory to avoid `0x8000` firmware DMA hang |
| Firmware ILM chunk size | `4096 B` (`EP 0x08`) | `11 × 4096 B + 1 × 260 B = 45,316 B` |
| `MT_MAC_SYS_CTRL` (idle) | `0x00000000` | Always verified after Steps 10, 11, and session teardown |
| RX Filter (passive scan) | `0x00017F93` | Clears `OTHER_BSS` & `PROMISC` bits to capture all AP beacons |
| WCID Assignments | Pairwise AP = `1`, Group = `126` | Matches Linux `STA_WCID = 1`, `GROUP_WCID(0) = 126` |
| STA HT Mode | 20 MHz only, SGI off, MCS 0–7 (`1T1R`) | Falls back `MCS7 → MCS5 → MCS3 → OFDM` on retries |
| `MT_MAX_LEN_CFG` (A-MPDU) | `0x000A3FFF` (64 KB) | Enabled when `htRatesEnabled && ampduAggregationEnabled` |
| ADDBA Window | `16` MPDUs (TID `0`, Immediate BA) | Negotiated when A-MPDU toggle is ON |
| VPN TUN MTU & MSS Clamp | TUN MTU = `1420 B`, TCP MSS = `1380 B` | IPv4 fragmentation enabled for DF=0 packets > 1420 B |
| TX / RX Queues | TX `192` (32 crit slack), RX->TUN `384`, Parse pool `48` | Prevents critical ACK/DNS/ARP eviction and RX parser stalls |
