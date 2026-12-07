package com.iosmaps.rea.flyover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import java.io.File

/**
 * Box-only JVM check (skipped unless SPLAT_ORACLE_DIR is set): R3dCodec.splatShading must return exactly what Apple's
 * own r3d_world_read_mem wrote for the same tile bodies (Unicorn oracle JSONs in SPLAT_ORACLE_DIR/r3d-oracle):
 * alphaConcentration / base at world+0x40, lightDir at +0x3c8, specularLight at +0x3d4. Also checks the half rounding
 * Apple applies to alphaPreFactor (148.162 -> 148.125). Run:
 *   SPLAT_ORACLE_DIR=/tmp/iosmaps-claude/splat ./gradlew :app:testDebugUnitTest --tests '*SplatShadingCheckTest'
 */
class SplatShadingCheckTest {
    @org.junit.Test fun shadingMatchesAppleReader() {
        val dir = File(System.getenv("SPLAT_ORACLE_DIR") ?: return)
        val expected = mapOf(       // from r3d-oracle/<tile>.json raw_world_hex (read 2026-12-01)
            "s98-z15-9648-12316-cdn" to floatArrayOf(1.5f, 28f, -0.38204169f, 0.06009582f, -0.92218906f, 0.85651636f, 0.85651636f, 0.85651636f),
            "s98-z16-19296-24632-cdn" to floatArrayOf(1.5f, 28f, -0.38204169f, 0.06009582f, -0.92218906f, 0.85651636f, 0.85651636f, 0.85651636f),
            "s98-z17-38592-49264-cdn" to floatArrayOf(1.5f, 28f, -0.34661415f, 0.65495777f, -0.67148262f, 0.92307067f, 0.92307067f, 0.92307067f))
        for ((name, want) in expected) {
            val got = R3dCodec.splatShading(File(dir, "$name.bin").readBytes())
            assertNotNull(name, got)
            for (i in want.indices) assertEquals("$name[$i]", want[i], got!![i], 0f)
        }
        val src = AppleFlyoverSource(File(System.getProperty("java.io.tmpdir"))) {}
        assertEquals(148.125f, src.toHalf(Math.pow(28.0, 1.5).toFloat()), 0f)
        assertEquals(1.5f, src.toHalf(1.5f), 0f)
        assertEquals(148.0f, src.toHalf(148.0625f), 0f)      // tie -> even
        src.shutdown()
    }
}
