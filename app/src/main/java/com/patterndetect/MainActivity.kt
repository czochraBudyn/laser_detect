package com.patterndetect

import android.Manifest
import android.app.Activity
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PointF
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast

class MainActivity : Activity(), CameraController.Listener {

    private lateinit var camera: CameraController
    private lateinit var surfaceView: SurfaceView
    private lateinit var overlay: OverlayView
    private lateinit var prefs: SharedPreferences
    private var tone: ToneGenerator? = null

    private lateinit var modeBtn: Button
    private lateinit var fpsBtn: Button
    private lateinit var redBtn: Button

    private var surfaceReady = false
    private var resumed = false
    private var started = false

    // analysis-thread state for merging one pulse seen over several frames
    private var lastHitTs = 0L

    @Volatile private var autoExposureNs = 0L
    @Volatile private var autoIso = 0
    @Volatile private var flip180 = false
    @Volatile private var lastBlobInfo = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("settings", MODE_PRIVATE)

        camera = try {
            CameraController(this, this)
        } catch (e: Exception) {
            Toast.makeText(this, "Camera init failed: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        loadSettings()
        buildUi()
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 80) } catch (_: Exception) { null }

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
        }

        val pw = camera.previewSize.width
        val ph = camera.previewSize.height
        val previewArea = FrameLayout(this)
        val aspect = AspectFrame(this, pw.toFloat() / ph)
        surfaceView = SurfaceView(this)
        overlay = OverlayView(this)
        aspect.addView(surfaceView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        aspect.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        previewArea.addView(aspect, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        root.addView(previewArea, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))

        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun row(vararg buttons: Button) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (b in buttons) r.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            controls.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        fun btn(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 13f
            setOnClickListener { onClick() }
        }

        modeBtn = btn("") { toggleMode() }
        fpsBtn = btn("") { toggleFps() }
        redBtn = btn("") { toggleRed() }
        controls.addView(modeBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        row(btn("Exp −") { stepExposure(-1) }, btn("Exp +") { stepExposure(1) })
        row(btn("ISO −") { stepIso(-1) }, btn("ISO +") { stepIso(1) })
        row(btn("Zoom −") { stepZoom(-1) }, btn("Zoom +") { stepZoom(1) })
        row(btn("Thr −") { stepThreshold(-5) }, btn("Thr +") { stepThreshold(5) })
        row(fpsBtn, redBtn)
        row(btn("Recalib") {
            camera.requestReset()
            Toast.makeText(this, "Relearning background", Toast.LENGTH_SHORT).show()
        }, btn("Clear") {
            overlay.hits.clear()
            lastBlobInfo = ""
            overlay.invalidate()
        })

        val scroll = ScrollView(this).apply { addView(controls) }
        val cw = (resources.displayMetrics.density * 190).toInt()
        root.addView(scroll, LinearLayout.LayoutParams(cw, MATCH_PARENT))

        root.setOnApplyWindowInsetsListener { v, insets ->
            val c = insets.getInsets(WindowInsets.Type.displayCutout())
            v.setPadding(c.left, c.top, c.right, c.bottom)
            insets
        }
        setContentView(root)
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                setZoom(camera.zoom * d.scaleFactor)
                return true
            }

            override fun onScaleEnd(d: ScaleGestureDetector) {
                saveSettings()
            }
        })
        overlay.setOnTouchListener { _, e ->
            pinch.onTouchEvent(e)
            true
        }

        surfaceView.holder.setFixedSize(pw, ph)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (width == pw && height == ph) {
                    surfaceReady = true
                    maybeStart()
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                stopCamera()
            }
        })
        refreshButtons()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        maybeStart()
    }

    override fun onPause() {
        resumed = false
        stopCamera()
        super.onPause()
    }

    override fun onDestroy() {
        tone?.release()
        tone = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                maybeStart()
            } else {
                Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun maybeStart() {
        if (started || !surfaceReady || !resumed) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        flip180 = imageToDisplayRotation() == 180
        camera.start(surfaceView.holder.surface)
        started = true
    }

    private fun stopCamera() {
        if (!started) return
        camera.stop()
        started = false
    }

    /**
     * Rotation between the analysis image and what the SurfaceView shows. With a back camera
     * (sensor at 90°) and the activity locked to landscape this is 0; in reverse landscape 180.
     */
    private fun imageToDisplayRotation(): Int {
        val displayDeg = when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (camera.sensorOrientation - displayDeg + 360) % 360
    }

    // ---- CameraController.Listener (background threads) ----

    override fun onFrame(blob: LaserDetector.Blob?, stats: CameraController.FrameStats, timestampNs: Long) {
        var hit: PointF? = null
        if (blob != null) {
            val x = if (flip180) 1f - blob.x else blob.x
            val y = if (flip180) 1f - blob.y else blob.y
            // Dead time: any detection within MERGE_WINDOW_NS of the previous detecting frame
            // is the same shot, wherever it is (the laser may move during the pulse). The
            // window restarts on every detecting frame, so a long pulse stays one dot.
            val sameShot = lastHitTs != 0L && timestampNs - lastHitTs < MERGE_WINDOW_NS
            if (!sameShot) hit = PointF(x, y)
            lastHitTs = timestampNs
        }
        val status = statusText(stats, blob)
        runOnUiThread {
            if (hit != null) {
                overlay.hits.add(hit)
                if (overlay.hits.size > MAX_HITS) overlay.hits.removeAt(0)
                tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 60)
            }
            overlay.status = status
            overlay.invalidate()
        }
    }

    override fun onAutoValues(exposureNs: Long, iso: Int) {
        autoExposureNs = exposureNs
        autoIso = iso
    }

    override fun onError(message: String) {
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

    private fun statusText(s: CameraController.FrameStats, blob: LaserDetector.Blob?): String {
        val d = camera.detector
        val sb = StringBuilder()
        if (camera.detectMode) {
            sb.append("DETECT  ${camera.fps} fps (meas %.1f)  exp %.1f ms  ISO %d  zoom %.1fx\n".format(
                s.fps, camera.effectiveExposureNs() / 1e6, camera.effectiveIso(), camera.zoom))
            sb.append("thr %d  red≥%d %s  maxΔ %d  cand %d  proc %.1f ms\n".format(
                d.diffThreshold, d.redThreshold, if (d.requireRed) "on" else "off",
                s.maxDiff, s.candidates, s.procMs))
        } else {
            sb.append("SETUP (auto)  meas %.1f fps  auto exp %.1f ms  ISO %d  zoom %.1fx\n".format(
                s.fps, autoExposureNs / 1e6, autoIso, camera.zoom))
            sb.append("Aim + focus, then press DETECT.\n")
        }
        if (camera.detectMode) {
            val expOk = kotlin.math.abs(camera.actualExposureNs - camera.effectiveExposureNs()) <=
                camera.effectiveExposureNs() / 20
            val isoOk = kotlin.math.abs(camera.actualIso - camera.effectiveIso()) <= camera.effectiveIso() / 10
            val aeOff = camera.actualAeMode == 0
            sb.append("camera: exp %.1f ms  ISO %d  AE %s  zoom %.1fx%s\n".format(
                camera.actualExposureNs / 1e6, camera.actualIso, if (aeOff) "off" else "ON(${camera.actualAeMode})",
                camera.actualZoom, if (expOk && isoOk && aeOff) "" else "  !! NOT APPLIED"))
        }
        if (blob != null) {
            lastBlobInfo = "last hit: area %d (min %d)  peak %d  rise %d (thr %d)  red %d (thr %d)".format(
                blob.area, d.minArea, blob.peak, blob.rise, d.diffThreshold, blob.redness, d.redThreshold)
        }
        sb.append("analysis ${d.width}x${d.height}")
        if (lastBlobInfo.isNotEmpty()) sb.append('\n').append(lastBlobInfo)
        return sb.toString()
    }

    // ---- controls ----

    private fun toggleMode() {
        camera.detectMode = !camera.detectMode
        camera.applySettings()
        refreshButtons()
    }

    private fun toggleFps() {
        if (!camera.supports60fps) {
            Toast.makeText(this, "60 fps not supported at this resolution", Toast.LENGTH_SHORT).show()
            return
        }
        camera.fps = if (camera.fps == 30) 60 else 30
        camera.applySettings()
        saveSettings()
        refreshButtons()
    }

    private fun toggleRed() {
        camera.detector.requireRed = !camera.detector.requireRed
        saveSettings()
        refreshButtons()
    }

    private fun stepExposure(dir: Int) {
        val cur = camera.exposureNs
        val steps = EXPOSURE_STEPS_US.map { it * 1000L }
        val idx = steps.indexOfFirst { it >= cur }.let { if (it < 0) steps.lastIndex else it }
        val next = steps[(idx + dir).coerceIn(0, steps.lastIndex)]
        camera.exposureNs = next.coerceAtMost(camera.frameNs())
        camera.applySettings()
        saveSettings()
    }

    private fun stepIso(dir: Int) {
        val steps = ISO_STEPS.filter { it in camera.isoRange }.ifEmpty { listOf(camera.isoRange.lower) }
        val idx = steps.indexOfFirst { it >= camera.iso }.let { if (it < 0) steps.lastIndex else it }
        camera.iso = steps[(idx + dir).coerceIn(0, steps.lastIndex)]
        camera.applySettings()
        saveSettings()
    }

    private fun stepZoom(dir: Int) {
        val r = camera.zoomRange
        val steps = (listOf(r.lower) + ZOOM_STEPS.filter { it > r.lower + 0.01f && it < r.upper - 0.01f } + listOf(r.upper))
            .distinct()
        val cur = camera.zoom
        val next = if (dir > 0) steps.firstOrNull { it > cur + 0.01f } ?: r.upper
        else steps.lastOrNull { it < cur - 0.01f } ?: r.lower
        setZoom(next)
        saveSettings()
    }

    /**
     * Zoom crops around the image center, so existing markers are rescaled to stay on the
     * same physical spot (markers that fall outside the new view are dropped).
     */
    private fun setZoom(z: Float) {
        val r = camera.zoomRange
        val new = z.coerceIn(r.lower, r.upper)
        val old = camera.zoom
        if (kotlin.math.abs(new - old) < 0.005f) return
        camera.zoom = new
        val k = new / old
        val it = overlay.hits.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p.x = 0.5f + (p.x - 0.5f) * k
            p.y = 0.5f + (p.y - 0.5f) * k
            if (p.x < 0f || p.x > 1f || p.y < 0f || p.y > 1f) it.remove()
        }
        camera.applySettings()
        overlay.invalidate()
    }

    private fun stepThreshold(delta: Int) {
        camera.detector.diffThreshold = (camera.detector.diffThreshold + delta).coerceIn(10, 200)
        saveSettings()
    }

    private fun refreshButtons() {
        modeBtn.text = if (camera.detectMode) "Mode: DETECT" else "Mode: SETUP"
        modeBtn.setTextColor(if (camera.detectMode) Color.rgb(0, 160, 0) else Color.rgb(200, 120, 0))
        fpsBtn.text = "${camera.fps} fps"
        redBtn.text = if (camera.detector.requireRed) "Red: on" else "Red: off"
    }

    private fun loadSettings() {
        camera.exposureNs = prefs.getLong("exposureNs", 20_000_000L)
        camera.iso = prefs.getInt("iso", 100)
        camera.fps = prefs.getInt("fps", 30).let { if (it == 60 && !camera.supports60fps) 30 else it }
        camera.zoom = prefs.getFloat("zoom", 1f).coerceIn(camera.zoomRange.lower, camera.zoomRange.upper)
        camera.detector.diffThreshold = prefs.getInt("threshold", 40)
        camera.detector.requireRed = prefs.getBoolean("requireRed", true)
    }

    private fun saveSettings() {
        prefs.edit()
            .putLong("exposureNs", camera.exposureNs)
            .putInt("iso", camera.iso)
            .putInt("fps", camera.fps)
            .putFloat("zoom", camera.zoom)
            .putInt("threshold", camera.detector.diffThreshold)
            .putBoolean("requireRed", camera.detector.requireRed)
            .apply()
    }

    companion object {
        private const val REQ_CAMERA = 1
        private const val MAX_HITS = 200
        private const val MERGE_WINDOW_NS = 500_000_000L  // dead time after a detection
        private val EXPOSURE_STEPS_US = listOf(
            250, 500, 1000, 2000, 4000, 8000, 12000, 16000, 20000, 25000, 30000, 33000,
        )
        private val ZOOM_STEPS = listOf(1f, 1.5f, 2f, 3f, 4f, 6f, 8f, 10f)
        private val ISO_STEPS = listOf(50, 64, 100, 200, 400, 800, 1600, 3200)
    }
}
