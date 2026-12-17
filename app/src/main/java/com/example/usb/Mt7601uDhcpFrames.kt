package com.example.usb

/**
 * Pure IEEE 802.11 / RFC 1042 (LLC-SNAP 0x0800) / RFC 791 (IPv4) / RFC 768 (UDP) /
 * RFC 2131 & RFC 2132 (DHCP DISCOVER & OFFER) builders and RX parsers for Step 16a.
 *
 * Step 16a uses WIV=0 so MT7601U hardware inserts the 8-byte CCMP IV/EIV (from MT_WCID_IV)
 * and 8-byte MIC when transmitting the Protected Data frame (no 8-byte IV slot in TX MPDU).
 *
 * Security rule: NEVER log keys, passphrases, or Packet Numbers (PN).
 */
object Mt7601uDhcpFrames {

    val LLC_SNAP_IPV4 = byteArrayOf(
        0xAA.toByte(),
        0xAA.toByte(),
        0x03,
        0x00,
        0x00,
        0x00,
        0x08,
        0x00,
    )

    val DHCP_MAGIC_COOKIE = byteArrayOf(
        0x63,
        0x82.toByte(),
        0x53,
        0x63,
    )

    private val BROADCAST_MAC = byteArrayOf(
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
    )

    private val BROADCAST_IPV4 = byteArrayOf(
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
        0xFF.toByte(),
    )

    const val IPV4_HDR_LEN = 20
    const val UDP_HDR_LEN = 8
    const val IP_PROTO_UDP = 17
    const val DHCP_CLIENT_PORT = 68
    const val DHCP_SERVER_PORT = 67
    const val BOOTP_OP_REQUEST = 1
    const val BOOTP_OP_REPLY = 2
    const val BOOTP_HTYPE_ETHERNET = 1
    const val BOOTP_HLEN_ETHERNET = 6
    const val BOOTP_FIXED_LEN = 236
    const val BOOTP_MAGIC_COOKIE_LEN = 4
    const val DHCP_MIN_BOOTP_LEN = 300

    const val DHCP_OPT_PAD = 0
    const val DHCP_OPT_SUBNET_MASK = 1
    const val DHCP_OPT_ROUTER = 3
    const val DHCP_OPT_DNS = 6
    const val DHCP_OPT_LEASE_TIME = 51
    const val DHCP_OPT_OVERLOAD = 52
    const val DHCP_OPT_MSG_TYPE = 53
    const val DHCP_OPT_SERVER_ID = 54
    const val DHCP_OPT_PARAM_REQ_LIST = 55
    const val DHCP_OPT_END = 255

    const val DHCP_MSG_DISCOVER = 1
    const val DHCP_MSG_OFFER = 2

    val PARAM_REQ_LIST_16A = byteArrayOf(1, 3, 6, 51, 54)

    data class DhcpOfferMatch(
        val isBroadcast: Boolean,
        val xid: Int,
        val offeredIp: String,
        val serverId: String?,
        val subnetMask: String?,
        val routers: String?,
        val dnsServers: String?,
        val leaseTimeSec: Long?,
        val flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
    )

    data class PostM4DhcpRxOutcome(
        val framesInUrb: Int,
        val dataFrameDiags: List<Mt7601uWpa2CompleteFrames.DataFrameDiag>,
        val groupM1: Mt7601uWpa2Frames.ParsedEapolKey?,
        val dhcpOffer: DhcpOfferMatch?,
        val mgmtDeauthReason: Int?,
    )

    /**
     * Computes standard RFC 791 IPv4 16-bit one's-complement header checksum.
     */
    fun computeIpv4HeaderChecksum(buf: ByteArray, ipOff: Int, ihlBytes: Int = IPV4_HDR_LEN): Int {
        var sum = 0L
        var idx = 0
        while (idx < ihlBytes) {
            // Skip checksum field bytes (+10..+11) when computing
            val word = if (idx == 10) {
                0
            } else {
                ((buf[ipOff + idx].toInt() and 0xFF) shl 8) or (buf[ipOff + idx + 1].toInt() and 0xFF)
            }
            sum += word.toLong()
            idx += 2
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    /**
     * Builds a Protected 802.11 Data MPDU carrying a DHCP DISCOVER packet (NO 8B IV slot; WIV=0):
     *   - 24B 802.11 Data: FC=0x4108 (ToDS=1 | Protected=1), A1=apBssid, A2=chipMac, A3=FF:FF:FF:FF:FF:FF
     *   - 8B LLC/SNAP: AA AA 03 00 00 00 08 00 (IPv4)
     *   - 20B IPv4: src=0.0.0.0, dst=255.255.255.255, proto=17 (UDP), RFC 791 checksum
     *   - 8B UDP: srcPort=68, dstPort=67, checksum=0
     *   - 300B BOOTP/DHCP: op=1, htype=1, hlen=6, xid, flags=0 (no broadcast bit), chaddr=chipMac,
     *       magic=63 82 53 63, opt 53=1 (Discover), opt 55=(1,3,6,51,54), opt 255, zero-padded to 300B.
     */
    fun buildProtectedDhcpDiscoverMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        xid: Int,
        protectedBit: Boolean = true,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }

        val udpTotalLen = UDP_HDR_LEN + DHCP_MIN_BOOTP_LEN
        val ipTotalLen = IPV4_HDR_LEN + udpTotalLen
        val mpdu = ByteArray(24 + LLC_SNAP_IPV4.size + ipTotalLen)

        // 802.11 MAC Header (24B): ToDS=1, optional Protected=1, Type=Data
        val fc = if (protectedBit) Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED else Mt7601uWpa2CompleteFrames.FC_DATA_TODS
        writeLe16(mpdu, 0, fc)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4)      // A1 = BSSID
        chipMac.copyInto(mpdu, destinationOffset = 10)     // A2 = our MAC
        BROADCAST_MAC.copyInto(mpdu, destinationOffset = 16) // A3 = ff:ff:ff:ff:ff:ff
        writeLe16(mpdu, 22, 0x0000)

        // LLC/SNAP (8B)
        LLC_SNAP_IPV4.copyInto(mpdu, destinationOffset = 24)

        // IPv4 Header (20B)
        val ipOff = 24 + LLC_SNAP_IPV4.size
        mpdu[ipOff + 0] = 0x45 // Version 4, IHL 5 (20B)
        mpdu[ipOff + 1] = 0x00
        writeBe16(mpdu, ipOff + 2, ipTotalLen)
        writeBe16(mpdu, ipOff + 4, (xid ushr 16) and 0xFFFF)
        writeBe16(mpdu, ipOff + 6, 0x0000)
        mpdu[ipOff + 8] = 64 // TTL = 64
        mpdu[ipOff + 9] = IP_PROTO_UDP.toByte()
        // src = 0.0.0.0 (+12..+15 already 0)
        BROADCAST_IPV4.copyInto(mpdu, destinationOffset = ipOff + 16) // dst = 255.255.255.255
        val ipChecksum = computeIpv4HeaderChecksum(mpdu, ipOff, IPV4_HDR_LEN)
        writeBe16(mpdu, ipOff + 10, ipChecksum)

        // UDP Header (8B)
        val udpOff = ipOff + IPV4_HDR_LEN
        writeBe16(mpdu, udpOff + 0, DHCP_CLIENT_PORT) // 68
        writeBe16(mpdu, udpOff + 2, DHCP_SERVER_PORT) // 67
        writeBe16(mpdu, udpOff + 4, udpTotalLen)
        writeBe16(mpdu, udpOff + 6, 0x0000) // checksum = 0

        // BOOTP + DHCP Payload (300B)
        val bootpOff = udpOff + UDP_HDR_LEN
        mpdu[bootpOff + 0] = BOOTP_OP_REQUEST.toByte()
        mpdu[bootpOff + 1] = BOOTP_HTYPE_ETHERNET.toByte()
        mpdu[bootpOff + 2] = BOOTP_HLEN_ETHERNET.toByte()
        mpdu[bootpOff + 3] = 0x00 // hops
        writeBe32(mpdu, bootpOff + 4, xid)
        // secs (+8..+9) = 0, flags (+10..+11) = 0 (do NOT set broadcast flag!)
        // ciaddr/yiaddr/siaddr/giaddr (+12..+27) = 0
        chipMac.copyInto(mpdu, destinationOffset = bootpOff + 28) // chaddr[0..5] = our MAC
        DHCP_MAGIC_COOKIE.copyInto(mpdu, destinationOffset = bootpOff + BOOTP_FIXED_LEN)

        var optPos = bootpOff + BOOTP_FIXED_LEN + BOOTP_MAGIC_COOKIE_LEN
        // Option 53: DHCP Message Type = 1 (Discover)
        mpdu[optPos++] = DHCP_OPT_MSG_TYPE.toByte()
        mpdu[optPos++] = 1
        mpdu[optPos++] = DHCP_MSG_DISCOVER.toByte()
        // Option 55: Parameter Request List (1, 3, 6, 51, 54)
        mpdu[optPos++] = DHCP_OPT_PARAM_REQ_LIST.toByte()
        mpdu[optPos++] = PARAM_REQ_LIST_16A.size.toByte()
        PARAM_REQ_LIST_16A.copyInto(mpdu, destinationOffset = optPos)
        optPos += PARAM_REQ_LIST_16A.size
        // Option 255: End
        mpdu[optPos] = DHCP_OPT_END.toByte()

        return mpdu
    }

    /**
     * Parses a post-M4 RX URB during Step 16a for:
     *   1. All Data frame diagnostics (length, DECRYPT, ICVERR, MICERR, PN_LEN, Protected, 24B header hex).
     *   2. Optional Group Key M1.
     *   3. DHCP OFFER (UDP dstPort=68, xid matches, option 53=2) on DECRYPT=1, ICVERR=0, MICERR=0 frames.
     *   4. AP Deauth/Disassoc frames.
     */
    fun parsePostM4DhcpRxBuffer(
        buffer: ByteArray,
        length: Int,
        chipMac: ByteArray,
        apBssid: ByteArray,
        expectedXid: Int,
        wantGroupM1: Boolean,
        wantDhcpOffer: Boolean,
        allowUnencryptedData: Boolean = false,
    ): PostM4DhcpRxOutcome {
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }

        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) {
            return PostM4DhcpRxOutcome(0, emptyList(), null, null, null)
        }

        var offset = 0
        var remaining = totalLen
        var frames = 0
        val dataFrameDiags = mutableListOf<Mt7601uWpa2CompleteFrames.DataFrameDiag>()
        var groupM1: Mt7601uWpa2Frames.ParsedEapolKey? = null
        var dhcpOffer: DhcpOfferMatch? = null
        var deauthReason: Int? = null

        while (remaining >= Mt7601uPassiveScanner.MT_RX_MIN_SEG_LEN) {
            val dmaLen = Mt7601uProtocol.decodeLe16(buffer, offset)
            if (dmaLen == 0 ||
                (dmaLen and 0x03) != 0 ||
                dmaLen < Mt7601uPassiveScanner.MT_RX_MIN_SEG_LEN ||
                dmaLen + Mt7601uPassiveScanner.MT_DMA_HDRS > remaining
            ) {
                break
            }

            val segLen = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
            val fceInfo = Mt7601uProtocol.decodeLe32(
                buffer,
                offset + segLen - Mt7601uPassiveScanner.MT_FCE_INFO_LEN,
            )
            val pktType = (fceInfo ushr Mt7601uPassiveScanner.MT_RXD_INFO_TYPE_SHIFT) and
                Mt7601uPassiveScanner.MT_RXD_INFO_TYPE_MASK

            if (pktType == Mt7601uPassiveScanner.DMA_PACKET) {
                frames++
                val rxwiOffset = offset + Mt7601uPassiveScanner.MT_DMA_HDR_LEN
                val rxinfo = Mt7601uProtocol.decodeLe32(buffer, rxwiOffset + 0)
                val ctl = Mt7601uProtocol.decodeLe32(buffer, rxwiOffset + 4)
                val trueLen = (ctl ushr Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT) and
                    Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK
                val mpduOffset = rxwiOffset + Mt7601uPassiveScanner.MT_RXWI_SIZE
                val mpduAvail = segLen - Mt7601uPassiveScanner.MT_DMA_HDR_LEN -
                    Mt7601uPassiveScanner.MT_RXWI_SIZE - Mt7601uPassiveScanner.MT_FCE_INFO_LEN

                if ((rxinfo and Mt7601uPassiveScanner.MT_RXINFO_CRCERR) == 0 &&
                    trueLen in 24..mpduAvail &&
                    mpduOffset + 24 <= buffer.size
                ) {
                    val fc = Mt7601uProtocol.decodeLe16(buffer, mpduOffset)
                    val fType = (fc ushr 2) and 0x03
                    val fSubtype = (fc ushr 4) and 0x0F
                    val hasL2Pad = (rxinfo and Mt7601uPassiveScanner.MT_RXINFO_L2PAD) != 0
                    val isToUs = macEquals(buffer, mpduOffset + 4, chipMac)
                    val isBroadcast = macEquals(buffer, mpduOffset + 4, BROADCAST_MAC)
                    val isFromApTa = macEquals(buffer, mpduOffset + 10, apBssid)

                    if (fType == Mt7601uWpa2Frames.IEEE80211_FTYPE_MGMT &&
                        isToUs &&
                        (isFromApTa || macEquals(buffer, mpduOffset + 16, apBssid)) &&
                        (fSubtype == Mt7601uWpa2Frames.IEEE80211_STYPE_DEAUTH || fSubtype == Mt7601uWpa2Frames.IEEE80211_STYPE_DISASSOC)
                    ) {
                        val hdrLen = 24 + if ((fc and 0x8000) != 0) 4 else 0
                        val padBytes = if (hasL2Pad) 2 else 0
                        val bodyOffset = mpduOffset + hdrLen + padBytes
                        val bodyLen = trueLen - hdrLen
                        if (bodyLen >= 2 && bodyOffset + 2 <= buffer.size && deauthReason == null) {
                            deauthReason = Mt7601uProtocol.decodeLe16(buffer, bodyOffset)
                        }
                    } else if (fType == Mt7601uWpa2Frames.IEEE80211_FTYPE_DATA) {
                        val flags = Mt7601uWpa2CompleteFrames.decodeRxFlags(rxinfo, trueLen)
                        val isProtected = (fc and Mt7601uWpa2CompleteFrames.FC_PROTECTED_BIT) != 0
                        val hdr24Hex = Mt7601uWpa2CompleteFrames.formatHexBytes(buffer, mpduOffset, mpduOffset + 24)
                        dataFrameDiags += Mt7601uWpa2CompleteFrames.DataFrameDiag(
                            flags = flags,
                            isProtected = isProtected,
                            header24Hex = hdr24Hex,
                        )

                        if (isFromApTa &&
                            (isToUs || isBroadcast) &&
                            (fSubtype and 0x04) == 0
                        ) {
                            val hdrLen = Mt7601uWpa2Frames.computeDataHdrLen(fc, fSubtype)
                            val padBytes = if (hasL2Pad) 2 else 0
                            val baseBodyOffset = mpduOffset + hdrLen + padBytes
                            val baseBodyLen = trueLen - hdrLen
                            val ivCandidateShifts = if (flags.pnLen != 0 && isProtected) intArrayOf(8, 0) else intArrayOf(0)

                            if (wantGroupM1 && isToUs && groupM1 == null && !flags.icvErr && !flags.micErr) {
                                for (ivShift in ivCandidateShifts) {
                                    val parsed = parseEapolAtOffset(
                                        buffer = buffer,
                                        bodyOffset = baseBodyOffset + ivShift,
                                        bodyLen = baseBodyLen - ivShift,
                                        mpduAvailRemaining = mpduAvail - (hdrLen + padBytes + ivShift),
                                    )
                                    if (parsed != null) {
                                        if (Mt7601uWpa2CompleteFrames.isGroupKeyMessage1(parsed)) {
                                            groupM1 = parsed
                                            break
                                        } else {
                                            parsed.zeroSensitive()
                                        }
                                    }
                                }
                            }

                            val effectiveDecryptOk = flags.decrypt || (allowUnencryptedData && !isProtected)
                            if (wantDhcpOffer &&
                                dhcpOffer == null &&
                                effectiveDecryptOk &&
                                !flags.icvErr &&
                                !flags.micErr
                            ) {
                                for (ivShift in ivCandidateShifts) {
                                    val matched = parseDhcpOfferAtOffset(
                                        buffer = buffer,
                                        bodyOffset = baseBodyOffset + ivShift,
                                        bodyLen = baseBodyLen - ivShift,
                                        mpduAvailRemaining = mpduAvail - (hdrLen + padBytes + ivShift),
                                        expectedXid = expectedXid,
                                        isBroadcast = isBroadcast,
                                        flags = flags,
                                    )
                                    if (matched != null) {
                                        dhcpOffer = matched
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }

            offset += segLen
            remaining -= segLen
        }

        return PostM4DhcpRxOutcome(
            framesInUrb = frames,
            dataFrameDiags = dataFrameDiags,
            groupM1 = groupM1,
            dhcpOffer = dhcpOffer,
            mgmtDeauthReason = deauthReason,
        )
    }

    private fun parseDhcpOfferAtOffset(
        buffer: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
        mpduAvailRemaining: Int,
        expectedXid: Int,
        isBroadcast: Boolean,
        flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
    ): DhcpOfferMatch? {
        val minNeeded = LLC_SNAP_IPV4.size + IPV4_HDR_LEN + UDP_HDR_LEN + BOOTP_FIXED_LEN + BOOTP_MAGIC_COOKIE_LEN
        val usableBodyLen = minOf(bodyLen, mpduAvailRemaining)
        if (usableBodyLen < minNeeded || bodyOffset < 0 || bodyOffset + usableBodyLen > buffer.size) {
            return null
        }

        for (i in LLC_SNAP_IPV4.indices) {
            if (buffer[bodyOffset + i] != LLC_SNAP_IPV4[i]) return null
        }

        val ipOff = bodyOffset + LLC_SNAP_IPV4.size
        val ipAvail = usableBodyLen - LLC_SNAP_IPV4.size
        if (ipAvail < IPV4_HDR_LEN + UDP_HDR_LEN + BOOTP_FIXED_LEN + BOOTP_MAGIC_COOKIE_LEN) return null

        val verIhl = buffer[ipOff].toInt() and 0xFF
        val version = verIhl ushr 4
        val ihlBytes = (verIhl and 0x0F) * 4
        if (version != 4 || ihlBytes < IPV4_HDR_LEN || ihlBytes > ipAvail) return null
        if ((buffer[ipOff + 9].toInt() and 0xFF) != IP_PROTO_UDP) return null

        val ipTotalLen = decodeBe16(buffer, ipOff + 2)
        val ipEnd = ipOff + minOf(ipTotalLen, ipAvail)
        val udpOff = ipOff + ihlBytes
        if (udpOff + UDP_HDR_LEN > ipEnd) return null

        val dstPort = decodeBe16(buffer, udpOff + 2)
        val udpLen = decodeBe16(buffer, udpOff + 4)
        if (dstPort != DHCP_CLIENT_PORT) return null

        val bootpOff = udpOff + UDP_HDR_LEN
        val bootpAvail = minOf(ipEnd, udpOff + udpLen) - bootpOff
        if (bootpAvail < BOOTP_FIXED_LEN + BOOTP_MAGIC_COOKIE_LEN) return null

        val op = buffer[bootpOff + 0].toInt() and 0xFF
        if (op != BOOTP_OP_REPLY) return null

        val rxXid = decodeBe32Int(buffer, bootpOff + 4)
        if (rxXid != expectedXid) return null

        for (i in DHCP_MAGIC_COOKIE.indices) {
            if (buffer[bootpOff + BOOTP_FIXED_LEN + i] != DHCP_MAGIC_COOKIE[i]) return null
        }

        val offeredIp = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, bootpOff + 16)
        var msgType: Int? = null
        var serverId: String? = null
        var subnetMask: String? = null
        val routersList = mutableListOf<String>()
        val dnsList = mutableListOf<String>()
        var leaseTimeSec: Long? = null
        var overloadFlags = 0

        fun scanOptionsRange(startPos: Int, endPos: Int) {
            var pos = startPos
            while (pos < endPos) {
                val code = buffer[pos].toInt() and 0xFF
                if (code == DHCP_OPT_PAD) {
                    pos++
                    continue
                }
                if (code == DHCP_OPT_END) break
                if (pos + 1 >= endPos) break
                val optLen = buffer[pos + 1].toInt() and 0xFF
                val dataPos = pos + 2
                if (dataPos + optLen > endPos) break

                when (code) {
                    DHCP_OPT_MSG_TYPE -> if (optLen >= 1) {
                        msgType = buffer[dataPos].toInt() and 0xFF
                    }
                    DHCP_OPT_SERVER_ID -> if (optLen >= 4) {
                        serverId = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos)
                    }
                    DHCP_OPT_SUBNET_MASK -> if (optLen >= 4) {
                        subnetMask = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos)
                    }
                    DHCP_OPT_ROUTER -> {
                        var off = 0
                        while (off + 4 <= optLen) {
                            routersList += Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos + off)
                            off += 4
                        }
                    }
                    DHCP_OPT_DNS -> {
                        var off = 0
                        while (off + 4 <= optLen) {
                            dnsList += Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos + off)
                            off += 4
                        }
                    }
                    DHCP_OPT_LEASE_TIME -> if (optLen >= 4) {
                        leaseTimeSec = decodeBe32Unsigned(buffer, dataPos)
                    }
                    DHCP_OPT_OVERLOAD -> if (optLen >= 1) {
                        overloadFlags = buffer[dataPos].toInt() and 0xFF
                    }
                }
                pos = dataPos + optLen
            }
        }

        val optStart = bootpOff + BOOTP_FIXED_LEN + BOOTP_MAGIC_COOKIE_LEN
        val optEnd = bootpOff + bootpAvail
        scanOptionsRange(optStart, optEnd)
        if ((overloadFlags and 0x01) != 0) {
            scanOptionsRange(bootpOff + 108, bootpOff + 236)
        }
        if ((overloadFlags and 0x02) != 0) {
            scanOptionsRange(bootpOff + 44, bootpOff + 108)
        }

        if (msgType != DHCP_MSG_OFFER) return null

        return DhcpOfferMatch(
            isBroadcast = isBroadcast,
            xid = rxXid,
            offeredIp = offeredIp,
            serverId = serverId,
            subnetMask = subnetMask,
            routers = routersList.takeIf { it.isNotEmpty() }?.joinToString(", "),
            dnsServers = dnsList.takeIf { it.isNotEmpty() }?.joinToString(", "),
            leaseTimeSec = leaseTimeSec,
            flags = flags,
        )
    }

    private fun parseEapolAtOffset(
        buffer: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
        mpduAvailRemaining: Int,
    ): Mt7601uWpa2Frames.ParsedEapolKey? {
        if (bodyLen < Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size + 4 + Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN) return null
        if (bodyLen > mpduAvailRemaining || bodyOffset < 0 || bodyOffset + bodyLen > buffer.size) return null

        for (i in Mt7601uWpa2Frames.LLC_SNAP_EAPOL.indices) {
            if (buffer[bodyOffset + i] != Mt7601uWpa2Frames.LLC_SNAP_EAPOL[i]) return null
        }

        val eapolOffset = bodyOffset + Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size
        val eapolAvail = bodyLen - Mt7601uWpa2Frames.LLC_SNAP_EAPOL.size
        val eapolVersion = buffer[eapolOffset].toInt() and 0xFF
        val eapolType = buffer[eapolOffset + 1].toInt() and 0xFF
        val eapolBodyLen = decodeBe16(buffer, eapolOffset + 2)
        if (eapolType != Mt7601uWpa2Frames.EAPOL_TYPE_KEY ||
            eapolBodyLen < Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN
        ) {
            return null
        }
        val totalEapolLen = 4 + eapolBodyLen
        if (totalEapolLen > eapolAvail || eapolOffset + totalEapolLen > buffer.size) return null

        val rawEapol = buffer.copyOfRange(eapolOffset, eapolOffset + totalEapolLen)
        val descType = rawEapol[4].toInt() and 0xFF
        val keyInfo = decodeBe16(rawEapol, 5)
        val keyLength = decodeBe16(rawEapol, 7)
        val replay = rawEapol.copyOfRange(
            Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_OFFSET,
            Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_OFFSET + Mt7601uWpa2Frames.EAPOL_KEY_REPLAY_LEN,
        )
        val nonce = rawEapol.copyOfRange(
            Mt7601uWpa2Frames.EAPOL_KEY_NONCE_OFFSET,
            Mt7601uWpa2Frames.EAPOL_KEY_NONCE_OFFSET + Mt7601uWpa2Frames.EAPOL_KEY_NONCE_LEN,
        )
        val mic = rawEapol.copyOfRange(
            Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET,
            Mt7601uWpa2Frames.EAPOL_KEY_MIC_OFFSET + Mt7601uWpa2Frames.EAPOL_KEY_MIC_LEN,
        )
        val keyDataLen = decodeBe16(rawEapol, Mt7601uWpa2Frames.EAPOL_KEY_DATA_LEN_OFFSET)
        if (Mt7601uWpa2Frames.EAPOL_KEY_BODY_FIXED_LEN + keyDataLen > eapolBodyLen) {
            nonce.fill(0)
            mic.fill(0)
            rawEapol.fill(0)
            return null
        }

        return Mt7601uWpa2Frames.ParsedEapolKey(
            eapolVersion = eapolVersion,
            eapolType = eapolType,
            bodyLength = eapolBodyLen,
            descriptorType = descType,
            keyInfo = keyInfo,
            keyLength = keyLength,
            replayCounter = replay,
            keyNonce = nonce,
            keyMic = mic,
            keyDataLength = keyDataLen,
            rawEapolBytes = rawEapol,
        )
    }

    private fun macEquals(buffer: ByteArray, offset: Int, mac: ByteArray): Boolean {
        if (offset < 0 || offset + 6 > buffer.size) return false
        for (i in 0 until 6) {
            if (buffer[offset + i] != mac[i]) return false
        }
        return true
    }

    private fun decodeBe16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun decodeBe32Int(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun decodeBe32Unsigned(buf: ByteArray, offset: Int): Long =
        decodeBe32Int(buf, offset).toLong() and 0xFFFFFFFFL

    private fun writeBe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeBe32(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = ((value ushr 24) and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 3] = (value and 0xFF).toByte()
    }

    private fun writeLe16(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}
