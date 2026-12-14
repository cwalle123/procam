package com.cwalle.procam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.hardware.camera2.CameraMetadata
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraController.Ui {
    private lateinit var cc: CameraController
    private lateinit var preview: AutoFitTextureView
    private lateinit var overlay: OverlayView
    private lateinit var readout: TextView
    private lateinit var sceneText: TextView
    private lateinit var busyText: TextView
    private lateinit var modeBtn: TextView
    private lateinit var lensBtn: TextView
    private lateinit var capsBtn: TextView
    private lateinit var shutter: View
    private lateinit var thumb: ImageView
    private lateinit var manualPanel: LinearLayout
    private var orient: OrientationEventListener? = null
    private var lastUri: Uri? = null
    private val sound = MediaActionSound()
    private var shownSummary = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        preview = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        readout = findViewById(R.id.readout)
        sceneText = findViewById(R.id.scene)
        busyText = findViewById(R.id.busy)
        modeBtn = findViewById(R.id.modeBtn)
        lensBtn = findViewById(R.id.lensBtn)
        capsBtn = findViewById(R.id.capsBtn)
        shutter = findViewById(R.id.shutter)
        thumb = findViewById(R.id.thumb)
        manualPanel = findViewById(R.id.manualPanel)

        cc = CameraController(this, preview, this)
        if (cc.cams.isEmpty()) {
            readout.text = "No usable camera found"
            return
        }
        lensBtn.text = cc.cam.label
        modeBtn.setOnClickListener {
            cc.manual = !cc.manual
            modeBtn.text = if (cc.manual) "MANUAL" else "AUTO PRO"
            manualPanel.visibility = if (cc.manual) View.VISIBLE else View.GONE
            cc.refresh()
        }
        shutter.setOnClickListener { shoot() }
        lensBtn.setOnClickListener {
            cc.switchLens()
            lensBtn.text = cc.cam.label
            buildManualPanel()
        }
        capsBtn.setOnClickListener { showCaps() }
        thumb.setOnClickListener {
            lastUri?.let { u ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "image/jpeg")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (_: Exception) {}
            }
        }
        overlay.setOnLongClickListener { cc.clearFocus(); toast("Focus/metering back to auto"); true }
        overlay.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP && e.eventTime - e.downTime < 400) {
                val nx = (e.x - preview.left) / preview.width
                val ny = (e.y - preview.top) / preview.height
                if (nx in 0f..1f && ny in 0f..1f) {
                    overlay.showFocus(e.x, e.y)
                    cc.focusAt(nx, ny)
                }
                v.performClick()
            }
            false
        }
        buildManualPanel()
        orient = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o != ORIENTATION_UNKNOWN) cc.deviceOrientation = o
            }
        }
        sound.load(MediaActionSound.SHUTTER_CLICK)
    }

    override fun onResume() {
        super.onResume()
        if (cc.cams.isEmpty()) return
        orient?.enable()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            cc.start()
            if (!shownSummary) { shownSummary = true; toast(summary()) }
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (res.isEmpty() || res[0] != PackageManager.PERMISSION_GRANTED) readout.text = "Camera permission needed"
    }

    override fun onPause() {
        if (cc.cams.isNotEmpty()) cc.stop()
        orient?.disable()
        super.onPause()
    }

    override fun onDestroy() {
        sound.release()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0) shoot()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun shoot() {
        if (cc.cams.isEmpty()) return
        sound.play(MediaActionSound.SHUTTER_CLICK)
        overlay.flash()
        cc.takePicture()
    }

    private fun summary(): String {
        val c = cc.cam
        val mp = Caps.f1(c.jpegSize.width * c.jpegSize.height / 1e6)
        return "Scanned ${cc.cams.size} cameras · ${c.label} ${mp}MP · ISO ${c.isoRange.lower}–${c.isoRange.upper}" +
            " · manual ${if (c.manualSensor) "✓" else "✗"}"
    }

    private fun showCaps() {
        val tv = TextView(this).apply {
            text = cc.cams.joinToString("\n\n") { it.report() }
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(0xFFE0E0E0.toInt())
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Camera capability scan")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("OK", null)
            .show()
    }

    // ------------------------------------------------------------ manual controls

    private fun buildManualPanel() {
        manualPanel.removeAllViews()
        val m = ManualSettings()
        cc.man = m
        val c = cc.cam
        if (c.manualSensor) {
            val lo = c.isoRange.lower.toDouble(); val hi = c.isoRange.upper.toDouble()
            addRow(100, 0) { p ->
                m.iso = if (p == 0) null else (lo * (hi / lo).pow((p - 1) / 99.0)).roundToInt()
                "ISO   " + (m.iso?.toString() ?: "AUTO")
            }
            val tlo = max(c.expRange.lower, 125_000L).toDouble()
            val thi = min(c.expRange.upper, 1_000_000_000L).toDouble()
            addRow(100, 0) { p ->
                m.expNs = if (p == 0) null else (tlo * (thi / tlo).pow((p - 1) / 99.0)).toLong()
                "SHUT  " + (m.expNs?.let { Caps.fmtExp(it) } ?: "AUTO")
            }
        }
        if (c.manualFocus) addRow(100, 0) { p ->
            m.focus = if (p == 0) null else c.minFocus * (1f - (p - 1) / 99f)
            "FOCUS " + (m.focus?.let { Caps.fmtFocus(it) } ?: "AF")
        }
        val cl = c.compRange.lower; val cu = c.compRange.upper
        if (cu > cl) addRow(cu - cl, -cl) { p ->
            m.evSteps = p + cl
            val ev = (p + cl) * c.compStep
            "EV    " + (if (ev >= 0) "+" else "") + Caps.f1(ev)
        }
        val modes = c.awbModes.filter { it != CameraMetadata.CONTROL_AWB_MODE_OFF }
        if (modes.size > 1) addRow(modes.size - 1, max(0, modes.indexOf(CameraMetadata.CONTROL_AWB_MODE_AUTO))) { p ->
            m.awb = modes[p]
            "WB    " + Caps.awbName(modes[p])
        }
        val hint = TextView(this).apply {
            text = "Slide fully left = AUTO for that setting"
            setTextColor(0xFF777777.toInt()); textSize = 10f
            setPadding(0, dp(2), 0, dp(6))
        }
        manualPanel.addView(hint)
    }

    private fun addRow(steps: Int, initial: Int, onChange: (Int) -> String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tv = TextView(this).apply {
            setTextColor(0xFFFFD54F.toInt())
            typeface = Typeface.MONOSPACE
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(dp(130), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val sb = SeekBar(this).apply {
            max = steps
            progress = initial
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
        }
        tv.text = onChange(initial)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                tv.text = onChange(p)
                cc.refresh()
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        row.addView(tv)
        row.addView(sb)
        manualPanel.addView(row)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------ CameraController.Ui

    override fun onReadout(line1: String, line2: String) = runOnUiThread {
        readout.text = line1
        sceneText.text = line2
    }

    override fun onStatus(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    override fun onSaved(uri: Uri, thumb: Bitmap?) = runOnUiThread {
        lastUri = uri
        if (thumb != null) this.thumb.setImageBitmap(thumb)
    }

    override fun onBusy(msg: String?) = runOnUiThread {
        busyText.visibility = if (msg == null) View.GONE else View.VISIBLE
        busyText.text = msg ?: ""
        shutter.alpha = if (msg == null) 1f else 0.4f
    }

    override fun onPreviewSize(w: Int, h: Int) = runOnUiThread { preview.setAspectRatio(w, h) }
}
