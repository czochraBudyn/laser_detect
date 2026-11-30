package com.patterndetect

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import kotlin.math.min

/**
 * Camera2 wrapper with two modes:
 *  - SETUP: auto exposure / focus / white balance, for aiming the phone. No detection.
 *  - DETECT: everything manual and locked (exposure, ISO, frame duration, focus from the last
 *    autofocus result, white balance preset). Frames go to [LaserDetector].
 */
class CameraController(context: Context, private val listener: Listener) {

    interface Listener {
        /** Called on the analysis thread for every frame. */
        fun onFrame(blob: LaserDetector.Blob?, stats: FrameStats, timestampNs: Long)
        /** Called on the camera thread in SETUP mode with what auto-exposure chose. */
        fun onAutoValues(exposureNs: Long, iso: Int)
        fun onError(message: String)
    }

    data class FrameStats(
        val fps: Float,
        val procMs: Float,
        val maxDiff: Int,
        val candidates: Int,
    )

    private val manager = context.getSystemService(CameraManager::class.java)

    val cameraId: String
    val sensorOrientation: Int
    val exposureRange: Range<Long>
    val isoRange: Range<Int>
    val analysisSize: Size
    val previewSize: Size
    val supports60fps: Boolean
    val zoomRange: Range<Float>
    val detector: LaserDetector

    private val hasOisOff: Boolean
    private val hasNoiseReductionOff: Boolean
    private val hasEdgeOff: Boolean
    private val hasFocusControl: Boolean

    @Volatile var detectMode = false
    @Volatile var exposureNs = 20_000_000L
    @Volatile var iso = 100
    @Volatile var fps = 30
    @Volatile var zoom = 1f

    /** What the camera really used for the latest frame (from CaptureResult). */
    @Volatile var actualExposureNs = 0L
    @Volatile var actualIso = 0
    @Volatile var actualAeMode = -1
    @Volatile var actualZoom = 0f

    @Volatile private var focusDistance = 0f
    @Volatile private var resetRequested = true

    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var anaThread: HandlerThread? = null
    private var anaHandler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null

    // analysis-thread state
    private var yBuf: ByteArray? = null
    private var vBuf: ByteArray? = null
    private var lastTs = 0L
    private var fpsEma = 0f

    init {
        val ids = manager.cameraIdList
        cameraId = ids.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraMetadata.LENS_FACING_BACK
        } ?: ids.first()

        val c = manager.getCameraCharacteristics(cameraId)
        sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        exposureRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: Range(100_000L, 33_000_000L)
        isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 1600)

        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: error("No stream configuration map")
        val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888).toList()
        fun is169(s: Size) = s.width * 9 == s.height * 16
        analysisSize = yuvSizes.filter { is169(it) && it.width <= 1280 }.maxByOrNull { it.width }
            ?: yuvSizes.filter { it.width <= 1280 }.maxBy { it.width * it.height }

        val previewSizes = map.getOutputSizes(SurfaceHolder::class.java).toList()
        previewSize = previewSizes.filter {
            it.width * analysisSize.height == it.height * analysisSize.width && it.width <= 1920
        }.maxByOrNull { it.width } ?: analysisSize

        val sixty = 1_000_000_000L / 60
        supports60fps = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, analysisSize) <= sixty &&
            map.getOutputMinFrameDuration(SurfaceHolder::class.java, previewSize) <= sixty

        hasOisOff = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true
        hasNoiseReductionOff = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            ?.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) == true
        hasEdgeOff = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            ?.contains(CameraMetadata.EDGE_MODE_OFF) == true
        hasFocusControl = (c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f

        zoomRange = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)

        detector = LaserDetector(analysisSize.width, analysisSize.height)
    }

    /** Frame period for the current fps, in ns. */
    fun frameNs(): Long = 1_000_000_000L / fps

    /** Exposure actually sent to the camera (clamped to sensor range and frame period). */
    fun effectiveExposureNs(): Long =
        exposureNs.coerceIn(exposureRange.lower, min(exposureRange.upper, frameNs()))

    fun effectiveIso(): Int = iso.coerceIn(isoRange.lower, isoRange.upper)

    /** Relearn the background (call after the target or lighting changed). */
    fun requestReset() {
        resetRequested = true
    }

    @SuppressLint("MissingPermission")
    fun start(surface: Surface) {
        if (camThread != null) return
        previewSurface = surface

        val ct = HandlerThread("camera").also { it.start() }
        camThread = ct
        val ch = Handler(ct.looper)
        camHandler = ch

        val at = HandlerThread("analysis").also { it.start() }
        anaThread = at
        anaHandler = Handler(at.looper)

        val r = ImageReader.newInstance(analysisSize.width, analysisSize.height, ImageFormat.YUV_420_888, 4)
        r.setOnImageAvailableListener({ onImage(it) }, anaHandler)
        reader = r

        resetRequested = true
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    createSession(d, ch)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (device === d) device = null
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (device === d) device = null
                    listener.onError("Camera error $error")
                }
            }, ch)
        } catch (e: Exception) {
            listener.onError("Cannot open camera: ${e.message}")
        }
    }

    fun stop() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null

        camThread?.quitSafely()
        camThread?.join()
        camThread = null
        camHandler = null

        // Let the analysis thread finish any frame it holds before closing the reader.
        anaThread?.quitSafely()
        anaThread?.join()
        anaThread = null
        anaHandler = null

        reader?.close()
        reader = null
        previewSurface = null
        lastTs = 0L
    }

    /** Push the current mode / exposure / ISO / fps to the camera. */
    fun applySettings() {
        resetRequested = true
        camHandler?.post { submitRequest() }
    }

    private fun createSession(d: CameraDevice, handler: Handler) {
        val preview = previewSurface ?: return
        val r = reader ?: return
        val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(r.surface))
        val executor = Executor { handler.post(it) }
        val cfg = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outputs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    submitRequest()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    listener.onError("Camera session configuration failed")
                }
            })
        try {
            d.createCaptureSession(cfg)
        } catch (e: Exception) {
            listener.onError("Cannot create session: ${e.message}")
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, result: TotalCaptureResult) {
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { actualExposureNs = it }
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { actualIso = it }
            result.get(CaptureResult.CONTROL_AE_MODE)?.let { actualAeMode = it }
            result.get(CaptureResult.CONTROL_ZOOM_RATIO)?.let { actualZoom = it }
            if (detectMode) return
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { focusDistance = it }
            val e = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
            val i = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
            listener.onAutoValues(e, i)
        }
    }

    private fun submitRequest() {
        val d = device ?: return
        val s = session ?: return
        val preview = previewSurface ?: return
        val r = reader ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(preview)
            b.addTarget(r.surface)
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(zoomRange.lower, zoomRange.upper))
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            if (hasOisOff) {
                b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            }

            if (detectMode) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, effectiveExposureNs())
                b.set(CaptureRequest.SENSOR_SENSITIVITY, effectiveIso())
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs())
                if (hasFocusControl) {
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistance)
                }
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
                if (hasNoiseReductionOff) {
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                }
                if (hasEdgeOff) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            }
            s.setRepeatingRequest(b.build(), captureCallback, camHandler)
        } catch (e: Exception) {
            listener.onError("Cannot start capture: ${e.message}")
        }
    }

    private fun onImage(r: ImageReader) {
        // acquireNextImage (not Latest): dropping frames could drop the one with the pulse.
        val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return
        try {
            val t0 = System.nanoTime()
            if (resetRequested) {
                resetRequested = false
                detector.reset()
            }
            val yp = img.planes[0]
            val vp = img.planes[2]
            val y = copy(yp.buffer, yBuf).also { yBuf = it }
            val v = copy(vp.buffer, vBuf).also { vBuf = it }

            val blob = detector.process(y, yp.rowStride, v, vp.rowStride, vp.pixelStride, detectMode)

            val ts = img.timestamp
            if (lastTs != 0L && ts > lastTs) {
                val inst = 1e9f / (ts - lastTs)
                fpsEma = if (fpsEma == 0f) inst else fpsEma * 0.9f + inst * 0.1f
            }
            lastTs = ts

            val stats = FrameStats(
                fps = fpsEma,
                procMs = (System.nanoTime() - t0) / 1e6f,
                maxDiff = detector.lastMaxDiff,
                candidates = detector.lastCandidates,
            )
            listener.onFrame(blob, stats, ts)
        } finally {
            img.close()
        }
    }

    private fun copy(bb: ByteBuffer, reuse: ByteArray?): ByteArray {
        val n = bb.remaining()
        val a = if (reuse == null || reuse.size < n) ByteArray(n) else reuse
        bb.get(a, 0, n)
        return a
    }
}
