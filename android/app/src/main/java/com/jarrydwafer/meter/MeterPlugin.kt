package com.jarrydwafer.meter

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.LensShadingMap
import android.hardware.camera2.params.RggbChannelVector
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Log
import android.util.Size
import android.view.Surface
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val TAG = "SapkMeter"
private const val MIN_FRAME_NS = 33_333_333L
private const val READING_INTERVAL_NS = 95_000_000L
private const val PREVIEW_INTERVAL_MS = 66L
private const val PREVIEW_LONG_SIDE = 640
private const val PREVIEW_QUALITY = 70
private val YUV_SIZE = Size(1440, 1080)

/**
 * Light metering through Camera2. The page reaches it as Capacitor.Plugins.SapkMeter.
 *
 * Brightness comes from RAW frames, so it is linear. Shutter, ISO and aperture in each reading
 * are the values the camera reports for that same frame. The page does the exposure maths.
 */
@CapacitorPlugin(
    name = "SapkMeter",
    permissions = [Permission(alias = "camera", strings = [Manifest.permission.CAMERA])],
)
class MeterPlugin : Plugin() {

    private data class Crop(val id: Int, val rect: NormRect)
    private data class Exposure(val ns: Long, val iso: Int)

    private class Open(
        val id: String,
        val chars: CameraCharacteristics,
        val device: CameraDevice,
        val raw: ImageReader,
        val yuv: ImageReader,
        val cfa: Cfa,
        val orientation: Int,
        val mainPhysicalId: String?,
    ) {
        var session: CameraCaptureSession? = null
    }

    private val manager get() = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private lateinit var cameraThread: HandlerThread
    private lateinit var analysisThread: HandlerThread
    private lateinit var previewThread: HandlerThread
    private lateinit var cameraHandler: Handler
    private lateinit var analysisHandler: Handler
    private lateinit var previewHandler: Handler

    @Volatile private var open: Open? = null
    @Volatile private var crop = Crop(0, NormRect(0.0, 0.0, 1.0, 1.0))
    @Volatile private var exposure: Exposure? = null
    @Volatile private var wantedCamera: String? = null
    @Volatile private var reportLevels = false

    // Used on the analysis thread only
    private var waitingImage: Image? = null
    private val results = LinkedHashMap<Long, TotalCaptureResult>()
    private var lastAnalysis = 0L
    private var shadingMapLogged = false

    // Used on the preview thread only
    private var lastPreview = 0L
    private var nv21 = ByteArray(0)
    private var luma = ByteArray(0)
    private val jpeg = ByteArrayOutputStream(64 * 1024)

    override fun load() {
        cameraThread = HandlerThread("meter-camera").also { it.start() }
        analysisThread = HandlerThread("meter-analysis").also { it.start() }
        previewThread = HandlerThread("meter-preview").also { it.start() }
        cameraHandler = Handler(cameraThread.looper)
        analysisHandler = Handler(analysisThread.looper)
        previewHandler = Handler(previewThread.looper)
    }

    /* Page interface ------------------------------------------------- */

    @PluginMethod
    fun listCameras(call: PluginCall) {
        try {
            val list = JSArray()
            for (id in manager.cameraIdList) {
                val c = manager.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK) list.put(describe(id, c))
            }
            call.resolve(JSObject().put("model", Build.MODEL).put("cameras", list))
        } catch (e: Exception) {
            call.reject("Could not list cameras: ${e.message}")
        }
    }

    /** Everything each camera reports to an app, for docs/camera-s24.json. */
    @PluginMethod
    fun dumpCharacteristics(call: PluginCall) {
        try {
            val all = JSObject()
            for (id in manager.cameraIdList) {
                val c = manager.getCameraCharacteristics(id)
                val one = dumpOne(c)
                if (Build.VERSION.SDK_INT >= 28) {
                    val physical = JSObject()
                    for (p in c.physicalCameraIds) physical.put(p, dumpOne(manager.getCameraCharacteristics(p)))
                    one.put("physicalCameras", physical)
                }
                all.put(id, one)
            }
            call.resolve(JSObject().put("model", Build.MODEL).put("android", Build.VERSION.RELEASE).put("cameras", all))
        } catch (e: Exception) {
            call.reject("Could not read cameras: ${e.message}")
        }
    }

    @PluginMethod
    fun start(call: PluginCall) {
        if (getPermissionState("camera") != PermissionState.GRANTED) {
            requestPermissionForAlias("camera", call, "cameraPermission")
            return
        }
        begin(call)
    }

    @PermissionCallback
    fun cameraPermission(call: PluginCall) {
        if (getPermissionState("camera") == PermissionState.GRANTED) begin(call)
        else call.reject("Camera permission refused", "PERMISSION")
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        wantedCamera = null
        cameraHandler.post {
            closeCamera()
            call.resolve()
        }
    }

    @PluginMethod
    fun setExposure(call: PluginCall) {
        val t = call.getDouble("t")
        val s = call.getDouble("S")
        val now = open
        if (t == null || s == null) return call.reject("t and S are required")
        if (now == null) return call.reject("Camera is not running")
        val tRange = now.chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
        val sRange = now.chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
        exposure = Exposure(
            (t * 1e9).toLong().coerceIn(tRange.lower, tRange.upper),
            s.roundToInt().coerceIn(sRange.lower, sRange.upper),
        )
        cameraHandler.post { applyRequest(call) }
    }

    @PluginMethod
    fun setAuto(call: PluginCall) {
        if (open == null) return call.reject("Camera is not running")
        exposure = null
        cameraHandler.post { applyRequest(call) }
    }

    @PluginMethod
    fun setCrop(call: PluginCall) {
        val c = readCrop(call.data) ?: return call.reject("id, x, y, w and h are required")
        crop = c
        call.resolve()
    }

    /** Adds raw sample levels to each reading, for the black level measurement. */
    @PluginMethod
    fun setDiagnostics(call: PluginCall) {
        reportLevels = call.getBoolean("levels", false) == true
        call.resolve()
    }

    override fun handleOnPause() {
        cameraHandler.post { closeCamera() }
    }

    override fun handleOnResume() {
        val id = wantedCamera ?: return
        cameraHandler.post { if (open == null) openCamera(id, null) }
    }

    override fun handleOnDestroy() {
        wantedCamera = null
        cameraHandler.post {
            closeCamera()
            analysisHandler.post { analysisThread.quitSafely() }
            previewHandler.post { previewThread.quitSafely() }
            cameraThread.quitSafely()
        }
    }

    /* Camera --------------------------------------------------------- */

    private fun begin(call: PluginCall) {
        val id = call.getString("cameraId", "0")!!
        call.getObject("crop")?.let { o -> readCrop(o)?.let { crop = it } }
        exposure = null
        wantedCamera = id
        cameraHandler.post {
            closeCamera()
            openCamera(id, call)
        }
    }

    private fun readCrop(o: JSObject): Crop? {
        if (!o.has("id") || !o.has("x") || !o.has("y") || !o.has("w") || !o.has("h")) return null
        val r = NormRect(o.getDouble("x"), o.getDouble("y"), o.getDouble("w"), o.getDouble("h"))
        return if (r.w > 0 && r.h > 0) Crop(o.getInt("id"), r) else null
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(id: String, call: PluginCall?) {
        try {
            val chars = manager.getCameraCharacteristics(id)
            val problem = unsupportedReason(chars)
            if (problem != null) return fail(call, problem)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxByOrNull { it.width * it.height }!!
            val raw = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 4)
            val yuv = ImageReader.newInstance(YUV_SIZE.width, YUV_SIZE.height, ImageFormat.YUV_420_888, 3)
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    val now = Open(id, chars, device, raw, yuv, cfaOf(chars), chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, mainPhysicalId(chars))
                    open = now
                    raw.setOnImageAvailableListener({ r -> onRaw(now, r) }, analysisHandler)
                    yuv.setOnImageAvailableListener({ r -> onPreview(now, r) }, previewHandler)
                    createSession(now, call)
                }

                override fun onDisconnected(device: CameraDevice) = lost(device, "Camera was taken by another app", call)

                override fun onError(device: CameraDevice, error: Int) = lost(device, "Camera error $error", call)
            }, cameraHandler)
        } catch (e: CameraAccessException) {
            fail(call, "Camera unavailable: ${e.message}")
        } catch (e: RuntimeException) {
            fail(call, "Camera failed to open: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(now: Open, call: PluginCall?) {
        val surfaces: List<Surface> = listOf(now.raw.surface, now.yuv.surface)
        try {
            now.device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    now.session = session
                    applyRequest(null)
                    call?.resolve(describe(now.id, now.chars))
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    closeCamera()
                    fail(call, "Camera refused RAW with preview")
                }
            }, cameraHandler)
        } catch (e: Exception) {
            closeCamera()
            fail(call, "Could not start the camera: ${e.message}")
        }
    }

    private fun applyRequest(call: PluginCall?) {
        val now = open
        val session = now?.session
        if (now == null || session == null) {
            call?.reject("Camera is not running")
            return
        }
        try {
            val b = now.device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(now.raw.surface)
            b.addTarget(now.yuv.surface)
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
            val e = exposure
            if (e == null) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, e.ns)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, e.iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(MIN_FRAME_NS, e.ns))
            }
            session.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) =
                    onResult(now, result)
            }, analysisHandler)
            call?.resolve()
        } catch (ex: Exception) {
            Log.w(TAG, "Request failed", ex)
            call?.reject("Could not apply the exposure: ${ex.message}")
        }
    }

    private fun lost(device: CameraDevice, message: String, call: PluginCall?) {
        device.close()
        if (open?.device === device) closeCamera()
        if (call != null) fail(call, message) else notifyListeners("error", JSObject().put("message", message))
    }

    private fun fail(call: PluginCall?, message: String) {
        Log.w(TAG, message)
        if (call != null) {
            wantedCamera = null
            call.reject(message)
        } else {
            notifyListeners("error", JSObject().put("message", message))
        }
    }

    /** Runs on the camera thread. Readers close on the threads that read them. */
    private fun closeCamera() {
        val now = open ?: return
        open = null
        try { now.session?.close() } catch (_: Exception) {}
        now.device.close()
        analysisHandler.post {
            waitingImage?.close()
            waitingImage = null
            results.clear()
            now.raw.close()
        }
        previewHandler.post { now.yuv.close() }
    }

    /* Metering ------------------------------------------------------- */

    private fun onResult(now: Open, result: TotalCaptureResult) {
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        results[ts] = result
        while (results.size > 12) results.remove(results.keys.first())
        val image = waitingImage
        if (image != null && image.timestamp == ts) {
            waitingImage = null
            analyse(now, image, result)
        }
    }

    private fun onRaw(now: Open, reader: ImageReader) {
        val image = try { reader.acquireLatestImage() } catch (_: IllegalStateException) { null } ?: return
        if (open !== now || image.timestamp - lastAnalysis < READING_INTERVAL_NS) {
            image.close()
            return
        }
        val result = results[image.timestamp]
        if (result != null) {
            analyse(now, image, result)
        } else {
            waitingImage?.close()
            waitingImage = image
        }
    }

    private fun analyse(now: Open, image: Image, result: TotalCaptureResult) {
        try {
            lastAnalysis = image.timestamp
            val active = if (Build.VERSION.SDK_INT >= 29) result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null
            if (active != null && now.mainPhysicalId != null && active != now.mainPhysicalId) return
            val c = crop
            val turns = displayTurns(now)
            val plane = image.planes[0]
            val samples = plane.buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
            val stride = plane.rowStride / 2
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
            val ns = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
            val black = CameraProfile.blackLevel(Build.MODEL, now.id, iso, reportedBlack(now, result))
            val white = reportedWhite(now, result)
            val map = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
            if (!shadingMapLogged) {
                shadingMapLogged = true
                Log.i(TAG, "Lens shading map delivered: ${map != null}")
            }
            val profile = CameraProfile.shadingGain(Build.MODEL, now.id)
            val gain: ((Double, Double) -> Double)? = if (map != null) falloffFrom(map) else profile
            val sensorCrop = toPixelArray(now, uprightToSensor(c.rect, turns))
            val r = measureRaw(samples, image.width, image.height, stride, now.cfa, black, white, sensorCrop, turns, gain = gain ?: { _, _ -> 1.0 })

            val cells = JSArray()
            for (cell in r.cells) cells.put(JSObject().put("Y", cell.y).put("clip", cell.clip).put("n", cell.groups))
            val out = JSObject()
                .put("frame", result.frameNumber)
                .put("timestamp", image.timestamp)
                .put("N", (result.get(CaptureResult.LENS_APERTURE) ?: 0f).toDouble())
                .put("t", ns / 1e9)
                .put("S", iso)
                .put("boost", result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100)
                .put("physicalId", active)
                .put("cropId", c.id)
                .put("crop", JSObject().put("x", c.rect.x).put("y", c.rect.y).put("w", c.rect.w).put("h", c.rect.h))
                .put("Y", r.y)
                .put("clip", r.clip)
                .put("cells", cells)
                .put("black", black)
                .put("white", white)
                .put("shadingApplied", if (map != null) "map" else if (profile != null) "profile" else "none")
            if (reportLevels) {
                val l = siteLevels(samples, image.width, image.height, stride)
                out.put("levels", JSObject().put("mean", JSArray(l.mean.toList())).put("sd", JSArray(l.sd.toList())).put("zeroShare", l.zeroShare))
            }
            notifyListeners("reading", out)
        } catch (e: IllegalStateException) {
            Log.d(TAG, "RAW frame closed while reading")
        } finally {
            image.close()
        }
    }

    private fun reportedBlack(now: Open, result: CaptureResult): Double {
        if (Build.VERSION.SDK_INT >= 29) {
            result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.let { return it.average() }
        }
        val p = now.chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN) ?: return 0.0
        return (0..3).map { i -> p.getOffsetForIndex(i and 1, i shr 1) }.average()
    }

    private fun reportedWhite(now: Open, result: CaptureResult): Double {
        if (Build.VERSION.SDK_INT >= 29) {
            result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)?.let { return it.toDouble() }
        }
        return (now.chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toDouble()
    }

    /** Brightness falloff from the camera's correction map, which is green-averaged here. */
    private fun falloffFrom(map: LensShadingMap): (Double, Double) -> Double {
        val cols = map.columnCount
        val rows = map.rowCount
        val correction = FloatArray(cols * rows) { i ->
            val c = i % cols
            val r = i / cols
            (map.getGainFactor(RggbChannelVector.GREEN_EVEN, c, r) + map.getGainFactor(RggbChannelVector.GREEN_ODD, c, r)) / 2
        }
        return { x, y ->
            val fx = (x * (cols - 1)).coerceIn(0.0, cols - 1.0)
            val fy = (y * (rows - 1)).coerceIn(0.0, rows - 1.0)
            val c0 = min(fx.toInt(), cols - 2)
            val r0 = min(fy.toInt(), rows - 2)
            val dx = fx - c0
            val dy = fy - r0
            val top = correction[r0 * cols + c0] * (1 - dx) + correction[r0 * cols + c0 + 1] * dx
            val bottom = correction[(r0 + 1) * cols + c0] * (1 - dx) + correction[(r0 + 1) * cols + c0 + 1] * dx
            1.0 / (top * (1 - dy) + bottom * dy)
        }
    }

    /* Preview -------------------------------------------------------- */

    private fun onPreview(now: Open, reader: ImageReader) {
        val image = try { reader.acquireLatestImage() } catch (_: IllegalStateException) { null } ?: return
        image.use {
            val time = System.currentTimeMillis()
            if (open !== now || time - lastPreview < PREVIEW_INTERVAL_MS || !hasListeners("frame")) return
            lastPreview = time
            try {
                sendPreview(now, it)
            } catch (e: IllegalStateException) {
                Log.d(TAG, "Preview frame closed while reading")
            }
        }
    }

    private fun sendPreview(now: Open, image: Image) {
        val c = crop
        val turns = displayTurns(now)
        val sideways = turns % 2 == 1
        val uprightW = (if (sideways) image.height else image.width) * c.rect.w
        val uprightH = (if (sideways) image.width else image.height) * c.rect.h
        val scale = min(1.0, PREVIEW_LONG_SIDE / max(uprightW, uprightH))
        val w = max(2, (uprightW * scale).toInt()) and 1.inv()
        val h = max(2, (uprightH * scale).toInt()) and 1.inv()
        val size = w * h * 3 / 2
        if (nv21.size != size) nv21 = ByteArray(size)
        nv21.fill(128.toByte(), w * h, size)

        val plane = image.planes[0]
        val buffer = plane.buffer
        if (luma.size != buffer.remaining()) luma = ByteArray(buffer.remaining())
        buffer.get(luma)
        val t = previewTables(w, h, c.rect, turns, image.width, image.height, plane.rowStride, plane.pixelStride)
        var i = 0
        for (row in 0 until h) {
            val base = t.row[row]
            for (col in 0 until w) nv21[i++] = luma[base + t.column[col]]
        }
        jpeg.reset()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), PREVIEW_QUALITY, jpeg)
        notifyListeners(
            "frame",
            JSObject()
                .put("jpeg", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP))
                .put("w", w)
                .put("h", h)
                .put("cropId", c.id),
        )
    }

    /* Camera facts --------------------------------------------------- */

    @Suppress("DEPRECATION")
    private fun displayTurns(now: Open): Int {
        val rotation = activity?.windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
        val degrees = when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return quarterTurns(now.orientation, degrees)
    }

    /** RAW buffers cover the whole pixel array, while crops are relative to the active area. */
    private fun toPixelArray(now: Open, r: NormRect): NormRect {
        val pixels = now.chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)!!
        val active = now.chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
        return NormRect(
            (active.left + r.x * active.width()) / pixels.width,
            (active.top + r.y * active.height()) / pixels.height,
            r.w * active.width() / pixels.width,
            r.h * active.height() / pixels.height,
        )
    }

    private fun capabilities(c: CameraCharacteristics) =
        c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()

    private fun hasManual(c: CameraCharacteristics) = capabilities(c).let {
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in it &&
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS in it
    }

    private fun hasRaw(c: CameraCharacteristics): Boolean =
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in capabilities(c) &&
            c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true

    private fun unsupportedReason(c: CameraCharacteristics): String? = when {
        !hasManual(c) -> "This camera has no manual exposure"
        !hasRaw(c) -> "This camera has no RAW output"
        cfaName(c) == null -> "This camera's RAW layout is not supported"
        else -> null
    }

    private fun cfaName(c: CameraCharacteristics): String? = when (c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
        CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
        CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
        CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
        CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
        else -> null
    }

    private fun cfaOf(c: CameraCharacteristics) = Cfa.valueOf(cfaName(c)!!)

    /** The physical camera behind a logical one that has this camera's own focal length. */
    private fun mainPhysicalId(c: CameraCharacteristics): String? {
        if (Build.VERSION.SDK_INT < 28) return null
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        return c.physicalCameraIds.firstOrNull { id ->
            val f = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            f != null && kotlin.math.abs(f - focal) < 0.05f
        }
    }

    private fun describe(id: String, c: CameraCharacteristics): JSObject {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val n = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val t = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val s = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val rawSize = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
        val physical = JSArray()
        if (Build.VERSION.SDK_INT >= 28) c.physicalCameraIds.forEach { physical.put(it) }
        return JSObject()
            .put("id", id)
            .put("name", "Camera $id, ${"%.1f".format(focal)} mm f/${"%.1f".format(n)}")
            .put("facing", "back")
            .put("N", (n * 100).roundToInt() / 100.0)
            .put("focal", (focal * 100).roundToInt() / 100.0)
            .put("sensorW", sensor?.width?.toDouble() ?: 0.0)
            .put("sensorH", sensor?.height?.toDouble() ?: 0.0)
            .put("rawW", rawSize?.width ?: 0)
            .put("rawH", rawSize?.height ?: 0)
            .put("tMin", (t?.lower ?: 0L) / 1e9)
            .put("tMax", (t?.upper ?: 0L) / 1e9)
            .put("isoMin", s?.lower ?: 0)
            .put("isoMax", s?.upper ?: 0)
            .put("manual", hasManual(c))
            .put("raw", hasRaw(c))
            .put("cfa", cfaName(c))
            .put("orientation", c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
            .put("physicalIds", physical)
    }

    private fun dumpOne(c: CameraCharacteristics): JSObject {
        val out = JSObject()
        for (key in c.keys) out.put(key.name, text(c.get(key)))
        out.put("resultKeys", JSArray(c.availableCaptureResultKeys.map { it.name }))
        out.put("requestKeys", JSArray(c.availableCaptureRequestKeys.map { it.name }))
        return out
    }

    private fun text(v: Any?): String = when (v) {
        null -> "null"
        is IntArray -> v.contentToString()
        is LongArray -> v.contentToString()
        is FloatArray -> v.contentToString()
        is DoubleArray -> v.contentToString()
        is ByteArray -> v.contentToString()
        is BooleanArray -> v.contentToString()
        is Array<*> -> v.joinToString(", ", "[", "]") { text(it) }
        else -> v.toString()
    }
}
