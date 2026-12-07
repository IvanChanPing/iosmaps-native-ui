package com.iosmaps.rea.flyover

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Box check of [HwAtlasDecoder.parse] on a real Flyover atlas (s98_20_308976_394369 h0, first HEIF of the blob):
 *  expected Annex-B = the stream ffmpeg 6.1 decoded to a valid 640x640 yuvj420p frame on the box (2026-12-02). */
class HwAtlasDecoderParseTest {
    private fun res(n: String) = javaClass.classLoader!!.getResourceAsStream("flyover/$n")!!.readBytes()

    @Test fun parsesRealAtlas() {
        val s = HwAtlasDecoder.parse(res("atlas640.heic"))
        assertNotNull(HwAtlasDecoder.lastFailure, s)
        assertEquals(640, s!!.w); assertEquals(640, s.h)
        assertArrayEquals(res("atlas640.annexb"), s.csd + s.frame)
    }

    @Test fun bt601FullMatrixMatchesAospCoefficients() {
        // AOSP ColorConverter BT601_FULL = {256, 359, 88, 183, 454} / 256
        val (m, y) = HwAtlasDecoder.matrix(true, 0)
        assertEquals(359 / 256f, m[6], 0.005f); assertEquals(-183 / 256f, m[7], 0.005f)
        assertEquals(-88 / 256f, m[4], 0.005f); assertEquals(454 / 256f, m[5], 0.005f)
        assertEquals(0f, y[0], 0f); assertEquals(1f, y[1], 0f)
    }
}
