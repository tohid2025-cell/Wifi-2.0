# MT7601U Known-Good Firmware Loader Baseline

## Verified Working Result
- **Target device:** MediaTek MT7601U (`148F:7601`, `MT_MAC_CSR0 = 0x76010500`) over Android USB OTG (no root)
- **Firmware file:** `mt7601u.bin` (`45,412 B` total: `32 B` header + `45,380 B` ILM [`64 B` IVB + `45,316 B` code] + `0 B` DLM)
- **Frozen implementation:** `app/src/main/java/com/example/usb/FirmwareLoaderKnownGood.kt` (**DO NOT MODIFY**)

## Working Settings (Permanent Defaults)
- **Skip `vendor_reset` (`MT_VEND_DEV_MODE_RESET` `wValue=0x0001`):** `ON` (`true`)
- **DMA chunk payload size:** `4096 B` (`0x1000`)
- **Bulk OUT transport:** Synchronous `UsbDeviceConnection.bulkTransfer` (`UsbRequest URB = OFF`)

## Verified Upload Details
1. **Power-on & `mcu.c` register sequence:** `mt7601u_chip_onoff(true, false)`, `wait_asic_ready`, `MT_USB_DMA_CFG`, FCE/PBF/PSE setup (with `vendor_reset` skipped).
2. **ILM Segment Upload (`0x00000040`):** All **12 ILM chunks** (`11 x 4096 B` + last chunk **`260 B`** = `45,316 B`) were sent on `ep 0x08` and ACKed via `MT_MCU_COM_REG1 (0x0734)` `BIT(31)`.
3. **IVB Send:** `64 B` IVB sent via `MT_VEND_DEV_MODE` (`bRequest = 0x01`), `wValue = 0x0012`.
4. **Firmware Running Confirmed:** Polling `MT_MCU_COM_REG0 (0x0730)` returned **`0x00000001`** (`firmware_running == true`).

## Root-Cause Finding (`vendor_reset` Hang Near `0x8000`)
- Sending `mt7601u_vendor_reset` (`MT_VEND_DEV_MODE`, `wValue = 0x0001`) during Step 3.3 caused the MT7601U chip/EP0 to hang (`ret = -1`) as soon as firmware DMA writes approached/crossed `dst = 0x00008000`.
- Skipping `MT_VEND_DEV_MODE_RESET` eliminated the `0x8000` hang completely and allowed all 12 ILM chunks, the `0x0012` IVB, and `MT_MCU_COM_REG0 == 0x00000001` to succeed.

## Future Development Rules
- Any new feature/step (EEPROM read, MAC read, Wi-Fi scan, connect, etc.) must be written in **new files** and must call `FirmwareLoaderKnownGood` without editing `FirmwareLoaderKnownGood.kt`.

## How to Restore if Something Breaks
1. Restore `app/src/main/java/com/example/usb/FirmwareLoaderKnownGood.kt` cleanly from version control (or copy `FirmwareLoaderKnownGood.kt` back verbatim) with its default settings (`skipVendorReset = true`, `chunkPayloadBytes = 4096`).
2. Ensure Step 3 upload and `Check running` delegate directly to `FirmwareLoaderKnownGood.loadFirmware(...)` and `FirmwareLoaderKnownGood.checkFirmwareRunning(...)`.
