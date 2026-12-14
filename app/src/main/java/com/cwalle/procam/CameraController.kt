package com.cwalle.procam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.Face
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeler
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

class ManualSettings {
    @Volatile var iso: Int? = null
    @Volatile var expNs: Long? = null
    @Volatile var focus: Float? = null
    @Volatile var evSteps = 0
    @Volatile var awb = CameraMetadata.CONTROL_AWB_MODE_AUTO
}

class CameraController(
    private val ctx: Context,
    private val texture: AutoFitTextureView,
    private val ui: Ui,
) {
    interface Ui {
        fun onReadout(line1: String, line2: String)
        fun onStatus(msg: String)
        fun onSaved(uri: Uri, thumb: Bitmap?)
        fun onBusy(msg: String?)
        fun onPreviewSize(w: Int, h: Int)
    }

    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val cams: List<CamInfo> = Caps.list(mgr)
    private var camIndex = 0
    val cam: CamInfo get() = cams[camIndex]

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val worker = Executors.newSingleThreadExecutor()
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var analysisReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var running = false

    private val analyzer = SceneAnalyzer()
    val tuner = ProTuner()
    private var labeler: ImageLabeler? = null
    @Volatile private var labeling = false
    private var lastLabelAt = 0L

    @Volatile var manual = false
    @Volatile var man = ManualSettings()
    @Volatile var deviceOrientation = 0

    @Volatile private var curIso = 100
    @Volatile private var curExp = 16_000_000L
    @Volatile private var autoIso = 100
    @Volatile private var autoExp = 16_000_000L
    @Volatile private var curFocus = 0f
    @Volatile private var curAperture = 0f
    @Volatile private var faces: Array<Face> = emptyArray()
    private var tapRegion: MeteringRectangle? = null
    private var repeatingKey = ""
    private var lastReadout = 0L
    @Volatile private var busy = false
    private var collector: ((ByteArray) -> Unit)? = null
    private var shotId = 0

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        if (running || cams.isEmpty()) return
        running = true
        thread = HandlerThread("cam").also { it.start() }
        handler = Handler(thread!!.looper)
        labeler = ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.6f).build())
        if (texture.isAvailable) open() else texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = open()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
    }

    fun stop() {
        running = false
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        analysisReader?.close(); analysisReader = null
        jpegReader?.close(); jpegReader = null
        previewSurface?.release(); previewSurface = null
        labeler?.close(); labeler = null
        thread?.quitSafely(); thread = null; handler = null
        collector = null
        if (busy) { busy = false; ui.onBusy(null) }
    }

    fun switchLens() {
        if (cams.size < 2) return
        stop()
        camIndex = (camIndex + 1) % cams.size
        man = ManualSettings()
        tapRegion = null
        faces = emptyArray()
        start()
    }

    fun refresh() { handler?.post { updateRepeating(true) } }

    @SuppressLint("MissingPermission")
    private fun open() {
        if (!running) return
        val p = cam.previewSize
        ui.onPreviewSize(p.height, p.width) // portrait: swap
        try {
            mgr.openCamera(cam.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (!running) { d.close(); return }
                    device = d
                    createSession()
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); device = null }
                override fun onError(d: CameraDevice, error: Int) {
                    d.close(); device = null
                    ui.onStatus("Camera error $error")
                }
            }, handler)
        } catch (e: Exception) {
            ui.onStatus("Open failed: ${e.message}")
        }
    }

    private fun createSession() {
        val d = device ?: return
        val st = texture.surfaceTexture ?: return
        val c = cam
        st.setDefaultBufferSize(c.previewSize.width, c.previewSize.height)
        val ps = Surface(st)
        previewSurface = ps
        val ar = ImageReader.newInstance(c.analysisSize.width, c.analysisSize.height, ImageFormat.YUV_420_888, 3)
        ar.setOnImageAvailableListener({ r -> onAnalysis(r) }, handler)
        val jr = ImageReader.newInstance(c.jpegSize.width, c.jpegSize.height, ImageFormat.JPEG, 5)
        jr.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage()
            if (img != null) {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                img.close()
                collector?.invoke(bytes)
            }
        }, handler)
        analysisReader = ar
        jpegReader = jr
        try {
            @Suppress("DEPRECATION")
            d.createCaptureSession(listOf(ps, ar.surface, jr.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    updateRepeating(true)
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { ui.onStatus("Camera session failed") }
            }, handler)
        } catch (e: Exception) {
            ui.onStatus("Session error: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- live analysis + tuning

    private fun onAnalysis(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        val now = SystemClock.elapsedRealtime()
        var nv21: ByteArray? = null
        val stats = try {
            val s = analyzer.analyze(img)
            if (!labeling && labeler != null && now - lastLabelAt > 1200) nv21 = SceneAnalyzer.toNv21(img)
            s
        } finally {
            img.close()
        }
        val lb = labeler
        val bytes = nv21
        if (bytes != null && lb != null) {
            labeling = true
            lastLabelAt = now
            val sz = cam.analysisSize
            lb.process(InputImage.fromByteArray(bytes, sz.width, sz.height, cam.sensorOrientation, InputImage.IMAGE_FORMAT_NV21))
                .addOnSuccessListener { list ->
                    tuner.labels = list.sortedByDescending { it.confidence }.take(3).map { it.text }
                }
                .addOnCompleteListener { labeling = false }
        }
        if (manual) tuner.stats = stats
        else tuner.update(stats, autoIso, autoExp, curFocus, faces.size, cam)
        updateRepeating(false)
    }

    private fun stateKey(): String {
        val f = if (manual) null else faces.firstOrNull()?.bounds
        val fk = f?.let { "${it.centerX() / 150},${it.centerY() / 150},${it.width() / 150}" } ?: "-"
        val tk = tapRegion?.rect?.toShortString() ?: "-"
        return if (manual) {
            val m = man
            "M${m.iso}|${m.expNs}|${m.focus}|${m.evSteps}|${m.awb}|$tk"
        } else {
            val d = tuner.decision
            "A${d.evSteps}|${d.awb}|$fk|$tk"
        }
    }

    private fun updateRepeating(force: Boolean) {
        val s = session ?: return
        val d = device ?: return
        val ps = previewSurface ?: return
        val ar = analysisReader ?: return
        val key = stateKey()
        if (!force && key == repeatingKey) return
        repeatingKey = key
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            b.addTarget(ar.surface)
            apply3A(b)
            s.setRepeatingRequest(b.build(), resultCb, handler)
        } catch (e: Exception) {
            ui.onStatus("Preview: ${e.message}")
        }
    }

    private fun meteringRegion(): MeteringRectangle? {
        tapRegion?.let { return it }
        if (manual) return null
        val f = faces.firstOrNull() ?: return null
        return MeteringRectangle(f.bounds, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    private fun apply3A(b: CaptureRequest.Builder) {
        val c = cam
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO)
        if (c.faceMode != 0) b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, c.faceMode)
        if (c.ois) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        meteringRegion()?.let { reg ->
            if (c.maxAfRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(reg))
            if (c.maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(reg))
        }
        if (manual) {
            val m = man
            if ((m.iso != null || m.expNs != null) && c.manualSensor) {
                val t = m.expNs ?: autoExp
                manualExposure(b, m.iso ?: autoIso, t)
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, m.evSteps)
            }
            val fd = m.focus
            if (fd != null && c.manualFocus) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, fd)
            } else {
                b.set(CaptureRequest.CONTROL_AF_MODE, c.afMode)
            }
            b.set(CaptureRequest.CONTROL_AWB_MODE, m.awb)
        } else {
            val d = tuner.decision
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, d.evSteps)
            b.set(CaptureRequest.CONTROL_AF_MODE, c.afMode)
            b.set(CaptureRequest.CONTROL_AWB_MODE, d.awb)
        }
    }

    private fun manualExposure(b: CaptureRequest.Builder, iso: Int, t: Long) {
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(cam.isoRange.lower, cam.isoRange.upper))
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t.coerceIn(cam.expRange.lower, cam.expRange.upper))
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(t, 33_333_333L))
    }

    private val resultCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, r: TotalCaptureResult) {
            r.get(CaptureResult.SENSOR_SENSITIVITY)?.let { curIso = it }
            r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { curExp = it }
            r.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { curFocus = it }
            r.get(CaptureResult.LENS_APERTURE)?.let { curAperture = it }
            if (r.get(CaptureResult.CONTROL_AE_MODE) != CameraMetadata.CONTROL_AE_MODE_OFF) {
                autoIso = curIso; autoExp = curExp
            }
            faces = r.get(CaptureResult.STATISTICS_FACES) ?: emptyArray()
            val now = SystemClock.elapsedRealtime()
            if (now - lastReadout > 200) { lastReadout = now; pushReadout() }
        }
    }

    private fun pushReadout() {
        val c = cam
        val evSteps = if (manual) man.evSteps else tuner.decision.evSteps
        val wb = Caps.awbName(if (manual) man.awb else tuner.decision.awb)
        val ap = if (curAperture > 0f) "f/${Caps.f1(curAperture.toDouble())}  " else ""
        val l1 = "ISO $curIso  ${Caps.fmtExp(curExp)}  ${ap}EV ${if (evSteps >= 0) "+" else ""}${Caps.f1(evSteps * c.compStep)}  $wb  ${Caps.fmtFocus(curFocus)}"
        val l2 = if (manual) "● MANUAL · ${c.label}" else tuner.summary(c, autoIso, autoExp)
        ui.onReadout(l1, l2)
    }

    // ---------------------------------------------------------------- tap to focus

    fun focusAt(nx: Float, ny: Float) {
        val h = handler ?: return
        h.post {
            val a = cam.active
            val (sx, sy) = when (cam.sensorOrientation) {
                90 -> ny to (1 - nx)
                270 -> (1 - ny) to nx
                180 -> (1 - nx) to (1 - ny)
                else -> nx to ny
            }
            val cx = (a.left + sx * a.width()).toInt()
            val cy = (a.top + sy * a.height()).toInt()
            val half = (min(a.width(), a.height()) * 0.08f).toInt()
            val rect = Rect(max(a.left, cx - half), max(a.top, cy - half), min(a.right - 1, cx + half), min(a.bottom - 1, cy + half))
            tapRegion = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1)
            updateRepeating(true)
            val d = device; val s = session; val ps = previewSurface
            if (d != null && s != null && ps != null) try {
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                b.addTarget(ps)
                apply3A(b)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                s.capture(b.build(), null, h)
            } catch (_: Exception) {}
        }
    }

    fun clearFocus() { handler?.post { tapRegion = null; updateRepeating(true) } }

    // ---------------------------------------------------------------- capture

    private fun jpegOrientation(): Int {
        val so = cam.sensorOrientation
        val dev = ((deviceOrientation + 45) / 90 * 90) % 360
        return if (cam.front) (so - dev + 360) % 360 else (so + dev) % 360
    }

    private val failCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(s: CameraCaptureSession, req: CaptureRequest, f: CaptureFailure) {
            if (collector != null) {
                collector = null
                done()
                ui.onStatus("Capture failed")
            }
        }
    }

    private fun done() {
        busy = false
        ui.onBusy(null)
    }

    fun takePicture() {
        val h = handler ?: return
        h.post {
            if (busy) return@post
            val s = session ?: return@post
            val d = device ?: return@post
            val plan = if (manual) ShotPlan.single() else tuner.plan(cam, autoIso, autoExp)
            busy = true
            val id = ++shotId
            val multi = plan.kind == ShotPlan.Kind.NIGHT || plan.kind == ShotPlan.Kind.HDR
            ui.onBusy(if (multi) "${plan.label}…  hold still" else null)
            try {
                if (multi) burst(s, d, plan, id) else single(s, d, plan, id)
            } catch (e: Exception) {
                collector = null
                done()
                ui.onStatus("Capture failed: ${e.message}")
            }
        }
    }

    private fun stillBuilder(d: CameraDevice): CaptureRequest.Builder {
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(jpegReader!!.surface)
        apply3A(b)
        cam.applyQuality(b)
        b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
        b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
        return b
    }

    private fun single(s: CameraCaptureSession, d: CameraDevice, plan: ShotPlan, id: Int) {
        val b = stillBuilder(d)
        if (plan.kind == ShotPlan.Kind.ACTION) {
            val (iso, t) = plan.exposures[0]
            manualExposure(b, iso, t)
        }
        collector = { bytes ->
            collector = null
            worker.execute { finishSingle(bytes) }
        }
        s.capture(b.build(), failCb, handler)
        timeout(id, 5000) { done(); ui.onStatus("Capture timed out") }
    }

    private fun burst(s: CameraCaptureSession, d: CameraDevice, plan: ShotPlan, id: Int) {
        val c = cam
        val focus = curFocus
        val reqs = plan.exposures.map { (iso, t) ->
            val b = stillBuilder(d)
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            manualExposure(b, iso, t)
            if (c.manualFocus) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
            }
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            b.build()
        }
        val frames = ArrayList<ByteArray>()
        collector = { bytes ->
            frames.add(bytes)
            if (frames.size == reqs.size) {
                collector = null
                val copy = ArrayList(frames)
                worker.execute { finishStack(copy, plan) }
            }
        }
        s.captureBurst(reqs, failCb, handler)
        timeout(id, 12000) {
            collector = null
            if (frames.isEmpty()) { done(); ui.onStatus("Burst timed out") }
            else { val copy = ArrayList(frames); worker.execute { finishStack(copy, plan) } }
        }
    }

    private fun timeout(id: Int, ms: Long, action: () -> Unit) {
        handler?.postDelayed({ if (busy && shotId == id && collector != null) action() }, ms)
    }

    private fun finishSingle(bytes: ByteArray) {
        try {
            val uri = Saver.saveJpeg(ctx, bytes)
            if (uri != null) ui.onSaved(uri, Saver.thumb(bytes)) else ui.onStatus("Save failed")
        } catch (e: Exception) {
            ui.onStatus("Save failed: ${e.message}")
        } finally {
            done()
        }
    }

    private fun finishStack(frames: List<ByteArray>, plan: ShotPlan) {
        try {
            val merged = if (frames.size < 2) null
            else if (plan.kind == ShotPlan.Kind.NIGHT) Stacker.night(frames) else Stacker.hdr(frames)
            if (merged == null) { finishSingle(frames[0]); return }
            val out = Saver.rotate(merged, Saver.exifRotation(frames[0]))
            val uri = Saver.saveBitmap(ctx, out)
            val thumb = Bitmap.createScaledBitmap(out, max(1, out.width / 16), max(1, out.height / 16), true)
            out.recycle()
            if (uri != null) ui.onSaved(uri, thumb) else ui.onStatus("Save failed")
            done()
        } catch (t: Throwable) {
            // Out of memory or merge failure: keep the reference frame rather than losing the shot.
            ui.onStatus("Merge failed, saved single frame")
            finishSingle(frames[0])
        }
    }
}
