package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.usb.BackgroundPersistencePrefs
import com.example.usb.DnsPacketFilterHook
import com.example.usb.DnsUpstreamChoice
import com.example.usb.DnsUpstreamPrefs
import com.example.usb.DomainFilter
import com.example.usb.DomainFilterReason
import com.example.usb.FloatingBubblePolicy
import com.example.usb.FloatingBubbleSpeedMode
import com.example.usb.FloatingBubbleSpeedTextSize
import com.example.usb.FloatingBubbleVisibilityMode
import com.example.usb.Mt7601uVpnPackets
import com.example.usb.PlainErrorFormatter
import com.example.usb.SessionConnectionState
import com.example.usb.VpnBridgeState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class V147FeaturesTest {

    @Before
    fun setUp() {
        DomainFilter.resetForTesting()
    }

    @After
    fun tearDown() {
        DomainFilter.resetForTesting()
    }

    @Test
    fun `domain filter matches exact subdomain case insensitive and allow list always wins`() {
        DomainFilter.replaceBlocklistDomains(listOf("Malware.Example", "phish-site.org"))

        // When disabled, always allows with FILTER_DISABLED
        val disabled = DomainFilter.check("malware.example")
        assertFalse(disabled.blocked)
        assertEquals(DomainFilterReason.FILTER_DISABLED, disabled.reason)

        DomainFilter.setEnabled(true)

        // Exact + case-insensitive + trailing dot
        val exact = DomainFilter.check("MALWARE.EXAMPLE.")
        assertTrue(exact.blocked)
        assertEquals(DomainFilterReason.BLOCKLIST, exact.reason)
        assertEquals("malware.example", exact.matchedRule)

        // Subdomain matches parent blocklist rule
        val sub = DomainFilter.check("a.b.phish-site.org")
        assertTrue(sub.blocked)
        assertEquals(DomainFilterReason.BLOCKLIST, sub.reason)
        assertEquals("phish-site.org", sub.matchedRule)

        // Unlisted domain is allowed
        val ok = DomainFilter.check("good.example.com")
        assertFalse(ok.blocked)
        assertEquals(DomainFilterReason.ALLOWED_DEFAULT, ok.reason)

        // User allow list ALWAYS wins over blocklist and even parent user block
        DomainFilter.addBlockDomain("example.org")
        assertTrue(DomainFilter.check("sub.example.org").blocked)
        DomainFilter.addAllowDomain("safe.example.org")
        val allowedOverBlock = DomainFilter.check("deep.safe.example.org")
        assertFalse(allowedOverBlock.blocked)
        assertEquals(DomainFilterReason.USER_ALLOW_LIST, allowedOverBlock.reason)

        // User allow list wins over downloaded blocklist
        DomainFilter.addAllowDomain("malware.example")
        val allowedOverList = DomainFilter.check("sub.malware.example")
        assertFalse(allowedOverList.blocked)
        assertEquals(DomainFilterReason.USER_ALLOW_LIST, allowedOverList.reason)
    }

    @Test
    fun `domain filter edge cases trailing dot mixed case lookalikes allow subdomain and malformed inputs`() {
        DomainFilter.replaceBlocklistDomains(listOf("bad.com", "Tracker.Net."))
        DomainFilter.setEnabled(true)

        // Trailing dot and mixed case
        assertTrue(DomainFilter.check("BaD.CoM.").blocked)
        assertTrue(DomainFilter.check("SuB.BaD.CoM.").blocked)
        assertTrue(DomainFilter.check("a.b.TRACKER.net.").blocked)

        // Look-alike domains must NOT be blocked
        assertFalse(DomainFilter.check("notbad.com").blocked)
        assertFalse(DomainFilter.check("bad.com.example.org").blocked)
        assertFalse(DomainFilter.check("mytracker.net").blocked)
        assertFalse(DomainFilter.check("tracker.net.safe.org").blocked)

        // Allow list beats block list for both exact and subdomains
        DomainFilter.addBlockDomain("corp.example")
        assertTrue(DomainFilter.check("corp.example").blocked)
        assertTrue(DomainFilter.check("app.corp.example").blocked)
        DomainFilter.addAllowDomain("corp.example")
        assertFalse(DomainFilter.check("corp.example").blocked)
        assertFalse(DomainFilter.check("app.corp.example").blocked)
        assertFalse(DomainFilter.check("deep.sub.corp.example.").blocked)

        // Empty and malformed inputs never crash and are not blocked
        val malformed = listOf(
            "",
            "   ",
            ".",
            "...",
            "bad..com",
            "-bad.com",
            "bad-.com",
            "http://bad.com",
            "bad.com/path",
            "192.168.1.1",
            "localhost",
            null,
        )
        for (input in malformed) {
            val res = DomainFilter.check(input)
            assertFalse("Malformed input should not be blocked: '$input'", res.blocked)
        }
    }

    @Test
    fun `domain filter generation guard prevents stale async load from wiping newer blocklist`() {
        val staleGen = DomainFilter.getBlocklistGeneration()
        DomainFilter.replaceBlocklistDomains(listOf("fresh-bad.example"))
        DomainFilter.setEnabled(true)

        // Simulate stale background BlocklistManager.loadCachedOffline finishing late with empty set
        val applied = DomainFilter.replaceBlocklistDomainsIfUnchanged(emptyList(), staleGen)
        assertFalse("Stale generation swap must be rejected", applied)
        assertTrue("Newer blocklist must remain intact", DomainFilter.check("fresh-bad.example").blocked)
    }

    @Test
    fun `blocklist parser handles hosts plain adblock and skips comments localhost and ips`() {
        val raw = """
            # Full-line comment
            ! Adblock comment
            ; Semicolon comment

            0.0.0.0 bad-hosts.example # inline comment
            127.0.0.1 evil-loop.example
            0.0.0.0 localhost
            127.0.0.1 localhost.localdomain
            ::1 broadcasthost
            plain-phish.org
            ||adblock-bad.net^
            ||sub-rule.test^third-party
            192.168.1.1
            notadomain
            http://should-skip.example/path
        """.trimIndent()

        val parsed = DomainFilter.parseBlocklistLines(raw)
        assertTrue(parsed.contains("bad-hosts.example"))
        assertTrue(parsed.contains("evil-loop.example"))
        assertTrue(parsed.contains("plain-phish.org"))
        assertTrue(parsed.contains("adblock-bad.net"))
        assertTrue(parsed.contains("sub-rule.test"))
        assertFalse(parsed.contains("localhost"))
        assertFalse(parsed.contains("localhost.localdomain"))
        assertFalse(parsed.contains("broadcasthost"))
        assertFalse(parsed.contains("192.168.1.1"))
        assertFalse(parsed.contains("notadomain"))
        assertEquals(5, parsed.size)
    }

    @Test
    fun `dns hook returns null when filter is off and valid nxdomain when enabled`() {
        val query = buildIpv4UdpDnsQuery(
            srcIp = byteArrayOf(10, 215.toByte(), 173.toByte(), 1),
            dstIp = byteArrayOf(10, 215.toByte(), 173.toByte(), 2),
            srcPort = 54321,
            domain = "bad.example.com",
            txId = 0x1234,
        )
        DomainFilter.replaceBlocklistDomains(listOf("bad.example.com"))

        // Filter OFF: original dongle forwarding path MUST remain completely unchanged
        DomainFilter.setEnabled(false)
        assertNull(DnsPacketFilterHook.maybeBuildBlockedReplyForIpv4(query))

        // Filter ON: returns valid IPv4/UDP NXDOMAIN reply with swapped endpoints & checksums
        DomainFilter.setEnabled(true)
        val reply = DnsPacketFilterHook.maybeBuildBlockedReplyForIpv4(query, sourceTag = "UnitTest")
        assertNotNull(reply)
        reply!!
        // IPv4 version + header checksum valid
        assertEquals(0x45, reply[0].toInt() and 0xFF)
        assertEquals(0, Mt7601uVpnPackets.computeInternetChecksum(reply, 0, 20))
        // Src/dst IP swapped
        assertEquals(10, reply[12].toInt() and 0xFF)
        assertEquals(2, reply[15].toInt() and 0xFF)
        assertEquals(1, reply[19].toInt() and 0xFF)
        // UDP ports swapped
        val rSrcPort = ((reply[20].toInt() and 0xFF) shl 8) or (reply[21].toInt() and 0xFF)
        val rDstPort = ((reply[22].toInt() and 0xFF) shl 8) or (reply[23].toInt() and 0xFF)
        assertEquals(53, rSrcPort)
        assertEquals(54321, rDstPort)
        // UDP checksum valid (computeIpv4UdpChecksum zeroes checksum bytes and returns expected value)
        val udpLen = ((reply[24].toInt() and 0xFF) shl 8) or (reply[25].toInt() and 0xFF)
        val actualUdpSum = ((reply[26].toInt() and 0xFF) shl 8) or (reply[27].toInt() and 0xFF)
        val expectedUdpSum = Mt7601uVpnPackets.computeIpv4UdpChecksum(reply.copyOf(), 0, 20, udpLen)
        assertEquals(expectedUdpSum, actualUdpSum)
        // DNS TxID matches, QR=1, RCODE=3 (NXDOMAIN)
        assertEquals(0x12, reply[28].toInt() and 0xFF)
        assertEquals(0x34, reply[29].toInt() and 0xFF)
        assertEquals(0x80, reply[30].toInt() and 0x80)
        assertEquals(0x03, reply[31].toInt() and 0x0F)

        // Upstream resolver default for dongle SYSTEM leaves original DHCP DNS untouched
        val app = ApplicationProvider.getApplicationContext<Application>()
        DnsUpstreamPrefs.setDongleChoice(app, DnsUpstreamChoice.SYSTEM)
        val dhcpDns = listOf("192.168.1.1", "8.8.8.8")
        assertEquals(dhcpDns, DnsUpstreamPrefs.resolveDongleDnsServers(app, dhcpDns))
    }

    @Test
    fun `floating bubble speed formatting scales units and persists preferences`() {
        assertEquals("0 KB/s", FloatingBubblePolicy.formatAutoSpeedRate(0.0))
        assertEquals("10 KB/s", FloatingBubblePolicy.formatAutoSpeedRate(0.08))
        assertEquals("50 KB/s", FloatingBubblePolicy.formatAutoSpeedRate(0.4))
        assertEquals("1.0 Mbps", FloatingBubblePolicy.formatAutoSpeedRate(1.0))
        assertEquals("4.5 Mbps", FloatingBubblePolicy.formatAutoSpeedRate(4.5))
        assertEquals("13 Mbps", FloatingBubblePolicy.formatAutoSpeedRate(12.6))

        assertEquals(
            "↓100 KB/s",
            FloatingBubblePolicy.formatBubbleSpeedText(0.8, 0.2, FloatingBubbleSpeedMode.DOWNLOAD_ONLY),
        )
        assertEquals(
            "↓2.5 Mbps\n↑50 KB/s",
            FloatingBubblePolicy.formatBubbleSpeedText(2.5, 0.4, FloatingBubbleSpeedMode.DOWNLOAD_AND_UPLOAD),
        )

        val smallAt64 = FloatingBubblePolicy.computeSpeedTextSp(64, FloatingBubbleSpeedTextSize.SMALL)
        val medAt64 = FloatingBubblePolicy.computeSpeedTextSp(64, FloatingBubbleSpeedTextSize.MEDIUM)
        val largeAt64 = FloatingBubblePolicy.computeSpeedTextSp(64, FloatingBubbleSpeedTextSize.LARGE)
        assertTrue(smallAt64 < medAt64 && medAt64 < largeAt64)
        val largeAt100 = FloatingBubblePolicy.computeSpeedTextSp(100, FloatingBubbleSpeedTextSize.LARGE)
        assertTrue(largeAt100 > largeAt64)

        // Bubble shows in ONLY_WHEN_VPN_ACTIVE when standalone VPN is active
        assertTrue(
            FloatingBubblePolicy.shouldShowBubble(
                enabled = true,
                mode = FloatingBubbleVisibilityMode.ONLY_WHEN_VPN_ACTIVE,
                sessionState = SessionConnectionState.IDLE,
                vpnState = VpnBridgeState.IDLE,
                canDrawOverlays = true,
                standaloneVpnActive = true,
            ),
        )

        // Preferences round-trip
        val app = ApplicationProvider.getApplicationContext<Application>()
        BackgroundPersistencePrefs.setFloatingBubbleShowSpeed(app, false)
        assertFalse(BackgroundPersistencePrefs.isFloatingBubbleShowSpeed(app))
        BackgroundPersistencePrefs.setFloatingBubbleShowSpeed(app, true)
        assertTrue(BackgroundPersistencePrefs.isFloatingBubbleShowSpeed(app))

        BackgroundPersistencePrefs.setFloatingBubbleSpeedMode(app, FloatingBubbleSpeedMode.DOWNLOAD_AND_UPLOAD)
        assertEquals(
            FloatingBubbleSpeedMode.DOWNLOAD_AND_UPLOAD,
            BackgroundPersistencePrefs.getFloatingBubbleSpeedMode(app),
        )
        BackgroundPersistencePrefs.setFloatingBubbleSpeedTextSize(app, FloatingBubbleSpeedTextSize.LARGE)
        assertEquals(
            FloatingBubbleSpeedTextSize.LARGE,
            BackgroundPersistencePrefs.getFloatingBubbleSpeedTextSize(app),
        )
    }

    @Test
    fun `plain error formatter handles vpn conflict and blocklist download failure`() {
        assertEquals(
            "Another VPN is active, stop it first.",
            PlainErrorFormatter.toPlainMessage("Conflict: another VPN is active on device"),
        )
        assertEquals(
            "Blocklist could not be downloaded, using the saved copy.",
            PlainErrorFormatter.toPlainMessage("IOException: blocklist download failed (HTTP 503)"),
        )
    }

    private fun buildIpv4UdpDnsQuery(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        domain: String,
        txId: Int,
    ): ByteArray {
        val labels = domain.split('.')
        val qnameLen = labels.sumOf { 1 + it.length } + 1
        val dnsLen = 12 + qnameLen + 4
        val udpLen = 8 + dnsLen
        val totalLen = 20 + udpLen
        val pkt = ByteArray(totalLen)

        pkt[0] = 0x45
        pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[8] = 64
        pkt[9] = 17
        System.arraycopy(srcIp, 0, pkt, 12, 4)
        System.arraycopy(dstIp, 0, pkt, 16, 4)
        val ipSum = Mt7601uVpnPackets.computeInternetChecksum(pkt, 0, 20)
        pkt[10] = ((ipSum ushr 8) and 0xFF).toByte()
        pkt[11] = (ipSum and 0xFF).toByte()

        pkt[20] = ((srcPort ushr 8) and 0xFF).toByte()
        pkt[21] = (srcPort and 0xFF).toByte()
        pkt[22] = 0x00
        pkt[23] = 53
        pkt[24] = ((udpLen ushr 8) and 0xFF).toByte()
        pkt[25] = (udpLen and 0xFF).toByte()

        pkt[28] = ((txId ushr 8) and 0xFF).toByte()
        pkt[29] = (txId and 0xFF).toByte()
        pkt[30] = 0x01 // RD=1
        pkt[33] = 0x01 // QDCOUNT=1

        var pos = 40
        for (label in labels) {
            pkt[pos++] = label.length.toByte()
            for (ch in label) pkt[pos++] = ch.code.toByte()
        }
        pkt[pos++] = 0
        pkt[pos++] = 0; pkt[pos++] = 1 // QTYPE=A
        pkt[pos++] = 0; pkt[pos] = 1 // QCLASS=IN

        val udpSum = Mt7601uVpnPackets.computeIpv4UdpChecksum(pkt, 0, 20, udpLen)
        pkt[26] = ((udpSum ushr 8) and 0xFF).toByte()
        pkt[27] = (udpSum and 0xFF).toByte()
        return pkt
    }
}
