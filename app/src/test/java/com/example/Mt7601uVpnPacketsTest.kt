package com.example

import com.example.usb.LogEntry
import com.example.usb.LogLevel
import com.example.usb.Mt7601uDhcpFrames
import com.example.usb.Mt7601uPassiveScanner
import com.example.usb.Mt7601uProtocol
import com.example.usb.Mt7601uSessionFrames
import com.example.usb.Mt7601uSessionResult
import com.example.usb.Mt7601uVpnPackets
import com.example.usb.Mt7601uVpnResult
import com.example.usb.Mt7601uWpa2CompleteFrames
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uVpnPacketsTest {

    private val apBssid = byteArrayOf(0x70, 0x4F, 0x57, 0x55, 0x6E, 0x88.toByte())
    private val chipMac = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55)
    private val routerMac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
    private val peerMac = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte())
    private val ourIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 105)
    private val routerIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 1)
    private val onSubnetPeerIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 50)
    private val offSubnetIp = byteArrayOf(8, 8, 8, 8)
    private val mask24 = byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 0)

    @Test
    fun `prefixLengthFromSubnetMask computes valid prefixes and defaults to 24 on invalid`() {
        assertEquals(24, Mt7601uVpnPackets.prefixLengthFromSubnetMask(byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 0)))
        assertEquals(16, Mt7601uVpnPackets.prefixLengthFromSubnetMask(byteArrayOf(255.toByte(), 255.toByte(), 0, 0)))
        assertEquals(25, Mt7601uVpnPackets.prefixLengthFromSubnetMask(byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 128.toByte())))
        assertEquals(24, Mt7601uVpnPackets.prefixLengthFromSubnetMask(null))
        assertEquals(24, Mt7601uVpnPackets.prefixLengthFromSubnetMask(byteArrayOf(255.toByte(), 0, 255.toByte(), 0)))
        assertEquals(24, Mt7601uVpnPackets.prefixLengthFromSubnetMask(byteArrayOf(0, 0, 0, 0)))
    }

    @Test
    fun `inspectTunPacket slices valid IPv4 to ipTotalLen and classifies drops`() {
        val rawBuf = ByteArray(100) { 0xEE.toByte() }
        rawBuf[0] = 0x45 // IPv4, IHL=20
        rawBuf[2] = 0x00
        rawBuf[3] = 28 // ipTotalLen=28
        ourIp.copyInto(rawBuf, 12)
        offSubnetIp.copyInto(rawBuf, 16)

        val valid = Mt7601uVpnPackets.inspectTunPacket(rawBuf, 64)
        assertTrue(valid is Mt7601uVpnPackets.TunPacketInspection.ValidIpv4)
        val ipv4 = valid as Mt7601uVpnPackets.TunPacketInspection.ValidIpv4
        assertEquals(28, ipv4.rawPacket.size)
        assertArrayEquals(ourIp, ipv4.srcIpBytes)
        assertArrayEquals(offSubnetIp, ipv4.dstIpBytes)

        val ipv6Buf = ByteArray(40)
        ipv6Buf[0] = 0x60
        assertEquals(Mt7601uVpnPackets.TunPacketInspection.DropIpv6, Mt7601uVpnPackets.inspectTunPacket(ipv6Buf, 40))

        val otherProtoBuf = ByteArray(20)
        otherProtoBuf[0] = 0x35
        assertEquals(Mt7601uVpnPackets.TunPacketInspection.DropNonIpv4, Mt7601uVpnPackets.inspectTunPacket(otherProtoBuf, 20))

        val shortBuf = ByteArray(12) { 0x45 }
        assertEquals(Mt7601uVpnPackets.TunPacketInspection.DropBadLength, Mt7601uVpnPackets.inspectTunPacket(shortBuf, 12))

        val badIhlBuf = ByteArray(24)
        badIhlBuf[0] = 0x43 // IHL=12 (<20)
        assertEquals(Mt7601uVpnPackets.TunPacketInspection.DropBadLength, Mt7601uVpnPackets.inspectTunPacket(badIhlBuf, 24))
    }

    @Test
    fun `resolveIpv4DestMac handles off-subnet, router, multicast, broadcast, self, and on-subnet ARP`() {
        val cache = Mt7601uVpnPackets.ArpResolutionCache()

        // Off-subnet -> routerMac
        val off = Mt7601uVpnPackets.resolveIpv4DestMac(
            dstIpBytes = offSubnetIp,
            ourIpBytes = ourIp,
            subnetMaskBytes = mask24,
            routerIpBytes = routerIp,
            routerMacBytes = routerMac,
            arpCacheLookup = { cache.get(it) },
        )
        assertArrayEquals(routerMac, (off as Mt7601uVpnPackets.DestMacResolution.Resolved).macBytes)

        // Router IP -> routerMac
        val gw = Mt7601uVpnPackets.resolveIpv4DestMac(
            dstIpBytes = routerIp,
            ourIpBytes = ourIp,
            subnetMaskBytes = mask24,
            routerIpBytes = routerIp,
            routerMacBytes = routerMac,
            arpCacheLookup = { cache.get(it) },
        )
        assertArrayEquals(routerMac, (gw as Mt7601uVpnPackets.DestMacResolution.Resolved).macBytes)

        // Multicast 224.0.0.251 -> 01:00:5E:00:00:FB
        val mcast = Mt7601uVpnPackets.resolveIpv4DestMac(
            dstIpBytes = byteArrayOf(224.toByte(), 0, 0, 251.toByte()),
            ourIpBytes = ourIp,
            subnetMaskBytes = mask24,
            routerIpBytes = routerIp,
            routerMacBytes = routerMac,
            arpCacheLookup = { cache.get(it) },
        )
        assertArrayEquals(
            byteArrayOf(0x01, 0x00, 0x5E, 0x00, 0x00, 0xFB.toByte()),
            (mcast as Mt7601uVpnPackets.DestMacResolution.Resolved).macBytes,
        )

        // Limited broadcast & subnet directed broadcast -> FF:FF:FF:FF:FF:FF
        val bcast = Mt7601uVpnPackets.resolveIpv4DestMac(
            dstIpBytes = byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte()),
            ourIpBytes = ourIp,
            subnetMaskBytes = mask24,
            routerIpBytes = routerIp,
            routerMacBytes = routerMac,
            arpCacheLookup = { cache.get(it) },
        )
        assertArrayEquals(Mt7601uVpnPackets.BROADCAST_MAC, (bcast as Mt7601uVpnPackets.DestMacResolution.Resolved).macBytes)

        val subnetBcast = Mt7601uVpnPackets.resolveIpv4DestMac(
            dstIpBytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 255.toByte()),
            ourIpBytes = ourIp,
            subnetMaskBytes = mask24,
            routerIpBytes = routerIp,
            routerMacBytes = routerMac,
            arpCacheLookup = { cache.get(it) },
        )
        assertArrayEquals(Mt7601uVpnPackets.BROADCAST_MAC, (subnetBcast as Mt7601uVpnPackets.DestMacResolution.Resolved).macBytes)

        // Self / 0.0.0.0 / 127.0.0.1 -> Drop
        for (dropIp in listOf(ourIp, byteArrayOf(0, 0, 0, 0), byteArrayOf(127, 0, 0, 1))) {
            val res = Mt7601uVpnPackets.resolveIpv4DestMac(
                dstIpBytes = dropIp,
                ourIpBytes = ourIp,
                subnetMaskBytes = mask24,
                routerIpBytes = routerIp,
                routerMacBytes = routerMac,
                arpCacheLookup = { cache.get(it) },
            )
            assertEquals(Mt7601uVpnPackets.DestMacResolution.Drop, res)
        }

        // On-subnet miss -> NeedArp; then after cache put -> Resolved
        val miss = Mt7601uVpnPackets.resolveIpv4DestMac(
            dstIpBytes = onSubnetPeerIp,
            ourIpBytes = ourIp,
            subnetMaskBytes = mask24,
            routerIpBytes = routerIp,
            routerMacBytes = routerMac,
            arpCacheLookup = { cache.get(it) },
        )
        assertTrue(miss is Mt7601uVpnPackets.DestMacResolution.NeedArp)
        assertEquals(Mt7601uVpnPackets.ipv4ToKey(onSubnetPeerIp), (miss as Mt7601uVpnPackets.DestMacResolution.NeedArp).targetIpKey)

        cache.put(onSubnetPeerIp, peerMac)
        val hit = Mt7601uVpnPackets.resolveIpv4DestMac(
            dstIpBytes = onSubnetPeerIp,
            ourIpBytes = ourIp,
            subnetMaskBytes = mask24,
            routerIpBytes = routerIp,
            routerMacBytes = routerMac,
            arpCacheLookup = { cache.get(it) },
        )
        assertArrayEquals(peerMac, (hit as Mt7601uVpnPackets.DestMacResolution.Resolved).macBytes)
    }

    @Test
    fun `ArpResolutionCache handles probe cooldown, per-IP overflow bound, release on put, and expiry`() {
        val cache = Mt7601uVpnPackets.ArpResolutionCache(
            probeCooldownMs = 500L,
            pendingTimeoutMs = 2_000L,
            maxPendingPerIp = 4,
        )
        val key = Mt7601uVpnPackets.ipv4ToKey(onSubnetPeerIp)

        val (probe1, drop1) = cache.enqueueAndShouldSendProbe(key, byteArrayOf(1), nowMs = 1_000L)
        assertTrue(probe1)
        assertEquals(0, drop1)

        // Within 500ms cooldown -> should not probe again
        val (probe2, drop2) = cache.enqueueAndShouldSendProbe(key, byteArrayOf(2), nowMs = 1_200L)
        assertFalse(probe2)
        assertEquals(0, drop2)

        // Past 500ms cooldown -> probe allowed
        val (probe3, drop3) = cache.enqueueAndShouldSendProbe(key, byteArrayOf(3), nowMs = 1_550L)
        assertTrue(probe3)
        assertEquals(0, drop3)

        cache.enqueueAndShouldSendProbe(key, byteArrayOf(4), nowMs = 1_600L)
        // 5th packet overflows maxPendingPerIp=4, drops oldest (byte 1)
        val (probe5, drop5) = cache.enqueueAndShouldSendProbe(key, byteArrayOf(5), nowMs = 1_700L)
        assertFalse(probe5)
        assertEquals(1, drop5)

        val flushed = cache.put(onSubnetPeerIp, peerMac, nowMs = 1_800L)
        assertEquals(listOf(2, 3, 4, 5), flushed.map { it[0].toInt() })
        assertArrayEquals(peerMac, cache.get(key, nowMs = 1_900L))
        assertTrue(cache.put(onSubnetPeerIp, peerMac, nowMs = 2_000L).isEmpty())

        // Expiry test for second peer IP
        val peer2Ip = byteArrayOf(192.toByte(), 168.toByte(), 1, 51)
        val key2 = Mt7601uVpnPackets.ipv4ToKey(peer2Ip)
        cache.enqueueAndShouldSendProbe(key2, byteArrayOf(9), nowMs = 3_000L)
        assertEquals(0, cache.expirePending(nowMs = 4_999L))
        assertEquals(1, cache.expirePending(nowMs = 5_000L))
        assertNull(cache.get(key2, nowMs = 5_000L))
    }

    @Test
    fun `buildProtectedIpv4DataMpdu emits 24B ToDS protected header with no IV slot plus LLC and IPv4`() {
        val rawIpv4 = ByteArray(28)
        rawIpv4[0] = 0x45
        rawIpv4[3] = 28
        ourIp.copyInto(rawIpv4, 12)
        offSubnetIp.copyInto(rawIpv4, 16)

        val mpdu = Mt7601uVpnPackets.buildProtectedIpv4DataMpdu(
            apBssid = apBssid,
            chipMac = chipMac,
            dstMac = routerMac,
            rawIpv4Packet = rawIpv4,
        )
        assertEquals(24 + 8 + 28, mpdu.size)
        assertEquals(0x4108, Mt7601uProtocol.decodeLe16(mpdu, 0))
        assertArrayEquals(apBssid, mpdu.copyOfRange(4, 10))
        assertArrayEquals(chipMac, mpdu.copyOfRange(10, 16))
        assertArrayEquals(routerMac, mpdu.copyOfRange(16, 22))
        assertArrayEquals(Mt7601uDhcpFrames.LLC_SNAP_IPV4, mpdu.copyOfRange(24, 32))
        assertArrayEquals(rawIpv4, mpdu.copyOfRange(32, mpdu.size))
    }

    @Test
    fun `parseSessionRxBuffer handles QoS plus L2PAD IPv4 slicing, drops AMSDU, IPv6, echoed multicast, and keeps DHCP exclusive to 17a`() {
        // 1) Decrypted QoS Data frame (subtype 0x08 -> FC=0x4288) + L2PAD carrying 32B IPv4 TCP packet + 6B trailing pad
        val rawTcpIp = ByteArray(32) { i -> (0x30 + i).toByte() }
        rawTcpIp[0] = 0x45
        rawTcpIp[2] = 0x00; rawTcpIp[3] = 32
        rawTcpIp[9] = 6 // TCP
        val trailingPad = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        // 26B QoS header + 2B L2PAD + 8B CCMP IV + 8B LLC/SNAP + 32B IPv4 + 6B pad
        val qosBodyOffset = 26 + 2 + 8
        val qosMpdu = ByteArray(qosBodyOffset + 8 + rawTcpIp.size + trailingPad.size)
        qosMpdu[0] = 0x88.toByte(); qosMpdu[1] = 0x42 // QoS Data, FromDS=1, Protected=1
        chipMac.copyInto(qosMpdu, 4)
        apBssid.copyInto(qosMpdu, 10)
        routerMac.copyInto(qosMpdu, 16)
        // QoS control = 0x0000 (not A-MSDU)
        // L2PAD (2B) at 26..27 + CCMP IV (8B) at 28..35
        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(qosMpdu, qosBodyOffset)
        rawTcpIp.copyInto(qosMpdu, qosBodyOffset + 8)
        trailingPad.copyInto(qosMpdu, qosBodyOffset + 8 + rawTcpIp.size)

        val seg1 = wrapRxMpdu(
            mpdu = qosMpdu,
            trueLen = qosMpdu.size - 2, // L2PAD is not included in MPDU ctl length per MT7601U DMA
            decrypt = true,
            pnLenWord = 4,
            l2Pad = true,
        )
        val parsed1 = Mt7601uSessionFrames.parseSessionRxBuffer(seg1, seg1.size, chipMac, apBssid, ourIp)
        assertEquals(1, parsed1.tunIpv4Packets.size)
        assertArrayEquals(rawTcpIp, parsed1.tunIpv4Packets.single().rawPacket)
        assertEquals(0, parsed1.amsduDrops)
        assertEquals(0, parsed1.ipv6Drops)

        // 2) MT_RXINFO_AMSDU set -> dropped & counted
        val seg2 = seg1.copyOf()
        val rxinfo2 = Mt7601uProtocol.decodeLe32(seg2, 4) or Mt7601uSessionFrames.MT_RXINFO_AMSDU
        writeLe32(seg2, 4, rxinfo2)
        val parsed2 = Mt7601uSessionFrames.parseSessionRxBuffer(seg2, seg2.size, chipMac, apBssid, ourIp)
        assertEquals(1, parsed2.amsduDrops)
        assertTrue(parsed2.tunIpv4Packets.isEmpty())

        // 3) QoS Control bit 7 (A-MSDU Present 0x0080) -> dropped & counted
        val amsduQosMpdu = qosMpdu.copyOf()
        amsduQosMpdu[24] = 0x80.toByte()
        val seg3 = wrapRxMpdu(
            mpdu = amsduQosMpdu,
            trueLen = amsduQosMpdu.size - 2,
            decrypt = true,
            pnLenWord = 4,
            l2Pad = true,
        )
        val parsed3 = Mt7601uSessionFrames.parseSessionRxBuffer(seg3, seg3.size, chipMac, apBssid, ourIp)
        assertEquals(1, parsed3.amsduDrops)
        assertTrue(parsed3.tunIpv4Packets.isEmpty())

        // 4) LLC_SNAP_IPV6 -> ipv6Drops == 1, empty tunIpv4Packets
        val ipv6Mpdu = ByteArray(24 + 8 + 8 + 40)
        ipv6Mpdu[0] = 0x08; ipv6Mpdu[1] = 0x42
        chipMac.copyInto(ipv6Mpdu, 4); apBssid.copyInto(ipv6Mpdu, 10); routerMac.copyInto(ipv6Mpdu, 16)
        Mt7601uSessionFrames.LLC_SNAP_IPV6.copyInto(ipv6Mpdu, 32)
        ipv6Mpdu[40] = 0x60
        val seg4 = wrapRxMpdu(ipv6Mpdu, trueLen = ipv6Mpdu.size, decrypt = true, pnLenWord = 4, l2Pad = false)
        val parsed4 = Mt7601uSessionFrames.parseSessionRxBuffer(seg4, seg4.size, chipMac, apBssid, ourIp)
        assertEquals(1, parsed4.ipv6Drops)
        assertTrue(parsed4.tunIpv4Packets.isEmpty())

        // 5) Echoed FromDS (0x0208) multicast with SA == chipMac -> echoedMulticastDrops == 1
        val echoedMpdu = ByteArray(24 + 8 + 8 + 20)
        echoedMpdu[0] = 0x08; echoedMpdu[1] = 0x42
        byteArrayOf(0x01, 0x00, 0x5E, 0x00, 0x00, 0xFB.toByte()).copyInto(echoedMpdu, 4)
        apBssid.copyInto(echoedMpdu, 10)
        chipMac.copyInto(echoedMpdu, 16) // SA = our own MAC echoed by AP
        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(echoedMpdu, 32)
        val seg5 = wrapRxMpdu(echoedMpdu, trueLen = echoedMpdu.size, decrypt = true, pnLenWord = 4, l2Pad = false)
        val parsed5 = Mt7601uSessionFrames.parseSessionRxBuffer(seg5, seg5.size, chipMac, apBssid, ourIp)
        assertEquals(1, parsed5.echoedMulticastDrops)
        assertTrue(parsed5.tunIpv4Packets.isEmpty())

        // 6) DHCP ACK (dstPort=68) stays in events as DhcpReply, NOT in tunIpv4Packets
        val opts = byteArrayOf(53, 1, 5, 54, 4, routerIp[0], routerIp[1], routerIp[2], routerIp[3], 255.toByte())
        val bootp = ByteArray(250)
        bootp[0] = 2; bootp[1] = 1; bootp[2] = 6
        ourIp.copyInto(bootp, 16); chipMac.copyInto(bootp, 28)
        Mt7601uDhcpFrames.DHCP_MAGIC_COOKIE.copyInto(bootp, 236)
        opts.copyInto(bootp, 240)
        val udpLen = 8 + bootp.size
        val ipLen = 20 + udpLen
        val dhcpMpdu = ByteArray(24 + 8 + 8 + ipLen)
        dhcpMpdu[0] = 0x08; dhcpMpdu[1] = 0x42
        chipMac.copyInto(dhcpMpdu, 4); apBssid.copyInto(dhcpMpdu, 10); apBssid.copyInto(dhcpMpdu, 16)
        Mt7601uDhcpFrames.LLC_SNAP_IPV4.copyInto(dhcpMpdu, 32)
        dhcpMpdu[40] = 0x45
        dhcpMpdu[42] = (ipLen ushr 8).toByte(); dhcpMpdu[43] = (ipLen and 0xFF).toByte()
        dhcpMpdu[49] = 17
        dhcpMpdu[61] = 67; dhcpMpdu[63] = 68
        dhcpMpdu[64] = (udpLen ushr 8).toByte(); dhcpMpdu[65] = (udpLen and 0xFF).toByte()
        bootp.copyInto(dhcpMpdu, 68)
        val seg6 = wrapRxMpdu(dhcpMpdu, trueLen = dhcpMpdu.size, decrypt = true, pnLenWord = 4, l2Pad = false)
        val parsed6 = Mt7601uSessionFrames.parseSessionRxBuffer(seg6, seg6.size, chipMac, apBssid, ourIp)
        assertEquals(1, parsed6.events.filterIsInstance<Mt7601uSessionFrames.SessionRxEvent.DhcpReply>().size)
        assertTrue(parsed6.tunIpv4Packets.isEmpty())
    }

    @Test
    fun `buildCopySummaryText includes full Step 17b report and handles Step 17a summary logged right before 17b summary`() {
        val vpnResult = Mt7601uVpnResult(
            vpnStarted = true,
            summaryHeadline = "VPN stopped cleanly (User Stop VPN): TX=42 RX=67",
            tunAddress = "192.168.1.105",
            prefixLength = 24,
            mtu = 1400,
            txPackets = 42L,
            txBytes = 4200L,
            rxPackets = 67L,
            rxBytes = 12345L,
            txDropSessionDown = 0L,
            txDropIpv6 = 3L,
            txDropOther = 0L,
            txDropQueueFull = 0L,
            txDropArpTimeout = 1L,
            txErrors = 0L,
            rxDropAmsdu = 2L,
            rxDropIpv6 = 4L,
            rxDropOther = 1L,
            rxDropFrameErrors = 0L,
            rxErrors = 0L,
            arpRequestsSent = 1L,
            sessionUptimeSec = 125L,
            vpnUptimeSec = 110L,
            androidVpnConnected = true,
            androidVpnValidated = true,
            androidVpnStatus = "connected=true, validated=true, internet=true",
            tunClosedFirst = true,
            sessionCleanDisconnect = true,
            keysWiped = true,
            macSysCtrlFinal = 0,
            macSysCtrlVerifiedZero = true,
            stopReason = "User Stop VPN",
            failed = false,
            failureReason = null,
        )
        val sessionResult = Mt7601uSessionResult(
            targetSsid = "Tawhid",
            apBssid = "70:4F:57:55:6E:88",
            apChannel = 1,
            apRssiDbm = -44,
            leasedIp = "192.168.1.105",
            subnetMask = "255.255.255.0",
            routerIp = "192.168.1.1",
            routerMac = "AA:BB:CC:DD:EE:FF",
            dnsServers = "192.168.1.1",
            leaseTimeSec = 3600L,
            t1Sec = 1800L,
            linkStayedUp60s = true,
            uptimeSec = 125L,
            currentTxRateMbps = 54,
            txRateSummary = "54 Mbps",
            routerPingSent = 0,
            routerPingReplies = 0,
            routerPingRttsMs = emptyList(),
            publicPingSent = 0,
            publicPingReplies = 0,
            publicPingRttsMs = emptyList(),
            publicPingNote = null,
            dnsServerUsed = "192.168.1.1",
            dnsQueryDomain = "example.com",
            dnsQueryResult = "not run",
            keepalivesSent = 5,
            groupRekeysHandled = 0,
            groupFramesDecryptedOk = 1,
            dhcpRenewalsCompleted = 0,
            arpRepliesSent = 1,
            reconnectCount = 0,
            rxTotalFrames = 90,
            rxDropCount = 7,
            rxErrorCount = 0,
            rxErrorDetails = "none",
            dhcpReleaseSent = true,
            keysWiped = true,
            deauthSent = true,
            macSysCtrlFinal = 0,
            macSysCtrlVerifiedZero = true,
            disconnectedReason = "User Stop VPN",
            elapsedMs = 125_000L,
            summaryHeadline = "PASS",
        )
        val logs = listOf(
            LogEntry(1L, "12:00:00.000", LogLevel.STEP, "Step 17a: Persistent Session Connect -> \"Tawhid\"", null),
            LogEntry(2L, "12:00:15.000", LogLevel.STEP, "Step 17b: Start VPN -> TUN 192.168.1.105/24 MTU 1400", null),
            LogEntry(3L, "12:02:05.000", LogLevel.SUCCESS, "=== STEP 17a SUMMARY: PASS ===", "Clean disconnect\nError: NONE"),
            LogEntry(4L, "12:02:06.000", LogLevel.SUCCESS, "=== STEP 17b SUMMARY: PASS ===", "TX=42 RX=67\nError: NONE"),
        )
        val summary = StepLogFormatter.buildCopySummaryText(
            logs = logs,
            runAllState = RunAllState(),
            sessionResult = sessionResult,
            vpnResult = vpnResult,
        )
        assertTrue(summary.contains("=== STEP 17b SUMMARY: PASS ==="))
        assertTrue(summary.contains("17b VPN started: yes | TUN=192.168.1.105/24 | MTU=1400 | vpnUp=110s | sessionUp=125s | stopReason=User Stop VPN"))
        assertTrue(summary.contains("17b Traffic: TX=42 pkts (4200 B) | RX=67 pkts (12345 B) | ARP probes=1"))
        assertTrue(summary.contains("17b TX drops: sessionDown=0, ipv6=3, other=0, queueFull=0, arpTimeout=1"))
        assertTrue(summary.contains("17b RX drops: amsdu=2, ipv6=4, other=1, frameErr=0"))
        assertTrue(summary.contains("17b Errors: rx=0, tx=0"))
        assertTrue(summary.contains("17b Android VPN network: connected=true, validated=true (connected=true, validated=true, internet=true)"))
        assertTrue(summary.contains("17b Cleanup: tunClosedFirst=true | sessionClean=true | KeysWiped=true | MAC_SYS_CTRL=0x00000000 verifiedZero=true"))
        assertFalse(summary.contains("17a Link 60s stayed up"))
    }

    private fun wrapRxMpdu(
        mpdu: ByteArray,
        trueLen: Int,
        decrypt: Boolean,
        pnLenWord: Int,
        l2Pad: Boolean,
    ): ByteArray {
        val paddedMpduLen = (mpdu.size + 3) and 3.inv()
        val dmaLen = Mt7601uPassiveScanner.MT_RXWI_SIZE + paddedMpduLen
        val totalSeg = Mt7601uPassiveScanner.MT_DMA_HDRS + dmaLen
        val urb = ByteArray(totalSeg)

        urb[0] = (dmaLen and 0xFF).toByte()
        urb[1] = ((dmaLen ushr 8) and 0xFF).toByte()

        var rxinfo = (pnLenWord and 0x07) shl Mt7601uWpa2CompleteFrames.MT_RXINFO_PN_LEN_SHIFT
        if (decrypt) rxinfo = rxinfo or Mt7601uWpa2CompleteFrames.MT_RXINFO_DECRYPT
        if (l2Pad) rxinfo = rxinfo or Mt7601uPassiveScanner.MT_RXINFO_L2PAD
        writeLe32(urb, 4, rxinfo)

        val ctl = (trueLen and Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_MASK) shl
            Mt7601uPassiveScanner.MT_RXWI_CTL_MPDU_LEN_SHIFT
        writeLe32(urb, 8, ctl)

        mpdu.copyInto(urb, 4 + Mt7601uPassiveScanner.MT_RXWI_SIZE)
        return urb
    }

    private fun writeLe32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
