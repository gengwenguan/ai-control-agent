package site.gwghome.aicontrol.control

data class PixelPoint(val x: Float, val y: Float)

object CoordinateMapper {
    fun normalizedToPixels(
        normalizedX: Double,
        normalizedY: Double,
        width: Int,
        height: Int,
    ): PixelPoint {
        require(normalizedX.isFinite() && normalizedY.isFinite()) {
            "坐标必须为有限数值"
        }
        require(normalizedX in 0.0..1.0 && normalizedY in 0.0..1.0) {
            "归一化坐标必须位于 0 到 1 之间"
        }
        require(width > 0 && height > 0) {
            "屏幕尺寸必须为正数"
        }

        return PixelPoint(
            x = (normalizedX * (width - 1)).toFloat(),
            y = (normalizedY * (height - 1)).toFloat(),
        )
    }
}
