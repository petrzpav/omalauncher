package dev.omalauncher.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerSaverTest {
    @Test
    fun widgetsKeepTheirRateUntilSaverCapsItAt20() {
        assertEquals(60.0, PowerSaver.frameRate(60.0, saver = false), 0.0)
        assertEquals(20.0, PowerSaver.frameRate(60.0, saver = true), 0.0)
        assertEquals(10.0, PowerSaver.frameRate(10.0, saver = true), 0.0)
    }

    @Test
    fun linuxWindowsTakeEveryOtherFrameAt60HzAndEveryFourthAt120HzUnderSaver() {
        val at60 = 1e9 / 60
        val at120 = 1e9 / 120
        val normal = PowerSaver.linuxFrameInterval(saver = false)
        val saver = PowerSaver.linuxFrameInterval(saver = true)
        assertTrue(normal in (at120.toLong() + 1)..at60.toLong())
        assertTrue(saver in (3 * at120).toLong() + 1..(4 * at120).toLong())
        assertTrue(saver in at60.toLong() + 1..(2 * at60).toLong())
    }

    @Test
    fun terminalsDrawOnTheNextVsyncAfterThreeQuartersOfAFrame() {
        val at60 = 1e9 / 60
        assertTrue(PowerSaver.terminalFrameInterval(saver = false) < at60)
        assertTrue(PowerSaver.terminalFrameInterval(saver = true) in at60.toLong() + 1..(2 * at60).toLong())
    }

    @Test
    fun saverRaisesShortPollsToAFloorAndLeavesLongOnes() {
        assertEquals(1_000L, PowerSaver.pollMillis("cmd", 1_000L, saver = false))
        assertEquals(15_000L, PowerSaver.pollMillis("cmd", 1_000L, saver = true))
        assertEquals(120_000L, PowerSaver.pollMillis("http", 5_000L, saver = true))
        assertEquals(10_000L, PowerSaver.pollMillis("android.battery", 1_000L, saver = true))
        assertEquals(1_800_000L, PowerSaver.pollMillis("http", 1_800_000L, saver = true))
    }

    @Test
    fun saverLeavesClocksAlone() {
        assertEquals(1_000L, PowerSaver.pollMillis("clock", 1_000L, saver = true))
    }

    @Test
    fun aFailedFetchStillRetriesSoonUnderSaver() {
        assertEquals(30_000L, PowerSaver.nextPollMillis("http", every = 600_000L, lastWait = 30_000L, saver = true))
        assertEquals(600_000L, PowerSaver.nextPollMillis("http", every = 600_000L, lastWait = 600_000L, saver = true))
        assertEquals(120_000L, PowerSaver.nextPollMillis("http", every = 5_000L, lastWait = 5_000L, saver = true))
        assertEquals(5_000L, PowerSaver.nextPollMillis("http", every = 5_000L, lastWait = 5_000L, saver = false))
    }
}
