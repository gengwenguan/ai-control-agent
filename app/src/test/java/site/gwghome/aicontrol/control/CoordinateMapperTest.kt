package site.gwghome.aicontrol.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CoordinateMapperTest {
    @Test
    fun mapsNormalizedCornersToDisplayPixels() {
        assertEquals(PixelPoint(0f, 0f), CoordinateMapper.normalizedToPixels(0.0, 0.0, 1080, 1920))
        assertEquals(
            PixelPoint(1079f, 1919f),
            CoordinateMapper.normalizedToPixels(1.0, 1.0, 1080, 1920),
        )
    }

    @Test
    fun mapsNormalizedCenterWithoutLeavingDisplay() {
        val point = CoordinateMapper.normalizedToPixels(0.5, 0.5, 1080, 1920)
        assertEquals(539.5f, point.x, 0.001f)
        assertEquals(959.5f, point.y, 0.001f)
    }

    @Test
    fun rejectsCoordinatesOutsideNormalizedSpace() {
        assertThrows(IllegalArgumentException::class.java) {
            CoordinateMapper.normalizedToPixels(-0.01, 0.5, 1080, 1920)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CoordinateMapper.normalizedToPixels(0.5, 1.01, 1080, 1920)
        }
    }
}
