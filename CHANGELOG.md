# Changelog

All notable changes to **USB Switcher** (no-root Android MT7601U driver + `VpnService`) are documented in this file.

---

## [1.38] - 2026-12-17

### Changed — Speed & USB Stability Fix
- **Aggregation Defaults Set to OFF:** Changed `txAggregationEnabled`, `rxAggregationEnabled` (new independent setting in `SpeedDebugConfig.kt`), and `ampduAggregationEnabled` to default `false`, decoupled RX DMA aggregation (`MT_USB_DMA_CFG`) from the TX aggregation flag in `Mt7601uSessionEngine.kt`, and added an **RX USB Aggregation** switch in **Diagnostics** and **Speed Debug**.
- **Eliminated `~105 ms` Queue Latency & USB TX Fails:** Reduced `TX_QUEUE_CAPACITY` from `192` to `64` and urgent priority queue capacity from `256` to `96` (`criticalOverflowSlack = 128`) in both `Mt7601uSessionEngine.kt` and `Mt7601uVpnService.kt`, removed artificial `LockSupport.parkNanos(...)` spin/enqueue sleeps, increased async TX URB pool wait (`120 ms` -> `1200 ms`) without mixing sync `bulkTransfer()` onto the active async endpoint, and ignored shutdown URB cancellations in `usbTxFailureCount`.
- **Rate Controller Stability:** Updated `AdaptiveSessionRateController.onTxStat` (`Mt7601uSessionFrames.kt`) to ignore non-STA WCID entries (`wcid != 1`) under strict packet-ID matching, allow clean high-OFDM recovery, and cap exponential recovery backoff to 32 ACKs.

### Fixed — Speed Test Accuracy
- **Connected Dongle + VPN Gate & Binding:** `SpeedTestRunner.kt` and `DiagnosticsEngine.kt` now require an active dongle session and active `VpnService` `Network` (`Mt7601uVpnController.currentVpnNetwork()`) and bind HTTP connections directly to that VPN `Network` (`vpnNetwork.openConnection(url)`).
- **Server-Confirmed Upload Counting:** Replaced pre-flush chunked upload counting with fixed `128 KB` POST batches that flush, await `conn.responseCode`, and count bytes **only** on HTTP `200..299` responses (fixing inflated `~258 Mbps` socket-buffer readings).
- **fast.com Cross-Check:** Added **Open fast.com** buttons on **Home** (`HomeSpeedCard`) and **Speed Debug**.

### Added — Bundled Firmware & License
- Bundled `mt7601u.bin` (`45,412` B) and `LICENCE.ralink-a-mediatek-company-firmware` inside `app/src/main/assets/`.
- Added `Mt7601uFirmwareStorage.loadBundledOrCachedFirmware()` and `loadBundledLicenseText()` in `Mt7601uFirmwareManager.kt` and wired startup/runtime firmware checks in `UsbSwitcherViewModel.kt` so no manual download is required.

### Changed — UI Cleanup & Unified Dark Theme
- Enforced a consistent dark Material 3 palette across `Theme.kt`, `res/values/themes.xml`, and `MainActivity.kt` (`SystemBarStyle.dark`).
- Added `StartupInitScreen` (`HomeAndStartupUi.kt`) where each real startup initialization step (`USB Host & Device Scan`, `MT7601U Firmware & License`, `Encrypted Vault & Preferences`, `Driver & Tunnel Readiness`) slides up with spinner -> green check or red error + **Retry**, then transitions automatically to **Home**.
- Simplified top-level navigation to **Home** (status, Wi-Fi list, password, Connect/Disconnect, live speed + speed test + fast.com) and **Advanced** (Controls & Logs, Diagnostics, Speed Debug, Dongle Info, Apps Firewall, Settings).

### Version & Docs
- Bumped `versionCode` to `39` and `versionName` to `"1.38"` in `app/build.gradle.kts`.
- Updated `README.md`, `CHANGELOG.md`, and `ExampleRobolectricTest.kt`.

---

## [1.37] - Baseline Imported from `Wifi-`
- Added 802.11n A-MPDU / Block Ack (`ADDBA`/`DELBA`) support, unmetered VPN capabilities, RFC 4443 ICMPv6 fail-fast, Channel 1–13 active scan, Open Wi-Fi one-tap connect, and per-connection diagnostics counters.
- Legacy pre-rebase `v1.34` history from `Wifi-2.0` preserved on git branch `old-v1.34`.
