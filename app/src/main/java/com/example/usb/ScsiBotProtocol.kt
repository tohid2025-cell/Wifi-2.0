package com.example.usb

/**
 * Pure Kotlin USB Mass Storage Bulk-Only Transport (BOT) and SCSI Command Block Wrapper (CBW)
 * / Command Status Wrapper (CSW) encoder and decoder.
 */
object ScsiBotProtocol {

    const val CBW_LENGTH = 31
    const val CSW_LENGTH = 13

    private const val CBW_SIGNATURE = 0x43425355 // "USBC" LE
    const val CSW_SIGNATURE = 0x53425355 // "USBS" LE

    data class CswResult(
        val signature: Int,
        val tag: Int,
        val dataResidue: Int,
        val status: Int,
        val rawBytes: ByteArray,
    ) {
        val isSignatureValid: Boolean get() = signature == CSW_SIGNATURE
        val isSuccess: Boolean get() = isSignatureValid && status == 0x00

        val statusLabel: String
            get() = when (status) {
                0x00 -> "Command Passed (0x00)"
                0x01 -> "Command Failed (0x01)"
                0x02 -> "Phase Error (0x02)"
                else -> "Unknown Status (0x%02X)".format(status)
            }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CswResult) return false
            return signature == other.signature &&
                tag == other.tag &&
                dataResidue == other.dataResidue &&
                status == other.status &&
                rawBytes.contentEquals(other.rawBytes)
        }

        override fun hashCode(): Int {
            var result = signature
            result = 31 * result + tag
            result = 31 * result + dataResidue
            result = 31 * result + status
            result = 31 * result + rawBytes.contentHashCode()
            return result
        }
    }

    /**
     * Builds a 31-byte BOT CBW wrapping SCSI START STOP UNIT (opcode 0x1B).
     * Default parameters create standard SCSI Eject (LoEj=1, Start=0, Immed=0).
     */
    fun buildScsiStartStopCbw(
        tag: Int = 0x00000001,
        immed: Boolean = false,
        loEj: Boolean = true,
        start: Boolean = false,
        lun: Byte = 0,
    ): ByteArray {
        val cbw = ByteArray(CBW_LENGTH)
        writeInt32LE(cbw, 0, CBW_SIGNATURE)
        writeInt32LE(cbw, 4, tag)
        writeInt32LE(cbw, 8, 0) // dCBWDataTransferLength = 0
        cbw[12] = 0x00 // bmCBWFlags
        cbw[13] = lun // bCBWLUN
        cbw[14] = 0x06 // bCBWCBLength = 6-byte SCSI CDB

        // SCSI START STOP UNIT (6): 1B [IMMED] 00 00 [LoEj|Start] 00
        cbw[15] = 0x1B
        cbw[16] = if (immed) 0x01 else 0x00
        cbw[17] = 0x00
        cbw[18] = 0x00
        val loEjBit = if (loEj) 0x02 else 0x00
        val startBit = if (start) 0x01 else 0x00
        cbw[19] = (loEjBit or startBit).toByte()
        cbw[20] = 0x00
        return cbw
    }

    /**
     * Builds a 31-byte BOT CBW wrapping any 1..16 byte SCSI CDB.
     */
    fun buildCustomScsiCbw(
        tag: Int,
        cdb: ByteArray,
        lun: Byte = 0,
        flags: Byte = 0x00,
        dataTransferLength: Int = 0,
    ): ByteArray {
        require(cdb.isNotEmpty() && cdb.size <= 16) {
            "SCSI CDB length must be 1..16 bytes, got ${cdb.size}"
        }
        val cbw = ByteArray(CBW_LENGTH)
        writeInt32LE(cbw, 0, CBW_SIGNATURE)
        writeInt32LE(cbw, 4, tag)
        writeInt32LE(cbw, 8, dataTransferLength)
        cbw[12] = flags
        cbw[13] = lun
        cbw[14] = cdb.size.toByte()
        cdb.copyInto(cbw, destinationOffset = 15)
        return cbw
    }

    fun parseCsw(buffer: ByteArray, length: Int): CswResult? {
        if (length < CSW_LENGTH || buffer.size < CSW_LENGTH) return null
        val slice = buffer.copyOfRange(0, length)
        val sig = readInt32LE(slice, 0)
        val tag = readInt32LE(slice, 4)
        val residue = readInt32LE(slice, 8)
        val status = slice[12].toInt() and 0xFF
        return CswResult(
            signature = sig,
            tag = tag,
            dataResidue = residue,
            status = status,
            rawBytes = slice,
        )
    }

    fun parseHexString(input: String): Result<ByteArray> {
        val cleaned = input
            .replace("0x", "", ignoreCase = true)
            .replace(Regex("[\\s,:-]+"), "")
        if (cleaned.isEmpty()) {
            return Result.failure(IllegalArgumentException("Hex payload is empty"))
        }
        if (cleaned.length % 2 != 0) {
            return Result.failure(
                IllegalArgumentException("Hex string must have an even number of nibbles (got ${cleaned.length})"),
            )
        }
        val bytes = ByteArray(cleaned.length / 2)
        for (i in bytes.indices) {
            val hi = cleaned[i * 2].digitToIntOrNull(16)
                ?: return Result.failure(IllegalArgumentException("Invalid hex character '${cleaned[i * 2]}'"))
            val lo = cleaned[i * 2 + 1].digitToIntOrNull(16)
                ?: return Result.failure(IllegalArgumentException("Invalid hex character '${cleaned[i * 2 + 1]}'"))
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return Result.success(bytes)
    }

    fun formatHex(bytes: ByteArray, grouped: Boolean = true): String =
        bytes.joinToString(if (grouped) " " else "") { "%02X".format(it) }

    fun describeCbwIfValid(bytes: ByteArray): String? {
        if (bytes.size != CBW_LENGTH) return null
        val sig = readInt32LE(bytes, 0)
        if (sig != CBW_SIGNATURE) return null
        val tag = readInt32LE(bytes, 4)
        val cbLen = bytes[14].toInt() and 0xFF
        val opcode = bytes[15].toInt() and 0xFF
        val cdbPreview = bytes.copyOfRange(15, (15 + cbLen).coerceAtMost(CBW_LENGTH))
        return "BOT CBW (31B) · Tag 0x%08X · CDB[%d]=%s (op 0x%02X)".format(
            tag,
            cbLen,
            formatHex(cdbPreview, grouped = true),
            opcode,
        )
    }

    val DEFAULT_PRESETS: List<SwitchMessagePreset> = listOf(
        SwitchMessagePreset(
            id = "standard_eject",
            name = "Standard SCSI Eject (LoEj=1)",
            description = "BOT CBW + START STOP UNIT (0x1B), LoEj=1, Start=0, Immed=0",
            hexPayload = formatHex(buildScsiStartStopCbw(tag = 0x00000001, immed = false, loEj = true, start = false)),
        ),
        SwitchMessagePreset(
            id = "eject_immed",
            name = "SCSI Eject Immediate (Immed=1)",
            description = "BOT CBW + START STOP UNIT (0x1B), Immed=1, LoEj=1, Start=0",
            hexPayload = formatHex(buildScsiStartStopCbw(tag = 0x00000002, immed = true, loEj = true, start = false)),
        ),
        SwitchMessagePreset(
            id = "usb_modeswitch_std",
            name = "usb_modeswitch StandardEject",
            description = "Classic usb_modeswitch CBW (Tag 0x78563412 LE: 12345678, 1B0000000200)",
            hexPayload = "55 53 42 43 12 34 56 78 00 00 00 00 00 00 06 1B 00 00 00 02 00 00 00 00 00 00 00 00 00 00 00",
        ),
        SwitchMessagePreset(
            id = "allow_removal_then_eject",
            name = "Allow Medium Removal + Eject (2-Step)",
            description = "Step 1: PREVENT ALLOW MEDIUM REMOVAL (0x1E, Prevent=0). Step 2: START STOP UNIT (LoEj=1).",
            hexPayload = formatHex(
                buildCustomScsiCbw(
                    tag = 0x00000001,
                    cdb = byteArrayOf(0x1E, 0x00, 0x00, 0x00, 0x00, 0x00),
                ),
            ),
            secondaryHexPayload = formatHex(
                buildScsiStartStopCbw(tag = 0x00000002, immed = false, loEj = true, start = false),
            ),
        ),
        SwitchMessagePreset(
            id = "tur_then_eject",
            name = "Test Unit Ready + Eject (2-Step)",
            description = "Step 1: TEST UNIT READY (0x00). Step 2: START STOP UNIT (0x1B, LoEj=1).",
            hexPayload = formatHex(
                buildCustomScsiCbw(
                    tag = 0x00000001,
                    cdb = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
                ),
            ),
            secondaryHexPayload = formatHex(
                buildScsiStartStopCbw(tag = 0x00000002, immed = false, loEj = true, start = false),
            ),
        ),
        SwitchMessagePreset(
            id = "eject_start_1",
            name = "SCSI Load/Eject (LoEj=1, Start=1)",
            description = "BOT CBW + START STOP UNIT (0x1B), LoEj=1, Start=1 (byte 4 = 0x03)",
            hexPayload = formatHex(buildScsiStartStopCbw(tag = 0x00000003, immed = false, loEj = true, start = true)),
        ),
    )

    private fun writeInt32LE(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dest[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun readInt32LE(src: ByteArray, offset: Int): Int =
        (src[offset].toInt() and 0xFF) or
            ((src[offset + 1].toInt() and 0xFF) shl 8) or
            ((src[offset + 2].toInt() and 0xFF) shl 16) or
            ((src[offset + 3].toInt() and 0xFF) shl 24)
}
