package com.iosmaps.rea.flyover

/** Box-only JVM check: decodes live Apple tiles with the app decoder and dumps arrays for check_kotlin_vs_python.py. Skipped unless FLYOVER_CHECK is set. */
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
class FlyoverCodecCheckTest {
    @org.junit.Test fun decodeLiveTilesAndDump() {
    val env = System.getenv("FLYOVER_CHECK") ?: return   // box-only check: FLYOVER_CHECK="<outDir> <cacheDir> z/x/y ..."
    val args = env.split(" ")
    val out = File(args[0]); val cache = File(args[1])
    val src = AppleFlyoverSource(cache) { logLine("LOG $it") }
    val tiles = args.drop(2).map { it.split("/").map(String::toInt) }
    for ((z, x, y) in tiles) {
        val t0 = System.nanoTime()
        val t = src.loadTile(z, x, y)
        val ms = (System.nanoTime() - t0) / 1e6
        logLine("TILE $z/$x/$y heights=${t?.heights} layers=${t?.layers} parts=${t?.parts?.map { it.count }} splatVerts=${t?.splatVerts} load=${"%.0f".format(ms)}ms")
    }
    // per raw layer dumps for byte comparison with the Python decoder
    for (f in File(cache, "flyover-r3d").listFiles()!!.sortedBy { it.name }) {
        val raw = f.readBytes(); val base = File(out, f.nameWithoutExtension)
        if (f.name.startsWith("s100_")) {
            val p = f.nameWithoutExtension.split("_")
            val cells = R3dCodec.heightCells(raw, p[2].toInt(), p[3].toInt()).map { "${it ushr 16},${(it ushr 8) and 255},${it and 255}" }.sorted()
            File("$base.cells.txt").writeText(cells.joinToString("\n")); continue
        }
        if (!R3dCodec.isR3d(raw)) continue
        val t0 = System.nanoTime()
        val s = R3dCodec.dissect(raw); val heic = R3dCodec.findHeicPayloads(raw)
        val m = R3dCodec.decodeMesh(raw, s, heic.firstOrNull()); val soup = R3dCodec.decodeSoup(raw, s); val g = R3dCodec.georeference(raw)
        val ms = (System.nanoTime() - t0) / 1e6
        fun fl(a: FloatArray) = le(a.size * 4).also { b -> a.forEach { b.putInt(java.lang.Float.floatToRawIntBits(it)) } }.array()
        fun il(a: IntArray) = le(a.size * 4).also { b -> a.forEach { b.putInt(it) } }.array()
        if (m != null) { File("$base.pos").writeBytes(fl(m.positions)); File("$base.faces").writeBytes(il(m.faces)); File("$base.uv").writeBytes(fl(m.uv)); File("$base.uvi").writeBytes(il(m.uvIndices)) }
        File("$base.sxyz").writeBytes(fl(soup.xyz)); File("$base.sattr").writeBytes(fl(soup.attrs))
        File("$base.geo").writeBytes(le(96).also { b -> g.forEach { b.putDouble(it) } }.array())
        File("$base.heic").writeBytes(heic.fold(ByteArray(0)) { a, h -> a + h })
        logLine("DECODE ${f.name} faces=${m?.faces?.size?.div(3)} splats=${soup.count} heic=${heic.size} ${"%.0f".format(ms)}ms")
    }
    src.shutdown()
    }
    private val logFile by lazy { File(System.getenv("FLYOVER_CHECK")!!.split(" ")[0], "kotlin.log") }
    private fun logLine(s: String) { logFile.appendText(s + "\n") }
}
