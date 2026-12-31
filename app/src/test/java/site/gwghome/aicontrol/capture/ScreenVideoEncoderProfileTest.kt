package site.gwghome.aicontrol.capture

import android.media.MediaCodecInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenVideoEncoderProfileTest {
    @Test
    fun longerGopAndMainBeforeBaselineFallback() {
        assertEquals(5, ScreenVideoEncoderDefaults.I_FRAME_INTERVAL_SECONDS)
        val candidates = ScreenVideoEncoderDefaults.candidateProfiles()
        assertEquals(2, candidates.size)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCProfileMain, candidates[0].profile)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel4, candidates[0].level)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, candidates[1].profile)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel4, candidates[1].level)
    }
}
