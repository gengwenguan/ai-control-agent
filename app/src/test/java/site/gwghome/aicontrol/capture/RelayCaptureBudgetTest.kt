package site.gwghome.aicontrol.capture

import org.junit.Assert.*
import org.junit.Test

class RelayCaptureBudgetTest {
    @Test fun chargesRealOutputAndDropsOnlyFutureCaptures() {
        val b = RelayCaptureBudget()
        assertTrue(b.admit(260_000, 1000))
        b.encoded(3_000, 1000)
        assertFalse(b.admit(260_000, 1033))
        assertTrue(b.admit(260_000, 1099))
        b.encoded(120_000, 1099)
        assertFalse(b.admit(260_000, 1165))
        assertTrue(b.admit(260_000, 1199))
        assertTrue(b.admit(1_500_000, 1200))
        b.encoded(50_000, 1200)
        assertTrue(b.admit(1_500_000, 1233))
    }

    @Test fun mildCongestionKeepsFifteenFpsFloorAndSevereKeepsTenFps() {
        val b = RelayCaptureBudget()
        assertTrue(b.admit(VideoStream.RELAY_NOMINAL_BITRATE, 500))
        b.encoded(50_000, 500)
        assertTrue(b.admit(VideoStream.RELAY_NOMINAL_BITRATE, 533))

        assertTrue(b.admit(600_000, 1000))
        b.encoded(50_000, 1000)
        assertFalse(b.admit(600_000, 1033))
        assertTrue(b.admit(600_000, 1066))

        assertTrue(b.admit(360_000, 1500))
        b.encoded(50_000, 1500)
        assertFalse(b.admit(360_000, 1533))
        assertTrue(b.admit(360_000, 1566))

        assertTrue(b.admit(200_000, 2000))
        b.encoded(50_000, 2000)
        assertFalse(b.admit(200_000, 2066))
        assertTrue(b.admit(200_000, 2100))
    }

    @Test fun inexpensiveFramesContinueAtFullCadenceAndCreditIsBounded() {
        val b = RelayCaptureBudget()
        for (i in 0L..100L) {
            assertTrue(b.admit(180_000, i * 33))
            b.encoded(400, i * 33)
        }
        assertTrue(b.admit(180_000, 12_000))
        b.encoded(4_000, 12_000)
        assertFalse(b.admit(180_000, 12_033))
    }
}
