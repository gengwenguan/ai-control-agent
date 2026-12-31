package site.gwghome.aicontrol.capture

import android.media.MediaCodecInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenVideoEncoderProfileTest {
    @Test
    fun alignedGopAndApiGatedProfileFallback() {
        assertEquals(2, ScreenVideoEncoderDefaults.I_FRAME_INTERVAL_SECONDS)

        val api29 = ScreenVideoEncoderDefaults.candidateProfiles(29)
        assertEquals(2, api29.size)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCProfileMain, api29[0].profile)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel4, api29[0].level)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, api29[1].profile)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel4, api29[1].level)

        val api28 = ScreenVideoEncoderDefaults.candidateProfiles(28)
        assertEquals(1, api28.size)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, api28[0].profile)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel4, api28[0].level)
    }
}
