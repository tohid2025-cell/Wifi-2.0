package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.usb.DongleMacManager
import com.example.usb.DongleMacUiState
import com.example.usb.Mt7601uActiveScanner
import com.example.usb.Mt7601uEepromReader
import com.example.usb.Mt7601uMacInitializer
import com.example.usb.RunAllState
import com.example.usb.StepLogFormatter
import com.example.usb.UsbSwitcherViewModel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class DongleMacManagerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("dongle_mac_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        DongleMacManager.resetForTests()
    }

    @After
    fun tearDown() {
        DongleMacManager.resetForTests()
    }

    @Test
    fun `generated random MAC is always unicast and locally administered`() {
        repeat(50) {
            val mac = DongleMacManager.generateRandomLocalUnicastMac()
            assertEquals(6, mac.size)
            val b0 = mac[0].toInt() and 0xFF
            assertEquals("Bit 0 (multicast) must be 0", 0, b0 and 0x01)
            assertEquals("Bit 1 (locally administered) must be 1", 0x02, b0 and 0x02)
            assertTrue(Mt7601uMacInitializer.isValidUnicastMac(mac))
            assertTrue(DongleMacManager.isLocallyAdministered(mac))
            assertTrue(DongleMacManager.isUnicastAndLocallyAdministered(mac))
        }

        // Even if raw RNG sets multicast=1 and local=0 (0xFF), bits must be normalized to 0xFE.
        val normalized = DongleMacManager.generateRandomLocalUnicastMac(
            randomBytesProvider = { buf -> buf.fill(0xFF.toByte()) },
        )
        assertEquals(0xFE, normalized[0].toInt() and 0xFF)
        assertTrue(DongleMacManager.isUnicastAndLocallyAdministered(normalized))
    }

    @Test
    fun `random MAC avoids colliding with previous and factory MACs`() {
        val fixed = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
        val generated = DongleMacManager.generateRandomLocalUnicastMac(
            avoidMacs = listOf(fixed),
            randomBytesProvider = { buf -> fixed.copyInto(buf) },
        )
        assertFalse(generated.contentEquals(fixed))
        assertTrue(DongleMacManager.isUnicastAndLocallyAdministered(generated))
    }

    @Test
    fun `randomised MAC and auto rotate toggle persist across reload and restore cleanly`() {
        val factory = byteArrayOf(0x00, 0x0C, 0x43, 0x76, 0x01, 0xAA.toByte())
        DongleMacManager.recordFactoryMac(context, factory)
        DongleMacManager.setChangeOnEveryConnect(context, true)
        val (_, newMac) = DongleMacManager.randomiseNow(context)

        // Simulate fresh app restart
        DongleMacManager.resetForTests()
        assertNull(DongleMacManager.state.value.customMac)
        DongleMacManager.loadPrefs(context)

        val loaded = DongleMacManager.state.value
        assertEquals(newMac, loaded.customMac)
        assertEquals("00:0C:43:76:01:AA", loaded.factoryMac)
        assertEquals(newMac, loaded.activeMac)
        assertTrue(loaded.isRandomised)
        assertTrue(loaded.changeOnEveryConnect)

        val (prevCustom, restoredFactory) = DongleMacManager.restoreOriginal(context)
        assertEquals(newMac, prevCustom)
        assertEquals("00:0C:43:76:01:AA", restoredFactory)
        assertFalse(DongleMacManager.state.value.isRandomised)
        assertEquals("00:0C:43:76:01:AA", DongleMacManager.state.value.activeMac)

        // Verify removal persists after reload
        DongleMacManager.resetForTests()
        DongleMacManager.loadPrefs(context)
        assertNull(DongleMacManager.state.value.customMac)
        assertEquals("00:0C:43:76:01:AA", DongleMacManager.state.value.factoryMac)
        assertTrue(DongleMacManager.state.value.changeOnEveryConnect)
    }

    @Test
    fun `validateAndComputeTxPower applies override MAC without mutating EEPROM bytes`() {
        val eeprom = ByteArray(Mt7601uEepromReader.MT7601U_EEPROM_SIZE) { 0x10 }
        // Header: chipId = 0x7601, version = 0x02, nicConf1 = 0x0000 (ALC_OFF)
        eeprom[Mt7601uEepromReader.MT_EE_CHIP_ID] = 0x01
        eeprom[Mt7601uEepromReader.MT_EE_CHIP_ID + 1] = 0x76
        eeprom[Mt7601uEepromReader.MT_EE_VERSION_EE] = 0x02
        eeprom[Mt7601uActiveScanner.MT_EE_NIC_CONF_1] = 0x00
        eeprom[Mt7601uActiveScanner.MT_EE_NIC_CONF_1 + 1] = 0x00
        val factoryMac = byteArrayOf(0x00, 0x0C, 0x43, 0x12, 0x34, 0x56)
        factoryMac.copyInto(eeprom, Mt7601uEepromReader.MT_EE_MAC_ADDR)

        // Verify factory MAC used when no override is active (LIMIT_0 is at bits 16..21)
        val baseOutcome = Mt7601uActiveScanner.validateAndComputeTxPower(eeprom, alcCfg0Value = 0x00200000)
        assertNotNull(baseOutcome.config)
        assertArrayEquals(factoryMac, baseOutcome.config!!.chipMac)

        // Randomise and verify override MAC is returned and encodes into DW0/DW1 while EEPROM stays untouched
        val (_, newMacStr) = DongleMacManager.randomiseNow(context)
        val expectedOverride = DongleMacManager.parseMacHex(newMacStr)!!
        val overrideOutcome = Mt7601uActiveScanner.validateAndComputeTxPower(eeprom, alcCfg0Value = 0x00200000)
        assertNotNull(overrideOutcome.config)
        assertArrayEquals(expectedOverride, overrideOutcome.config!!.chipMac)
        assertArrayEquals(
            "Factory EEPROM bytes must never be mutated",
            factoryMac,
            eeprom.copyOfRange(Mt7601uEepromReader.MT_EE_MAC_ADDR, Mt7601uEepromReader.MT_EE_MAC_ADDR + 6),
        )

        val dw0 = Mt7601uMacInitializer.buildMacAddrDw0(overrideOutcome.config!!.chipMac)
        val dw1 = Mt7601uMacInitializer.buildMacAddrDw1(overrideOutcome.config!!.chipMac)
        assertEquals(Mt7601uMacInitializer.buildMacAddrDw0(expectedOverride), dw0)
        assertEquals(Mt7601uMacInitializer.buildMacAddrDw1(expectedOverride), dw1)
        assertEquals(Mt7601uMacInitializer.MT_MAC_ADDR_DW1_U2ME_MASK, dw1 and Mt7601uMacInitializer.MT_MAC_ADDR_DW1_U2ME_MASK)
    }

    @Test
    fun `rotateOnConnectIfEnabled rotates only when enabled`() {
        assertNull(DongleMacManager.rotateOnConnectIfEnabled(context))
        DongleMacManager.setChangeOnEveryConnect(context, true)
        val (_, first) = DongleMacManager.rotateOnConnectIfEnabled(context)!!
        val (prev, second) = DongleMacManager.rotateOnConnectIfEnabled(context)!!
        assertEquals(first, prev)
        assertNotEquals(first, second)
        assertTrue(DongleMacManager.isUnicastAndLocallyAdministered(DongleMacManager.parseMacHex(second)!!))
    }

    @Test
    fun `viewModel randomise logs new MAC and Copy Summary includes MAC details`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = UsbSwitcherViewModel(app)
        vm.randomiseDongleMac()

        val macState = vm.uiState.value.dongleMacState
        assertTrue(macState.isRandomised)
        assertNotNull(macState.customMac)
        val newMac = macState.customMac!!
        assertTrue(
            "Log must contain the newly generated MAC address",
            vm.uiState.value.logs.any { it.title.contains(newMac) },
        )

        val summary = vm.buildCopySummaryLogs()
        assertTrue(summary.contains("Dongle MAC: mode=Randomised"))
        assertTrue(summary.contains("active=$newMac"))

        // Direct formatter check with explicit state
        val formatted = StepLogFormatter.buildCopySummaryText(
            logs = emptyList(),
            runAllState = RunAllState(),
            dongleMacState = DongleMacUiState(
                customMac = newMac,
                factoryMac = "00:0C:43:76:01:02",
                changeOnEveryConnect = true,
                pendingApplyOnNextConnect = true,
            ),
        )
        assertTrue(formatted.contains("changeOnEveryConnect=ON"))
        assertTrue(formatted.contains("PendingNextConnect=YES"))
    }
}
