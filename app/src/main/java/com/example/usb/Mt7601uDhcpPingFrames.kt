package com.example.usb

/**
 * Pure IEEE 802.11 / RFC 1042 (LLC-SNAP 0x0800 & 0x0806) / RFC 791 (IPv4) / RFC 768 (UDP) /
 * RFC 792 (ICMP Echo) / RFC 2131 & RFC 2132 (DHCP REQUEST, ACK/NAK, RELEASE) / RFC 826 (ARP)
 * frame builders and RX parsers for Step 16b + 16c.
 *
 * All encrypted TX MPDUs use WIV=0 (NO 8-byte IV slot in MPDU); MT7601U hardware inserts
 * the CCMP IV/EIV (from MT_WCID_IV) and 8-byte MIC when transmitting.
 *
 * Security rule: NEVER log keys, passphrases, or Packet Numbers (PN).
 */
object Mt7601uDhcpPingFrames {

    const val IP_PROTO_ICMP = 1
    const val DHCP_MSG_REQUEST = 3
    const val DHCP_MSG_ACK = 5
    const val DHCP_MSG_NAK = 6
    const val DHCP_MSG_RELEASE = 7
    const val DHCP_OPT_REQ_IP = 50
    const val DHCP_OPT_MESSAGE = 56

    const val ICMP_HDR_LEN = 8
    const val ICMP_PAYLOAD_LEN = 32
    const val ICMP_MSG_LEN = ICMP_HDR_LEN + ICMP_PAYLOAD_LEN // 40B
    const val ICMP_TYPE_ECHO_REPLY = 0
    const val ICMP_TYPE_ECHO_REQUEST = 8

    val PUBLIC_DNS_IPV4 = byteArrayOf(8, 8, 8, 8)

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

    data class DhcpReplyMatch(
        val msgType: Int, // DHCP_MSG_ACK (5) or DHCP_MSG_NAK (6)
        val isBroadcast: Boolean,
        val xid: Int,
        val leasedIp: String?,
        val serverId: String?,
        val subnetMask: String?,
        val routers: List<String>,
        val dnsServers: List<String>,
        val leaseTimeSec: Long?,
        val nakMessage: String?,
        val flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
    )

    data class RouterArpReplyMatch(
        val isBroadcast: Boolean,
        val routerMac: ByteArray,
        val routerMacString: String,
        val senderIp: String,
        val targetIp: String,
        val flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RouterArpReplyMatch) return false
            return isBroadcast == other.isBroadcast &&
                routerMac.contentEquals(other.routerMac) &&
                routerMacString == other.routerMacString &&
                senderIp == other.senderIp &&
                targetIp == other.targetIp &&
                flags == other.flags
        }

        override fun hashCode(): Int {
            var result = isBroadcast.hashCode()
            result = 31 * result + routerMac.contentHashCode()
            result = 31 * result + routerMacString.hashCode()
            result = 31 * result + senderIp.hashCode()
            result = 31 * result + targetIp.hashCode()
            result = 31 * result + flags.hashCode()
            return result
        }
    }

    data class IcmpEchoReplyMatch(
        val srcIp: String,
        val dstIp: String,
        val id: Int,
        val seq: Int,
        val ttl: Int,
        val flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
    )

    data class PostM4DhcpPingRxOutcome(
        val framesInUrb: Int,
        val dataFrameDiags: List<Mt7601uWpa2CompleteFrames.DataFrameDiag>,
        val groupM1: Mt7601uWpa2Frames.ParsedEapolKey?,
        val dhcpOffer: Mt7601uDhcpFrames.DhcpOfferMatch?,
        val dhcpAckOrNak: DhcpReplyMatch?,
        val routerArpReply: RouterArpReplyMatch?,
        val icmpEchoReply: IcmpEchoReplyMatch?,
        val mgmtDeauthReason: Int?,
    )

    /**
     * Standard RFC 1071 16-bit one's-complement Internet Checksum over [buf[offset until offset+length]].
     */
    fun computeInternetChecksum(buf: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var idx = 0
        while (idx + 1 < length) {
            val word = ((buf[offset + idx].toInt() and 0xFF) shl 8) or
                (buf[offset + idx + 1].toInt() and 0xFF)
            sum += word.toLong()
            idx += 2
        }
        if (idx < length) {
            val word = (buf[offset + idx].toInt() and 0xFF) shl 8
            sum += word.toLong()
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    fun formatMac(bytes: ByteArray, offset: Int = 0): String {
        require(offset >= 0 && offset + 6 <= bytes.size) { "MAC slice out of bounds" }
        return (0 until 6).joinToString(":") { i ->
            "%02X".format(bytes[offset + i].toInt() and 0xFF)
        }
    }

    /**
     * Builds a Protected 802.11 Data MPDU carrying DHCP REQUEST (option 53=3, 50=offeredIp, 54=serverId,
     * broadcast IP dst 255.255.255.255, flags=0).
     */
    fun buildProtectedDhcpRequestMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        xid: Int,
        offeredIpBytes: ByteArray,
        serverIdBytes: ByteArray?,
        protectedBit: Boolean = true,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(offeredIpBytes.size == 4) { "offeredIpBytes must be 4 bytes" }
        require(serverIdBytes == null || serverIdBytes.size == 4) { "serverIdBytes must be 4 bytes" }

        val udpTotalLen = Mt7601uDhcpFrames.UDP_HDR_LEN + Mt7601uDhcpFrames.DHCP_MIN_BOOTP_LEN
        val ipTotalLen = Mt7601uDhcpFrames.IPV4_HDR_LEN + udpTotalLen
        val mpdu = ByteArray(24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size + ipTotalLen)

        val fc = if (protectedBit) Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED else Mt7601uWpa2CompleteFrames.FC_DATA_TODS
        writeLe16(mpdu, 0, fc)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        BROADCAST_MAC.copyInto(mpdu, destinationOffset = 16)
        writeLe16(mpdu, 22, 0x0000)

        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, destinationOffset = 24)

        val ipOff = 24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        mpdu[ipOff + 0] = 0x45
        mpdu[ipOff + 1] = 0x00
        writeBe16(mpdu, ipOff + 2, ipTotalLen)
        writeBe16(mpdu, ipOff + 4, ((xid ushr 16) xor 0x0001) and 0xFFFF)
        writeBe16(mpdu, ipOff + 6, 0x0000)
        mpdu[ipOff + 8] = 64
        mpdu[ipOff + 9] = Mt7601uDhcpFrames.IP_PROTO_UDP.toByte()
        // src = 0.0.0.0 (+12..+15 already 0)
        BROADCAST_IPV4.copyInto(mpdu, destinationOffset = ipOff + 16)
        writeBe16(mpdu, ipOff + 10, Mt7601uDhcpFrames.computeIpv4HeaderChecksum(mpdu, ipOff))

        val udpOff = ipOff + Mt7601uDhcpFrames.IPV4_HDR_LEN
        writeBe16(mpdu, udpOff + 0, Mt7601uDhcpFrames.DHCP_CLIENT_PORT)
        writeBe16(mpdu, udpOff + 2, Mt7601uDhcpFrames.DHCP_SERVER_PORT)
        writeBe16(mpdu, udpOff + 4, udpTotalLen)
        writeBe16(mpdu, udpOff + 6, 0x0000)

        val bootpOff = udpOff + Mt7601uDhcpFrames.UDP_HDR_LEN
        mpdu[bootpOff + 0] = Mt7601uDhcpFrames.BOOTP_OP_REQUEST.toByte()
        mpdu[bootpOff + 1] = Mt7601uDhcpFrames.BOOTP_HTYPE_ETHERNET.toByte()
        mpdu[bootpOff + 2] = Mt7601uDhcpFrames.BOOTP_HLEN_ETHERNET.toByte()
        mpdu[bootpOff + 3] = 0x00
        writeBe32(mpdu, bootpOff + 4, xid)
        // flags = 0 (do NOT set broadcast flag), ciaddr = 0.0.0.0
        chipMac.copyInto(mpdu, destinationOffset = bootpOff + 28)
        Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE.copyInto(mpdu, destinationOffset = bootpOff + Mt7601uDhcpFrames.BOOTP_FIXED_LEN)

        var optPos = bootpOff + Mt7601uDhcpFrames.BOOTP_FIXED_LEN + Mt7601uDhcpFrames.BOOTP_MAGIC_COOKIE_LEN
        // Option 53: DHCP Message Type = 3 (Request)
        mpdu[optPos++] = Mt7601uDhcpFrames.DHCP_OPT_MSG_TYPE.toByte()
        mpdu[optPos++] = 1
        mpdu[optPos++] = DHCP_MSG_REQUEST.toByte()
        // Option 50: Requested IP Address
        mpdu[optPos++] = DHCP_OPT_REQ_IP.toByte()
        mpdu[optPos++] = 4
        offeredIpBytes.copyInto(mpdu, destinationOffset = optPos)
        optPos += 4
        // Option 54: Server Identifier
        if (serverIdBytes != null) {
            mpdu[optPos++] = Mt7601uDhcpFrames.DHCP_OPT_SERVER_ID.toByte()
            mpdu[optPos++] = 4
            serverIdBytes.copyInto(mpdu, destinationOffset = optPos)
            optPos += 4
        }
        // Option 55: Parameter Request List (1, 3, 6, 51, 54)
        mpdu[optPos++] = Mt7601uDhcpFrames.DHCP_OPT_PARAM_REQ_LIST.toByte()
        mpdu[optPos++] = Mt7601uDhcpFrames.PARAM_REQ_LIST_16A.size.toByte()
        Mt7601uDhcpFrames.PARAM_REQ_LIST_16A.copyInto(mpdu, destinationOffset = optPos)
        optPos += Mt7601uDhcpFrames.PARAM_REQ_LIST_16A.size
        // Option 255: End
        mpdu[optPos] = Mt7601uDhcpFrames.DHCP_OPT_END.toByte()

        return mpdu
    }

    /**
     * Builds a Protected 802.11 Data MPDU carrying best-effort DHCPRELEASE (option 53=7)
     * so we return the leased IP cleanly on teardown.
     */
    fun buildProtectedDhcpReleaseMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        dstMac: ByteArray,
        xid: Int,
        leasedIpBytes: ByteArray,
        serverIdBytes: ByteArray?,
        protectedBit: Boolean = true,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(dstMac.size == 6) { "dstMac must be 6 bytes" }
        require(leasedIpBytes.size == 4) { "leasedIpBytes must be 4 bytes" }
        require(serverIdBytes == null || serverIdBytes.size == 4) { "serverIdBytes must be 4 bytes" }

        val udpTotalLen = Mt7601uDhcpFrames.UDP_HDR_LEN + Mt7601uDhcpFrames.DHCP_MIN_BOOTP_LEN
        val ipTotalLen = Mt7601uDhcpFrames.IPV4_HDR_LEN + udpTotalLen
        val mpdu = ByteArray(24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size + ipTotalLen)

        val fc = if (protectedBit) Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED else Mt7601uWpa2CompleteFrames.FC_DATA_TODS
        writeLe16(mpdu, 0, fc)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        dstMac.copyInto(mpdu, destinationOffset = 16)
        writeLe16(mpdu, 22, 0x0000)

        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, destinationOffset = 24)

        val ipOff = 24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        val ipDst = serverIdBytes ?: BROADCAST_IPV4
        mpdu[ipOff + 0] = 0x45
        mpdu[ipOff + 1] = 0x00
        writeBe16(mpdu, ipOff + 2, ipTotalLen)
        writeBe16(mpdu, ipOff + 4, ((xid ushr 16) xor 0x0002) and 0xFFFF)
        writeBe16(mpdu, ipOff + 6, 0x0000)
        mpdu[ipOff + 8] = 64
        mpdu[ipOff + 9] = Mt7601uDhcpFrames.IP_PROTO_UDP.toByte()
        leasedIpBytes.copyInto(mpdu, destinationOffset = ipOff + 12)
        ipDst.copyInto(mpdu, destinationOffset = ipOff + 16)
        writeBe16(mpdu, ipOff + 10, Mt7601uDhcpFrames.computeIpv4HeaderChecksum(mpdu, ipOff))

        val udpOff = ipOff + Mt7601uDhcpFrames.IPV4_HDR_LEN
        writeBe16(mpdu, udpOff + 0, Mt7601uDhcpFrames.DHCP_CLIENT_PORT)
        writeBe16(mpdu, udpOff + 2, Mt7601uDhcpFrames.DHCP_SERVER_PORT)
        writeBe16(mpdu, udpOff + 4, udpTotalLen)
        writeBe16(mpdu, udpOff + 6, 0x0000)

        val bootpOff = udpOff + Mt7601uDhcpFrames.UDP_HDR_LEN
        mpdu[bootpOff + 0] = Mt7601uDhcpFrames.BOOTP_OP_REQUEST.toByte()
        mpdu[bootpOff + 1] = Mt7601uDhcpFrames.BOOTP_HTYPE_ETHERNET.toByte()
        mpdu[bootpOff + 2] = Mt7601uDhcpFrames.BOOTP_HLEN_ETHERNET.toByte()
        mpdu[bootpOff + 3] = 0x00
        writeBe32(mpdu, bootpOff + 4, xid)
        leasedIpBytes.copyInto(mpdu, destinationOffset = bootpOff + 12) // ciaddr = leasedIp
        chipMac.copyInto(mpdu, destinationOffset = bootpOff + 28)
        Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE.copyInto(mpdu, destinationOffset = bootpOff + Mt7601uDhcpFrames.BOOTP_FIXED_LEN)

        var optPos = bootpOff + Mt7601uDhcpFrames.BOOTP_FIXED_LEN + Mt7601uDhcpFrames.BOOTP_MAGIC_COOKIE_LEN
        mpdu[optPos++] = Mt7601uDhcpFrames.DHCP_OPT_MSG_TYPE.toByte()
        mpdu[optPos++] = 1
        mpdu[optPos++] = DHCP_MSG_RELEASE.toByte()
        if (serverIdBytes != null) {
            mpdu[optPos++] = Mt7601uDhcpFrames.DHCP_OPT_SERVER_ID.toByte()
            mpdu[optPos++] = 4
            serverIdBytes.copyInto(mpdu, destinationOffset = optPos)
            optPos += 4
        }
        mpdu[optPos] = Mt7601uDhcpFrames.DHCP_OPT_END.toByte()

        return mpdu
    }

    /**
     * Builds a Protected 802.11 Data MPDU carrying an ICMP Echo Request (type=8, code=0, 32-byte payload)
     * with valid RFC 791 IPv4 header checksum and RFC 1071 ICMP checksum.
     *
     * Frame layout (NO 8-byte IV slot; WIV=0):
     *   - 24B 802.11 Data: FC=0x4108 (ToDS=1 | Protected=1), A1=apBssid, A2=chipMac, A3=routerMac
     *   - 8B LLC/SNAP: AA AA 03 00 00 00 08 00 (IPv4)
     *   - 20B IPv4: src=srcIpBytes, dst=dstIpBytes, proto=1 (ICMP), TTL=64
     *   - 40B ICMP: type=8, code=0, csum, id, seq, 32B payload
     */
    fun buildProtectedIcmpEchoRequestMpdu(
        apBssid: ByteArray,
        chipMac: ByteArray,
        routerMac: ByteArray,
        srcIpBytes: ByteArray,
        dstIpBytes: ByteArray,
        id: Int,
        seq: Int,
        payloadSeed: ByteArray? = null,
        protectedBit: Boolean = true,
    ): ByteArray {
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(routerMac.size == 6) { "routerMac must be 6 bytes" }
        require(srcIpBytes.size == 4) { "srcIpBytes must be 4 bytes" }
        require(dstIpBytes.size == 4) { "dstIpBytes must be 4 bytes" }

        val ipTotalLen = Mt7601uDhcpFrames.IPV4_HDR_LEN + ICMP_MSG_LEN // 60B
        val mpdu = ByteArray(24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size + ipTotalLen) // 92B

        val fc = if (protectedBit) Mt7601uWpa2CompleteFrames.FC_DATA_TODS_PROTECTED else Mt7601uWpa2CompleteFrames.FC_DATA_TODS
        writeLe16(mpdu, 0, fc)
        writeLe16(mpdu, 2, 0x0000)
        apBssid.copyInto(mpdu, destinationOffset = 4)
        chipMac.copyInto(mpdu, destinationOffset = 10)
        routerMac.copyInto(mpdu, destinationOffset = 16)
        writeLe16(mpdu, 22, 0x0000)

        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(mpdu, destinationOffset = 24)

        val ipOff = 24 + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        mpdu[ipOff + 0] = 0x45
        mpdu[ipOff + 1] = 0x00
        writeBe16(mpdu, ipOff + 2, ipTotalLen)
        writeBe16(mpdu, ipOff + 4, (id xor seq) and 0xFFFF)
        writeBe16(mpdu, ipOff + 6, 0x0000)
        mpdu[ipOff + 8] = 64
        mpdu[ipOff + 9] = IP_PROTO_ICMP.toByte()
        srcIpBytes.copyInto(mpdu, destinationOffset = ipOff + 12)
        dstIpBytes.copyInto(mpdu, destinationOffset = ipOff + 16)
        writeBe16(mpdu, ipOff + 10, Mt7601uDhcpFrames.computeIpv4HeaderChecksum(mpdu, ipOff))

        val icmpOff = ipOff + Mt7601uDhcpFrames.IPV4_HDR_LEN
        mpdu[icmpOff + 0] = ICMP_TYPE_ECHO_REQUEST.toByte()
        mpdu[icmpOff + 1] = 0x00 // code = 0
        writeBe16(mpdu, icmpOff + 2, 0x0000) // checksum placeholder = 0
        writeBe16(mpdu, icmpOff + 4, id and 0xFFFF)
        writeBe16(mpdu, icmpOff + 6, seq and 0xFFFF)

        val payloadOff = icmpOff + ICMP_HDR_LEN
        for (i in 0 until ICMP_PAYLOAD_LEN) {
            mpdu[payloadOff + i] = if (payloadSeed != null && i < payloadSeed.size) {
                payloadSeed[i]
            } else {
                (0x61 + (i % 23)).toByte() // 'a'..'w' standard ping fill pattern
            }
        }
        val icmpCsum = computeInternetChecksum(mpdu, icmpOff, ICMP_MSG_LEN)
        writeBe16(mpdu, icmpOff + 2, icmpCsum)

        return mpdu
    }

    /**
     * Parses a post-M4 RX URB for Step 16b + 16c:
     *   - Data frame diagnostics
     *   - Optional Group Key M1
     *   - DHCP Offer (16a reuse) if [wantDhcpOffer]
     *   - DHCP ACK (5) or NAK (6) if [wantDhcpAckOrNak]
     *   - Router ARP Reply (with learned router MAC) if [wantRouterArpFromIp] != null && [clientLeasedIpBytes] != null
     *   - ICMP Echo Reply matching [wantIcmpSrcIp], [clientLeasedIpBytes], [wantIcmpId], [wantIcmpSeq]
     *   - AP Deauth/Disassoc frames
     */
    fun parsePostM4DhcpPingRxBuffer(
        buffer: ByteArray,
        length: Int,
        chipMac: ByteArray,
        apBssid: ByteArray,
        expectedXid: Int,
        wantGroupM1: Boolean = false,
        wantDhcpOffer: Boolean = false,
        wantDhcpAckOrNak: Boolean = false,
        wantRouterArpFromIp: ByteArray? = null,
        clientLeasedIpBytes: ByteArray? = null,
        wantIcmpSrcIp: ByteArray? = null,
        wantIcmpId: Int? = null,
        wantIcmpSeq: Int? = null,
        allowUnencryptedData: Boolean = false,
    ): PostM4DhcpPingRxOutcome {
        require(chipMac.size == 6) { "chipMac must be 6 bytes" }
        require(apBssid.size == 6) { "apBssid must be 6 bytes" }

        val totalLen = length.coerceIn(0, buffer.size)
        if (totalLen == 0) {
            return PostM4DhcpPingRxOutcome(0, emptyList(), null, null, null, null, null, null)
        }

        // Reuse Step 16a parser when Offer or GroupM1 is wanted, and inspect decrypted frames for 16b/16c
        var groupM1: Mt7601uWpa2Frames.ParsedEapolKey? = null
        var dhcpOffer: Mt7601uDhcpFrames.DhcpOfferMatch? = null
        if (wantGroupM1 || wantDhcpOffer) {
            val baseOutcome = Mt7601uDhcpFrames.parsePostM4DhcpRxBuffer(
                buffer = buffer,
                length = totalLen,
                chipMac = chipMac,
                apBssid = apBssid,
                expectedXid = expectedXid,
                wantGroupM1 = wantGroupM1,
                wantDhcpOffer = wantDhcpOffer,
                allowUnencryptedData = allowUnencryptedData,
            )
            groupM1 = baseOutcome.groupM1
            dhcpOffer = baseOutcome.dhcpOffer
        }

        var offset = 0
        var remaining = totalLen
        var frames = 0
        val dataFrameDiags = mutableListOf<Mt7601uWpa2CompleteFrames.DataFrameDiag>()
        var dhcpAckOrNak: DhcpReplyMatch? = null
        var routerArpReply: RouterArpReplyMatch? = null
        var icmpEchoReply: IcmpEchoReplyMatch? = null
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

                        val effectiveDecryptOk = flags.decrypt || (allowUnencryptedData && !isProtected)
                        if (isFromApTa &&
                            (isToUs || isBroadcast) &&
                            (fSubtype and 0x04) == 0 &&
                            effectiveDecryptOk &&
                            !flags.icvErr &&
                            !flags.micErr
                        ) {
                            val hdrLen = Mt7601uWpa2Frames.computeDataHdrLen(fc, fSubtype)
                            val padBytes = if (hasL2Pad) 2 else 0
                            val baseBodyOffset = mpduOffset + hdrLen + padBytes
                            val baseBodyLen = trueLen - hdrLen
                            val ivCandidateShifts = if (flags.pnLen != 0 && isProtected) intArrayOf(8, 0) else intArrayOf(0)

                            if (wantDhcpAckOrNak && dhcpAckOrNak == null) {
                                for (ivShift in ivCandidateShifts) {
                                    val match = parseDhcpAckOrNakAtOffset(
                                        buffer = buffer,
                                        bodyOffset = baseBodyOffset + ivShift,
                                        bodyLen = baseBodyLen - ivShift,
                                        mpduAvailRemaining = mpduAvail - (hdrLen + padBytes + ivShift),
                                        expectedXid = expectedXid,
                                        isBroadcast = isBroadcast,
                                        flags = flags,
                                    )
                                    if (match != null) {
                                        dhcpAckOrNak = match
                                        break
                                    }
                                }
                            }

                            if (wantRouterArpFromIp != null && clientLeasedIpBytes != null && routerArpReply == null) {
                                for (ivShift in ivCandidateShifts) {
                                    val match = parseRouterArpReplyAtOffset(
                                        buffer = buffer,
                                        bodyOffset = baseBodyOffset + ivShift,
                                        bodyLen = baseBodyLen - ivShift,
                                        mpduAvailRemaining = mpduAvail - (hdrLen + padBytes + ivShift),
                                        routerIpBytes = wantRouterArpFromIp,
                                        clientIpBytes = clientLeasedIpBytes,
                                        isBroadcast = isBroadcast,
                                        flags = flags,
                                    )
                                    if (match != null) {
                                        routerArpReply = match
                                        break
                                    }
                                }
                            }

                            if (wantIcmpSrcIp != null &&
                                clientLeasedIpBytes != null &&
                                wantIcmpId != null &&
                                wantIcmpSeq != null &&
                                isToUs &&
                                icmpEchoReply == null
                            ) {
                                for (ivShift in ivCandidateShifts) {
                                    val match = parseIcmpEchoReplyAtOffset(
                                        buffer = buffer,
                                        bodyOffset = baseBodyOffset + ivShift,
                                        bodyLen = baseBodyLen - ivShift,
                                        mpduAvailRemaining = mpduAvail - (hdrLen + padBytes + ivShift),
                                        expectedSrcIp = wantIcmpSrcIp,
                                        expectedDstIp = clientLeasedIpBytes,
                                        expectedId = wantIcmpId,
                                        expectedSeq = wantIcmpSeq,
                                        flags = flags,
                                    )
                                    if (match != null) {
                                        icmpEchoReply = match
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

        return PostM4DhcpPingRxOutcome(
            framesInUrb = frames,
            dataFrameDiags = dataFrameDiags,
            groupM1 = groupM1,
            dhcpOffer = dhcpOffer,
            dhcpAckOrNak = dhcpAckOrNak,
            routerArpReply = routerArpReply,
            icmpEchoReply = icmpEchoReply,
            mgmtDeauthReason = deauthReason,
        )
    }

    private fun parseDhcpAckOrNakAtOffset(
        buffer: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
        mpduAvailRemaining: Int,
        expectedXid: Int,
        isBroadcast: Boolean,
        flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
    ): DhcpReplyMatch? {
        val minNeeded = Mt7601uDhcpFrames.LLC_SNAP_IPV4.size +
            Mt7601uDhcpFrames.IPV4_HDR_LEN +
            Mt7601uDhcpFrames.UDP_HDR_LEN +
            Mt7601uDhcpFrames.BOOTP_FIXED_LEN +
            Mt7601uDhcpFrames.BOOTP_MAGIC_COOKIE_LEN
        val usableBodyLen = minOf(bodyLen, mpduAvailRemaining)
        if (usableBodyLen < minNeeded || bodyOffset < 0 || bodyOffset + usableBodyLen > buffer.size) {
            return null
        }

        for (i in Mt7601uDhcpFrames.LLC_SNAP_IPV4.indices) {
            if (buffer[bodyOffset + i] != Mt7601uDhcpFrames.LLC_SNAP_IPV4[i]) return null
        }

        val ipOff = bodyOffset + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        val ipAvail = usableBodyLen - Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        val verIhl = buffer[ipOff].toInt() and 0xFF
        val version = verIhl ushr 4
        val ihlBytes = (verIhl and 0x0F) * 4
        if (version != 4 || ihlBytes < Mt7601uDhcpFrames.IPV4_HDR_LEN || ihlBytes > ipAvail) return null
        if ((buffer[ipOff + 9].toInt() and 0xFF) != Mt7601uDhcpFrames.IP_PROTO_UDP) return null

        val ipTotalLen = decodeBe16(buffer, ipOff + 2)
        val ipEnd = ipOff + minOf(ipTotalLen, ipAvail)
        val udpOff = ipOff + ihlBytes
        if (udpOff + Mt7601uDhcpFrames.UDP_HDR_LEN > ipEnd) return null

        val dstPort = decodeBe16(buffer, udpOff + 2)
        val udpLen = decodeBe16(buffer, udpOff + 4)
        if (dstPort != Mt7601uDhcpFrames.DHCP_CLIENT_PORT) return null

        val bootpOff = udpOff + Mt7601uDhcpFrames.UDP_HDR_LEN
        val bootpAvail = minOf(ipEnd, udpOff + udpLen) - bootpOff
        if (bootpAvail < Mt7601uDhcpFrames.BOOTP_FIXED_LEN + Mt7601uDhcpFrames.BOOTP_MAGIC_COOKIE_LEN) return null

        if ((buffer[bootpOff + 0].toInt() and 0xFF) != Mt7601uDhcpFrames.BOOTP_OP_REPLY) return null
        val rxXid = decodeBe32Int(buffer, bootpOff + 4)
        if (rxXid != expectedXid) return null

        for (i in Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE.indices) {
            if (buffer[bootpOff + Mt7601uDhcpFrames.BOOTP_FIXED_LEN + i] != Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE[i]) {
                return null
            }
        }

        val yiaddrNonZero = !isZeroIpv4At(buffer, bootpOff + 16)
        val leasedIp = if (yiaddrNonZero) Mt7601uWpa2CompleteFrames.formatIpv4(buffer, bootpOff + 16) else null
        var msgType: Int? = null
        var serverId: String? = null
        var subnetMask: String? = null
        val routersList = mutableListOf<String>()
        val dnsList = mutableListOf<String>()
        var leaseTimeSec: Long? = null
        var nakMessage: String? = null
        var overloadFlags = 0

        fun scanOptionsRange(startPos: Int, endPos: Int) {
            var pos = startPos
            while (pos < endPos) {
                val code = buffer[pos].toInt() and 0xFF
                if (code == Mt7601uDhcpFrames.DHCP_OPT_PAD) {
                    pos++
                    continue
                }
                if (code == Mt7601uDhcpFrames.DHCP_OPT_END) break
                if (pos + 1 >= endPos) break
                val optLen = buffer[pos + 1].toInt() and 0xFF
                val dataPos = pos + 2
                if (dataPos + optLen > endPos) break

                when (code) {
                    Mt7601uDhcpFrames.DHCP_OPT_MSG_TYPE -> if (optLen >= 1) {
                        msgType = buffer[dataPos].toInt() and 0xFF
                    }
                    Mt7601uDhcpFrames.DHCP_OPT_SERVER_ID -> if (optLen >= 4 && !isZeroIpv4At(buffer, dataPos)) {
                        serverId = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos)
                    }
                    Mt7601uDhcpFrames.DHCP_OPT_SUBNET_MASK -> if (optLen >= 4 && !isZeroIpv4At(buffer, dataPos)) {
                        subnetMask = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos)
                    }
                    Mt7601uDhcpFrames.DHCP_OPT_ROUTER -> {
                        var off = 0
                        while (off + 4 <= optLen) {
                            if (!isZeroIpv4At(buffer, dataPos + off)) {
                                routersList += Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos + off)
                            }
                            off += 4
                        }
                    }
                    Mt7601uDhcpFrames.DHCP_OPT_DNS -> {
                        var off = 0
                        while (off + 4 <= optLen) {
                            // Explicitly ignore 0.0.0.0 DNS entries
                            if (!isZeroIpv4At(buffer, dataPos + off)) {
                                dnsList += Mt7601uWpa2CompleteFrames.formatIpv4(buffer, dataPos + off)
                            }
                            off += 4
                        }
                    }
                    Mt7601uDhcpFrames.DHCP_OPT_LEASE_TIME -> if (optLen >= 4) {
                        leaseTimeSec = decodeBe32Unsigned(buffer, dataPos)
                    }
                    DHCP_OPT_MESSAGE -> if (optLen > 0) {
                        nakMessage = String(buffer, dataPos, optLen, Charsets.UTF_8)
                            .filter { it in ' '..'~' }
                            .trim()
                            .ifEmpty { null }
                    }
                    Mt7601uDhcpFrames.DHCP_OPT_OVERLOAD -> if (optLen >= 1) {
                        overloadFlags = buffer[dataPos].toInt() and 0xFF
                    }
                }
                pos = dataPos + optLen
            }
        }

        val optStart = bootpOff + Mt7601uDhcpFrames.BOOTP_FIXED_LEN + Mt7601uDhcpFrames.BOOTP_MAGIC_COOKIE_LEN
        val optEnd = bootpOff + bootpAvail
        scanOptionsRange(optStart, optEnd)
        if ((overloadFlags and 0x01) != 0) {
            scanOptionsRange(bootpOff + 108, bootpOff + 236)
        }
        if ((overloadFlags and 0x02) != 0) {
            scanOptionsRange(bootpOff + 44, bootpOff + 108)
        }

        if (msgType != DHCP_MSG_ACK && msgType != DHCP_MSG_NAK) return null

        return DhcpReplyMatch(
            msgType = msgType!!,
            isBroadcast = isBroadcast,
            xid = rxXid,
            leasedIp = leasedIp,
            serverId = serverId,
            subnetMask = subnetMask,
            routers = routersList,
            dnsServers = dnsList,
            leaseTimeSec = leaseTimeSec,
            nakMessage = nakMessage,
            flags = flags,
        )
    }

    private fun parseRouterArpReplyAtOffset(
        buffer: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
        mpduAvailRemaining: Int,
        routerIpBytes: ByteArray,
        clientIpBytes: ByteArray,
        isBroadcast: Boolean,
        flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
    ): RouterArpReplyMatch? {
        val needed = Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.size + Mt7601uWpa2CompleteFrames.ARP_PAYLOAD_LEN
        if (bodyLen < needed || bodyLen > mpduAvailRemaining || bodyOffset < 0 || bodyOffset + needed > buffer.size) {
            return null
        }

        for (i in Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.indices) {
            if (buffer[bodyOffset + i] != Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP[i]) return null
        }

        val arpOff = bodyOffset + Mt7601uWpa2CompleteFrames.LLC_SNAP_ARP.size
        val htype = decodeBe16(buffer, arpOff + 0)
        val ptype = decodeBe16(buffer, arpOff + 2)
        val hlen = buffer[arpOff + 4].toInt() and 0xFF
        val plen = buffer[arpOff + 5].toInt() and 0xFF
        val oper = decodeBe16(buffer, arpOff + 6)
        if (htype != Mt7601uWpa2CompleteFrames.ARP_HTYPE_ETHERNET ||
            ptype != Mt7601uWpa2CompleteFrames.ARP_PTYPE_IPV4 ||
            hlen != 6 ||
            plen != 4 ||
            oper != Mt7601uWpa2CompleteFrames.ARP_OPER_REPLY
        ) {
            return null
        }

        val spaMatchesRouter = bytesEqual(buffer, arpOff + 14, routerIpBytes)
        val tpaMatchesClient = bytesEqual(buffer, arpOff + 24, clientIpBytes)
        if (!spaMatchesRouter || !tpaMatchesClient) return null

        val routerMac = buffer.copyOfRange(arpOff + 8, arpOff + 14)
        // Reject all-zero or broadcast sender MAC
        if (routerMac.all { it == 0.toByte() } || routerMac.all { it == 0xFF.toByte() }) return null

        return RouterArpReplyMatch(
            isBroadcast = isBroadcast,
            routerMac = routerMac,
            routerMacString = formatMac(routerMac),
            senderIp = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, arpOff + 14),
            targetIp = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, arpOff + 24),
            flags = flags,
        )
    }

    private fun parseIcmpEchoReplyAtOffset(
        buffer: ByteArray,
        bodyOffset: Int,
        bodyLen: Int,
        mpduAvailRemaining: Int,
        expectedSrcIp: ByteArray,
        expectedDstIp: ByteArray,
        expectedId: Int,
        expectedSeq: Int,
        flags: Mt7601uWpa2CompleteFrames.RxFrameFlags,
    ): IcmpEchoReplyMatch? {
        val minNeeded = Mt7601uDhcpFrames.LLC_SNAP_IPV4.size + Mt7601uDhcpFrames.IPV4_HDR_LEN + ICMP_HDR_LEN
        val usableBodyLen = minOf(bodyLen, mpduAvailRemaining)
        if (usableBodyLen < minNeeded || bodyOffset < 0 || bodyOffset + usableBodyLen > buffer.size) {
            return null
        }

        for (i in Mt7601uDhcpFrames.LLC_SNAP_IPV4.indices) {
            if (buffer[bodyOffset + i] != Mt7601uDhcpFrames.LLC_SNAP_IPV4[i]) return null
        }

        val ipOff = bodyOffset + Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        val ipAvail = usableBodyLen - Mt7601uDhcpFrames.LLC_SNAP_IPV4.size
        val verIhl = buffer[ipOff].toInt() and 0xFF
        val version = verIhl ushr 4
        val ihlBytes = (verIhl and 0x0F) * 4
        if (version != 4 || ihlBytes < Mt7601uDhcpFrames.IPV4_HDR_LEN || ihlBytes > ipAvail) return null
        if ((buffer[ipOff + 9].toInt() and 0xFF) != IP_PROTO_ICMP) return null
        if (!bytesEqual(buffer, ipOff + 12, expectedSrcIp)) return null
        if (!bytesEqual(buffer, ipOff + 16, expectedDstIp)) return null

        val ipTotalLen = decodeBe16(buffer, ipOff + 2)
        val ipEnd = ipOff + minOf(ipTotalLen, ipAvail)
        val icmpOff = ipOff + ihlBytes
        if (icmpOff + ICMP_HDR_LEN > ipEnd) return null

        val icmpType = buffer[icmpOff + 0].toInt() and 0xFF
        val icmpCode = buffer[icmpOff + 1].toInt() and 0xFF
        val icmpId = decodeBe16(buffer, icmpOff + 4)
        val icmpSeq = decodeBe16(buffer, icmpOff + 6)
        if (icmpType != ICMP_TYPE_ECHO_REPLY || icmpCode != 0) return null
        if (icmpId != (expectedId and 0xFFFF) || icmpSeq != (expectedSeq and 0xFFFF)) return null

        return IcmpEchoReplyMatch(
            srcIp = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, ipOff + 12),
            dstIp = Mt7601uWpa2CompleteFrames.formatIpv4(buffer, ipOff + 16),
            id = icmpId,
            seq = icmpSeq,
            ttl = buffer[ipOff + 8].toInt() and 0xFF,
            flags = flags,
        )
    }

    private fun isZeroIpv4At(buf: ByteArray, offset: Int): Boolean =
        offset + 4 <= buf.size &&
            buf[offset] == 0.toByte() &&
            buf[offset + 1] == 0.toByte() &&
            buf[offset + 2] == 0.toByte() &&
            buf[offset + 3] == 0.toByte()

    private fun bytesEqual(buffer: ByteArray, offset: Int, target: ByteArray): Boolean {
        if (offset < 0 || offset + target.size > buffer.size) return false
        for (i in target.indices) {
            if (buffer[offset + i] != target[i]) return false
        }
        return true
    }

    private fun macEquals(buffer: ByteArray, offset: Int, mac: ByteArray): Boolean =
        bytesEqual(buffer, offset, mac)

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
