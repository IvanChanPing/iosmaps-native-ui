package com.iosmaps.rea

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.os.Build
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.LatLng
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.concurrent.thread
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * FlyoverOverlayView — transparent GLES3 surface over the NavigationView that draws the real
 * Apple Flyover textured building mesh (decoded off-device, bundled in assets/flyover/nyc.mesh +
 * nyc.png) pinned onto Google's satellite map at the Manhattan test site (40.7454,-74.0033).
 *
 * WHAT it is: the "Apple 3D on Google satellite" layer, test slice #1 (one z17 tile). Created in
 * MainActivity after the map; publishCamera() calls [onCameraChanged] on every camera move.
 *
 * HOW it pins: Google's Projection only maps GROUND lat/lon -> screen px (no camera matrix exposed),
 * so each camera change projects 4 ground corners via toScreenLocation and solves a 3x3 homography H
 * (local metres east,north -> screen px). The GL thread applies H per vertex (exact for a planar ground
 * under perspective) and offsets each vertex up the screen by heightAboveGround * sin(tilt)/metresPerPixel.
 * The height offset is an APPROXIMATION (verticals are affine, not perspective-foreshortened, since the
 * SDK hides its camera) — buildings stand and stay ground-pinned. +3.1 m north correction baked into the asset.
 *
 * Verification: builds; ON-DEVICE pinning + texture render UNVERIFIED — user installs; camera samples and
 * any shader/GL error upload to <DIAG_HOST>/imelog/iosmaps-flyover.
 */
class FlyoverOverlayView(context: Context) : GLSurfaceView(context) {
    private val renderer = MeshRenderer(context)

    init {
        setEGLContextClientVersion(3)
        setZOrderMediaOverlay(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        setEGLConfigChooser(8, 8, 8, 8, 16, 8)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        isClickable = false
        isFocusable = false
    }

    /**
     * Pin the mesh to Google's current frame. Projects 4 ground corners around the mesh centre to screen
     * pixels (toScreenLocation embodies zoom/tilt/bearing/perspective), hands the GL thread the 4 metre->px
     * correspondences + sin(tilt)/metresPerPixel. Main thread; cheap (4 projections, no per-vertex work here).
     */
    fun onCameraChanged(map: GoogleMap) {
        val m = renderer.asset ?: return
        val cam = map.cameraPosition
        val mLat = 111320.0
        val mLon = 111320.0 * cos(Math.toRadians(m.centreLat))
        val dMetres = 150.0
        val src = FloatArray(8); val dst = FloatArray(8)
        val signs = arrayOf(-1.0 to -1.0, 1.0 to -1.0, 1.0 to 1.0, -1.0 to 1.0)
        for (i in 0 until 4) {
            val (se, sn) = signs[i]
            val e = se * dMetres; val n = sn * dMetres
            val lat = m.centreLat + n / mLat; val lon = m.centreLon + e / mLon
            val p = map.projection.toScreenLocation(LatLng(lat, lon))
            src[i * 2] = e.toFloat(); src[i * 2 + 1] = n.toFloat()
            dst[i * 2] = p.x.toFloat(); dst[i * 2 + 1] = p.y.toFloat()
        }
        val h = solveHomography(src, dst) ?: return
        val mpp = 40075016.686 * cos(Math.toRadians(m.centreLat)) /
            (256.0 * 2.0.pow(cam.zoom.toDouble()) * resources.displayMetrics.density)
        renderer.update(h, (sin(Math.toRadians(cam.tilt.toDouble())) / mpp).toFloat(), mLon.toFloat(), mLat.toFloat())
        requestRender()
        FlyoverCameraUpload.post("lat=${cam.target.latitude},lon=${cam.target.longitude},zoom=${cam.zoom},tilt=${cam.tilt},bearing=${cam.bearing},mpp=${"%.3f".format(mpp)}")
    }

    /** DLT homography (e,n)->(sx,sy) from 4 correspondences; returns column-major mat3 (h33=1) or null. */
    private fun solveHomography(s: FloatArray, d: FloatArray): FloatArray? {
        val a = Array(8) { DoubleArray(9) }
        for (i in 0 until 4) {
            val x = s[i * 2].toDouble(); val y = s[i * 2 + 1].toDouble()
            val u = d[i * 2].toDouble(); val v = d[i * 2 + 1].toDouble()
            a[i * 2] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
            a[i * 2 + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
        }
        for (c in 0 until 8) {
            var piv = c
            for (r in c + 1 until 8) if (kotlin.math.abs(a[r][c]) > kotlin.math.abs(a[piv][c])) piv = r
            if (kotlin.math.abs(a[piv][c]) < 1e-9) return null
            val tmp = a[c]; a[c] = a[piv]; a[piv] = tmp
            for (r in 0 until 8) {
                if (r == c) continue
                val f = a[r][c] / a[c][c]
                for (k in c until 9) a[r][k] -= f * a[c][k]
            }
        }
        val hh = FloatArray(9)
        for (i in 0 until 8) hh[i] = (a[i][8] / a[i][i]).toFloat()
        hh[8] = 1f
        return floatArrayOf(hh[0], hh[3], hh[6], hh[1], hh[4], hh[7], hh[2], hh[5], hh[8])
    }

    private class Frame(val h: FloatArray, val heightScale: Float, val mLon: Float, val mLat: Float)
    class Asset(val verts: ByteBuffer, val count: Int, val centreLat: Double, val centreLon: Double)

    private class MeshRenderer(val context: Context) : Renderer {
        @Volatile var asset: Asset? = null
        @Volatile private var frame: Frame? = null
        private var program = 0; private var vbo = 0; private var tex = 0; private var uploaded = false
        private var vw = 1; private var vh = 1
        private var uH = 0; private var uHS = 0; private var uVP = 0; private var uC = 0; private var uTex = 0

        init { loadAsset() }

        private fun loadAsset() { thread(isDaemon = true) {
            runCatching {
                val b = context.assets.open("flyover/nyc.mesh").readBytes()
                val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
                val magic = ByteArray(4); bb.get(magic)
                val n = bb.int; val clat = bb.double; val clon = bb.double; bb.double; bb.double
                val data = ByteBuffer.allocateDirect(n * 5 * 4).order(ByteOrder.nativeOrder())
                data.put(b, bb.position(), n * 5 * 4); data.position(0)
                asset = Asset(data, n, clat, clon)
            }.onFailure { FlyoverCameraUpload.post("asset load error ${it.message}") }
        } }

        fun update(h: FloatArray, heightScale: Float, mLon: Float, mLat: Float) { frame = Frame(h, heightScale, mLon, mLat) }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val vs = compile(GLES30.GL_VERTEX_SHADER, """#version 300 es
                layout(location=0) in vec2 latlon; layout(location=1) in float hAG; layout(location=2) in vec2 uv;
                uniform mat3 uH; uniform float uHS; uniform vec4 uVP;
                uniform vec2 uCentre; out vec2 vUv;
                void main(){
                  float e=(latlon.y-uCentre.y)*uVP.z; float n=(latlon.x-uCentre.x)*uVP.w;
                  vec3 p=uH*vec3(e,n,1.0); float sx=p.x/p.z; float sy=p.y/p.z - hAG*uHS;
                  float cx=2.0*sx/uVP.x-1.0; float cy=1.0-2.0*sy/uVP.y;
                  gl_Position=vec4(cx,cy,1.0-2.0*(sy/uVP.y),1.0); vUv=uv; }""")
            val fs = compile(GLES30.GL_FRAGMENT_SHADER, """#version 300 es
                precision mediump float; in vec2 vUv; uniform sampler2D uTex; out vec4 color;
                void main(){ color=texture(uTex, vec2(vUv.x, 1.0-vUv.y)); }""")
            program = GLES30.glCreateProgram(); GLES30.glAttachShader(program, vs); GLES30.glAttachShader(program, fs)
            GLES30.glLinkProgram(program); checkLink(program); GLES30.glDeleteShader(vs); GLES30.glDeleteShader(fs)
            uH = GLES30.glGetUniformLocation(program, "uH"); uHS = GLES30.glGetUniformLocation(program, "uHS")
            uVP = GLES30.glGetUniformLocation(program, "uVP"); uC = GLES30.glGetUniformLocation(program, "uCentre")
            uTex = GLES30.glGetUniformLocation(program, "uTex")
            val ids = IntArray(1); GLES30.glGenBuffers(1, ids, 0); vbo = ids[0]; uploaded = false
            val t = IntArray(1); GLES30.glGenTextures(1, t, 0); tex = t[0]
            runCatching {
                val bmp = BitmapFactory.decodeStream(context.assets.open("flyover/nyc.png"))
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0); bmp.recycle()
            }.onFailure { FlyoverCameraUpload.post("tex error ${it.message}") }
            GLES30.glClearColor(0f, 0f, 0f, 0f); GLES30.glEnable(GLES30.GL_DEPTH_TEST); GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { vw = max(1, w); vh = max(1, h); GLES30.glViewport(0, 0, w, h) }

        override fun onDrawFrame(gl: GL10?) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
            val a = asset ?: return; val fr = frame ?: return
            GLES30.glUseProgram(program)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
            if (!uploaded) { GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, a.count * 20, a.verts, GLES30.GL_STATIC_DRAW); uploaded = true }
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 20, 0); GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(1, 1, GLES30.GL_FLOAT, false, 20, 8); GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, 20, 12); GLES30.glEnableVertexAttribArray(2)
            GLES30.glUniformMatrix3fv(uH, 1, false, fr.h, 0)
            GLES30.glUniform1f(uHS, fr.heightScale)
            GLES30.glUniform4f(uVP, vw.toFloat(), vh.toFloat(), fr.mLon, fr.mLat)
            GLES30.glUniform2f(uC, a.centreLat.toFloat(), a.centreLon.toFloat())
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex); GLES30.glUniform1i(uTex, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, a.count)
            GLES30.glDisableVertexAttribArray(0); GLES30.glDisableVertexAttribArray(1); GLES30.glDisableVertexAttribArray(2)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            val e = GLES30.glGetError(); if (e != 0) FlyoverCameraUpload.post("gl error $e")
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type); GLES30.glShaderSource(s, src); GLES30.glCompileShader(s)
            val ok = IntArray(1); GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { GLES30.glGetShaderInfoLog(s) }; return s
        }
        private fun checkLink(id: Int) {
            val ok = IntArray(1); GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { GLES30.glGetProgramInfoLog(id) }
        }
    }
}

/**
 * Purpose: deliver each camera sample to the existing box collector without main-thread I/O.
 * Invocation: FlyoverOverlayView.onCameraChanged. Contract: one daemon worker, 128-line drop-oldest
 * queue, 2 s network timeouts, and no user-couriered diagnostics. Failed samples are discarded.
 * Verification: code path reviewed; collector receipt from a device UNVERIFIED.
 */
private object FlyoverCameraUpload {
    private val queue = ArrayBlockingQueue<String>(128)
    private val worker = thread(name = "FlyoverCameraUpload", isDaemon = true) {
        while (true) {
            val line = queue.take()
            runCatching {
                (URL("${BuildConfig.DIAG_HOST}/imelog/iosmaps-flyover").openConnection() as HttpURLConnection).run {
                    requestMethod = "POST"; doOutput = true; connectTimeout = 2000; readTimeout = 2000
                    setRequestProperty("X-Device", Build.MODEL)
                    outputStream.use { it.write(line.toByteArray(Charsets.UTF_8)) }
                    responseCode
                    disconnect()
                }
            }
        }
    }

    fun post(line: String) {
        worker.isAlive
        if (!queue.offer(line)) { queue.poll(); queue.offer(line) }
    }
}
