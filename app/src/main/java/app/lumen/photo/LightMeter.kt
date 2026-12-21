package app.lumen.photo

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Reflected-light meter. The camera's auto-exposure meters the scene; every
 * frame we read back the exposure it chose (shutter, ISO, aperture) and hand
 * it to the page, which turns it into EV at ISO 100.
 *
 * The preview is a native view floated over the WebView at the rectangle the
 * page reports, clipped so it never covers the header or tab bar.
 */
class LightMeter(
    private val context: Context,
    parent: FrameLayout,
    private val onReading: (JSONObject) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val container = FrameLayout(context).apply { visibility = View.GONE; setBackgroundColor(Color.BLACK) }
    private val texture = TextureView(context)
    private val reticle = Reticle(context)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest.Builder? = null
    private var chars: CameraCharacteristics? = null
    private var previewSize = Size(1280, 960)
    private var wanted = false
    private var opening = false
    private var locked = false
    private var mode = "average"
    private var spot = PointF(0.5f, 0.5f)
    private var lastSent = 0L
    private var reportedMissing = false
    private var wbMode = "auto"          // "auto": camera AWB estimate (no card) · "card": daylight-locked, sample the centre
    private var lastCard = 0L

    init {
        container.addView(texture, FrameLayout.LayoutParams(-1, -1))
        container.addView(reticle, FrameLayout.LayoutParams(-1, -1))
        parent.addView(container, FrameLayout.LayoutParams(1, 1))
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { if (wanted) open() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { transform(); applyRegions() }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { close(); return true }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        @SuppressLint("ClickableViewAccessibility")
        container.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP && v.width > 0 && v.height > 0) {
                if (mode != "spot") setMode("spot")
                spot = PointF((e.x / v.width).coerceIn(0f, 1f), (e.y / v.height).coerceIn(0f, 1f))
                reticle.set(spot, mode)
                applyRegions()
            }
            true
        }
        reticle.set(spot, mode)
    }

    /** Position in px relative to the WebView; clip is the visible vertical slice. */
    fun setRect(x: Int, y: Int, w: Int, h: Int, clipTop: Int, clipBottom: Int) {
        val lp = container.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.height != h) { lp.width = w; lp.height = h; container.layoutParams = lp }
        container.translationX = x.toFloat()
        container.translationY = y.toFloat()
        container.clipBounds = Rect(0, clipTop.coerceAtLeast(0), w, clipBottom.coerceAtMost(h))
        if (wanted) container.visibility = if (clipBottom - clipTop > 4) View.VISIBLE else View.INVISIBLE
    }

    fun start() {
        wanted = true
        container.visibility = View.VISIBLE
        if (texture.isAvailable) open()
    }

    fun stop() { wanted = false; close(); container.visibility = View.GONE }
    fun pause() = close()
    fun resume() { if (wanted && texture.isAvailable) open() }

    fun setLock(on: Boolean) {
        locked = on
        request?.set(CaptureRequest.CONTROL_AE_LOCK, on)
        repeat()
    }

    fun setWbMode(m: String) {
        wbMode = if (m == "card") "card" else "auto"
        request?.set(CaptureRequest.CONTROL_AWB_MODE,
            if (wbMode == "card") CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT else CaptureRequest.CONTROL_AWB_MODE_AUTO)
        repeat()
    }

    fun setMode(m: String) {
        mode = if (m in setOf("average", "center", "spot")) m else "average"
        if (mode != "spot") spot = PointF(0.5f, 0.5f)
        reticle.set(spot, mode)
        applyRegions()
    }

    @SuppressLint("MissingPermission") // caller checks CAMERA permission first
    private fun open() {
        if (device != null || opening) return
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = try {
            mgr.cameraIdList.firstOrNull {
                mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: mgr.cameraIdList.firstOrNull()
        } catch (e: Exception) { null }
        if (id == null) { onError("No camera found"); return }
        val c = mgr.getCameraCharacteristics(id)
        chars = c
        val sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)
        previewSize = sizes
            ?.filter { it.width * 3 == it.height * 4 && it.width <= 1600 }
            ?.maxByOrNull { it.width }
            ?: sizes?.firstOrNull { it.width <= 1920 } ?: Size(1280, 960)
        transform()
        val t = HandlerThread("lumen-meter").also { it.start() }
        thread = t
        handler = Handler(t.looper)
        opening = true
        try {
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) { opening = false; device = cam; startSession(cam) }
                override fun onDisconnected(cam: CameraDevice) { opening = false; cam.close(); device = null }
                override fun onError(cam: CameraDevice, error: Int) {
                    opening = false; cam.close(); device = null
                    onError(if (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE || error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE) "Camera is busy in another app" else "Camera error ($error)")
                }
            }, handler)
        } catch (e: Exception) {
            opening = false
            onError("Can't open the camera: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun startSession(cam: CameraDevice) {
        val st = texture.surfaceTexture ?: return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surface = Surface(st)
        try {
            cam.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    request = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        set(CaptureRequest.CONTROL_AWB_MODE, if (wbMode == "card") CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT else CaptureRequest.CONTROL_AWB_MODE_AUTO)
                        val afModes = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
                        if (CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.CONTROL_AE_LOCK, locked)
                    }
                    applyRegions()
                    repeat()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { onError("Camera preview failed to start") }
            }, handler)
        } catch (e: Exception) { onError("Camera preview failed: ${e.message}") }
    }

    private val results = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, r: TotalCaptureResult) {
            val now = System.currentTimeMillis()
            if (now - lastSent < 180) return
            lastSent = now
            val t = r.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = r.get(CaptureResult.SENSOR_SENSITIVITY)
            if (t == null || iso == null || t <= 0 || iso <= 0) {
                if (!reportedMissing) { reportedMissing = true; onError("no-metadata") }
                return
            }
            val boost = r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
            val n = r.get(CaptureResult.LENS_APERTURE)
                ?: chars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f
            onReading(JSONObject().apply {
                put("t", t / 1e9)
                put("iso", iso * boost / 100.0)
                put("n", n.toDouble())
                put("ae", r.get(CaptureResult.CONTROL_AE_STATE) ?: -1)
                put("locked", locked)
                if (wbMode == "auto") illuminant(r)?.let { (cct, xy) -> put("cct", cct); put("x", xy.first); put("y", xy.second) }
                put("awb", r.get(CaptureResult.CONTROL_AWB_STATE) ?: -1)
            })
            if (wbMode == "card" && now - lastCard > 300) { lastCard = now; sampleCentre() }
        }
    }

    /** Average colour in the middle of the frame (grey-card mode, AWB fixed at daylight). */
    private fun sampleCentre() = texture.post {
        val bmp = try { texture.getBitmap(48, 36) } catch (_: Exception) { null } ?: return@post
        var rs = 0L; var gs = 0L; var bs = 0L; var n = 0
        for (y in 12 until 24) for (x in 17 until 31) {
            val c = bmp.getPixel(x, y)
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val mx = maxOf(r, g, b)
            if (mx in 13..249) { rs += r; gs += g; bs += b; n++ }
        }
        bmp.recycle()
        if (n > 20) onReading(JSONObject().apply { put("card", org.json.JSONArray(listOf(rs.toDouble() / n, gs.toDouble() / n, bs.toDouble() / n))) })
    }

    // ---- colour temperature from the camera's own white-balance estimate (DNG-style) ----
    private fun mat(t: ColorSpaceTransform?): Array<DoubleArray>? =
        t?.let { m -> Array(3) { row -> DoubleArray(3) { col -> m.getElement(col, row).toDouble() } } }
    private fun mul(a: Array<DoubleArray>, b: Array<DoubleArray>) =
        Array(3) { i -> DoubleArray(3) { j -> (0..2).sumOf { k -> a[i][k] * b[k][j] } } }
    private fun mulv(a: Array<DoubleArray>, v: DoubleArray) = DoubleArray(3) { i -> (0..2).sumOf { k -> a[i][k] * v[k] } }
    private fun mix(a: Array<DoubleArray>, b: Array<DoubleArray>, w: Double) =
        Array(3) { i -> DoubleArray(3) { j -> a[i][j] * w + b[i][j] * (1 - w) } }
    private fun inv(m: Array<DoubleArray>): Array<DoubleArray>? {
        val (a, b, c) = m[0].toList(); val (d, e, f) = m[1].toList(); val (g, h, k) = m[2].toList()
        val det = a * (e * k - f * h) - b * (d * k - f * g) + c * (d * h - e * g)
        if (kotlin.math.abs(det) < 1e-12) return null
        return arrayOf(
            doubleArrayOf((e * k - f * h) / det, (c * h - b * k) / det, (b * f - c * e) / det),
            doubleArrayOf((f * g - d * k) / det, (a * k - c * g) / det, (c * d - a * f) / det),
            doubleArrayOf((d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det))
    }
    private fun illuminantK(code: Int) = when (code) {
        3 -> 2850.0; 17 -> 2856.0; 24 -> 3200.0; 15 -> 3450.0; 2, 14 -> 4150.0; 18 -> 4874.0; 13 -> 5000.0; 23 -> 5003.0
        20 -> 5503.0; 1, 4, 9 -> 5500.0; 12 -> 6430.0; 21, 10 -> 6504.0; 19 -> 6774.0; 22, 11 -> 7504.0; else -> 0.0
    }
    private fun mccamy(x: Double, y: Double): Double { val n = (x - 0.3320) / (0.1858 - y); return 449 * n * n * n + 3525 * n * n + 6823.3 * n + 5520.33 }

    private fun illuminant(r: TotalCaptureResult): Pair<Double, Pair<Double, Double>>? {
        val c = chars ?: return null
        val neutral = r.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.map { it.toDouble() }?.toDoubleArray()
            ?: r.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { g ->
                doubleArrayOf(1.0 / g.red, 2.0 / (g.greenEven + g.greenOdd), 1.0 / g.blue)
            } ?: return null
        if (neutral.any { it <= 0 || it.isNaN() }) return null
        val cm1 = mat(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)) ?: return null
        val cm2 = mat(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)) ?: cm1
        val eye = Array(3) { i -> DoubleArray(3) { j -> if (i == j) 1.0 else 0.0 } }
        val cal1 = mat(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)) ?: eye
        val cal2 = mat(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)) ?: cal1
        val t1 = illuminantK(c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt() ?: 0).takeIf { it > 0 } ?: 2856.0
        val t2 = illuminantK(c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 0).takeIf { it > 0 } ?: 6504.0
        var cct = 5000.0; var xy = 0.3457 to 0.3585
        for (iteration in 0 until 4) {
            val w = if (t1 == t2) 1.0 else ((1 / cct - 1 / t2) / (1 / t1 - 1 / t2)).coerceIn(0.0, 1.0)
            val xyzToCam = mul(mix(cal1, cal2, w), mix(cm1, cm2, w))
            val camToXyz = inv(xyzToCam) ?: return null
            val xyz = mulv(camToXyz, neutral)
            val sum = xyz.sum(); if (sum <= 0) return null
            xy = xyz[0] / sum to xyz[1] / sum
            cct = mccamy(xy.first, xy.second).coerceIn(1500.0, 20000.0)
        }
        return cct to xy
    }

    private fun repeat() {
        val s = session ?: return
        val b = request ?: return
        try { s.setRepeatingRequest(b.build(), results, handler) } catch (_: Exception) {}
    }

    /** Map the metering mode / tap point (view coords) onto the sensor. */
    private fun applyRegions() {
        val c = chars ?: return
        val b = request ?: return
        if ((c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) < 1) return
        val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val vw = container.width.toFloat().coerceAtLeast(1f)
        val vh = container.height.toFloat().coerceAtLeast(1f)
        // the view shows a centre crop of the (portrait) frame: widen the point accordingly
        val cw = previewSize.height.toFloat(); val ch = previewSize.width.toFloat()
        val s = max(vw / cw, vh / ch)
        val fx = (vw / s) / cw; val fy = (vh / s) / ch
        val u = 0.5f + (spot.x - 0.5f) * fx
        val v = 0.5f + (spot.y - 0.5f) * fy
        val (sx, sy) = when (c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) {
            90 -> v to (1 - u)
            270 -> (1 - v) to u
            180 -> (1 - u) to (1 - v)
            else -> u to v
        }
        val rect = if (mode == "average") {
            Rect(0, 0, active.width() - 1, active.height() - 1)
        } else {
            val half = (min(active.width(), active.height()) * (if (mode == "spot") 0.05f else 0.18f)).roundToInt()
            val cx = (sx * active.width()).roundToInt(); val cy = (sy * active.height()).roundToInt()
            Rect((cx - half).coerceAtLeast(0), (cy - half).coerceAtLeast(0),
                (cx + half).coerceAtMost(active.width() - 1), (cy + half).coerceAtMost(active.height() - 1))
        }
        b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)))
        repeat()
    }

    /** Centre-crop the portrait camera image into the view. */
    private fun transform() {
        texture.post {
            val vw = texture.width.toFloat(); val vh = texture.height.toFloat()
            if (vw <= 0 || vh <= 0) return@post
            val cw = previewSize.height.toFloat(); val ch = previewSize.width.toFloat()
            val sx = vw / cw; val sy = vh / ch; val s = max(sx, sy)
            texture.setTransform(Matrix().apply { setScale(s / sx, s / sy, vw / 2, vh / 2) })
        }
    }

    private fun close() {
        opening = false
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        session = null; device = null; request = null
        thread?.quitSafely(); thread = null; handler = null
    }

    /** Draws the metering area: brackets (average), circle (center) or spot ring. */
    private class Reticle(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * d; color = 0xE6FFFFFF.toInt() }
        private val amber = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * d; color = 0xFFFFB547.toInt() }
        private var p = PointF(0.5f, 0.5f)
        private var m = "average"
        fun set(point: PointF, mode: String) { p = point; m = mode; postInvalidate() }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            when (m) {
                "spot" -> { val r = min(w, h) * 0.07f; c.drawCircle(p.x * w, p.y * h, r, amber); c.drawCircle(p.x * w, p.y * h, 2.5f * d, amber) }
                "center" -> c.drawCircle(w / 2, h / 2, min(w, h) * 0.24f, white)
                else -> {
                    val l = 22 * d; val i = 12 * d
                    for ((x, y, dx, dy) in listOf(
                        listOf(i, i, 1f, 1f), listOf(w - i, i, -1f, 1f), listOf(i, h - i, 1f, -1f), listOf(w - i, h - i, -1f, -1f))) {
                        c.drawLine(x, y, x + dx * l, y, white); c.drawLine(x, y, x, y + dy * l, white)
                    }
                }
            }
        }
    }
}
