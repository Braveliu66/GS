package com.shijing.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.*
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CaptureRequest as Q
import android.hardware.camera2.CaptureResult as R
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sqrt

/** One owner thread for Camera2, sensor events and JPEG/result pairing. */
@Suppress("DEPRECATION")
class CameraRig(
    context: Context,
    private val texture: SurfaceTexture,
    private val onLayout: (Float) -> Unit,
    private val onReady: (String) -> Unit,
    private val onHint: (Advice) -> Unit,
    private val onPhoto: (ByteArray, Boolean, JSONObject, Long) -> Unit,
    private val onError: (String) -> Unit,
    private val onCode: ((String) -> Unit)? = null
) : SensorEventListener {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val thread = HandlerThread("ShijingCapture").apply { start() }
    private val worker = Handler(thread.looper)
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var preview: Surface? = null
    private var analysis: ImageReader? = null
    private var photo: ImageReader? = null
    private var rotation = 90
    private var sensorWidth = 0f
    private var source = 0
    private var gyro = 0f
    private var gyroTime = 0L
    private var focusing = false
    private var af = false
    private val judge = Judge()
    private var quality: Quality? = null
    private var sampleMs = 0L
    private var ticket: Ticket? = null
    private var whenDrained: (() -> Unit)? = null
    @Volatile var automatic = false
    @Volatile private var closed = false

    private class Ticket(val detail: Boolean, val frame: Quality?, val auto: Boolean, val speed: Float) {
        var timeMs = System.currentTimeMillis()
        var imageTime = 0L
        var jpeg: ByteArray? = null
        var result: TotalCaptureResult? = null
    }

    private fun guarded(task: () -> Unit) {
        if (closed) return
        try { task() } catch (e: Exception) {
            ticket = null
            if (!closed) onError("相机异常 · ${e.localizedMessage ?: e.javaClass.simpleName}")
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        worker.post { guarded {
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it)[C.LENS_FACING] == C.LENS_FACING_BACK
            } ?: error("找不到后置摄像头")
            val chars = manager.getCameraCharacteristics(id)
            val streams = chars[C.SCALER_STREAM_CONFIGURATION_MAP] ?: error("无法读取相机规格")
            rotation = chars[C.SENSOR_ORIENTATION] ?: 90
            source = chars[C.SENSOR_INFO_TIMESTAMP_SOURCE] ?: 0
            sensorWidth = chars[C.SENSOR_INFO_PHYSICAL_SIZE]?.width ?: 0f
            af = chars[C.CONTROL_AF_AVAILABLE_MODES]?.contains(Q.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
            val sizes = streams.getOutputSizes(ImageFormat.JPEG).toList()
            // Limit large-frame encoder stalls. Prefer a regular 4:3 sensor readout around 12 MP.
            val still = sizes.filter { it.area in 2_000_000..16_000_000 }
                .minByOrNull { abs(it.aspect - 4.0 / 3.0) + abs(it.area - 12_000_000) / 40_000_000.0 }
                ?: sizes.minBy { abs(it.area - 12_000_000) }
            val view = pick(streams.getOutputSizes(SurfaceTexture::class.java), still.aspect, 1440)
            val yuv = pick(streams.getOutputSizes(ImageFormat.YUV_420_888), still.aspect, if (onCode == null) 640 else 1024)
            texture.setDefaultBufferSize(view.width, view.height)
            onLayout(if (rotation % 180 == 0) view.aspect.toFloat() else (1 / view.aspect).toFloat())
            preview = Surface(texture)
            analysis = ImageReader.newInstance(yuv.width, yuv.height, ImageFormat.YUV_420_888, 3).also {
                it.setOnImageAvailableListener({ reader -> guarded { analyze(reader) } }, worker)
            }
            photo = ImageReader.newInstance(still.width, still.height, ImageFormat.JPEG, 2).also {
                it.setOnImageAvailableListener({ reader -> guarded {
                    reader.acquireNextImage()?.use { image ->
                        val pending = ticket ?: return@use
                        pending.imageTime = image.timestamp
                        val buf = image.planes.first().buffer
                        pending.jpeg = ByteArray(buf.remaining()).also { buf.get(it) }
                        complete(pending)
                    }
                } }, worker)
            }
            sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
                sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, worker)
            }
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (closed) return device.close()
                    camera = device
                    guarded { configure(device, true) }
                }
                override fun onDisconnected(device: CameraDevice) = stopDevice(device, "相机已断开，请重新进入")
                override fun onError(device: CameraDevice, error: Int) = stopDevice(device, "无法打开相机 · $error")
            }, worker)
        } }
    }

    private val Size.area get() = width * height
    private val Size.aspect get() = width.toDouble() / height

    private fun pick(sizes: Array<Size>, ratio: Double, longSide: Int): Size {
        val ordinary = sizes.filter { it.width <= 1920 && it.height <= 1080 && it.width >= 320 }
        return ordinary.ifEmpty { sizes.toList() }.minBy {
            abs(it.aspect - ratio) + abs(it.width - longSide) / 4000.0
        }
    }

    private fun stopDevice(device: CameraDevice, reason: String) {
        device.close()
        if (!closed) {
            camera = null
            automatic = false
            onError(reason)
        }
    }

    private fun request(device: CameraDevice, template: Int) = device.createCaptureRequest(template).apply {
        set(Q.CONTROL_MODE, Q.CONTROL_MODE_AUTO)
        set(Q.CONTROL_ZOOM_RATIO, 1f)
        if (af) set(Q.CONTROL_AF_MODE, Q.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
    }

    private fun configure(device: CameraDevice, withAnalysis: Boolean) {
        val view = preview ?: return
        val jpeg = photo ?: return
        val feed = if (withAnalysis) analysis?.surface else null
        fun fallback() {
            if (!withAnalysis || onCode != null) {
                onError("相机不支持此拍摄组合，请退出重试")
                return
            }
            analysis?.close()
            analysis = null
            configure(device, false)
        }
        try {
            device.createCaptureSession(listOfNotNull(view, jpeg.surface, feed),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(active: CameraCaptureSession) {
                        if (closed) return active.close()
                        guarded {
                            session = active
                            val live = request(device, CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(view)
                                if (feed != null) addTarget(feed)
                            }
                            active.setRepeatingRequest(live.build(), object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(s: CameraCaptureSession, q: Q, r: TotalCaptureResult) {
                                    focusing = when (r[R.CONTROL_AF_STATE]) {
                                        R.CONTROL_AF_STATE_ACTIVE_SCAN, R.CONTROL_AF_STATE_PASSIVE_SCAN,
                                        R.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> true
                                        else -> false
                                    }
                                }
                            }, worker)
                            onReady("${jpeg.width} × ${jpeg.height}" + if (feed == null) " · 仅手动" else "")
                        }
                    }
                    override fun onConfigureFailed(bad: CameraCaptureSession) = guarded { fallback() }
                }, worker)
        } catch (e: IllegalArgumentException) { fallback() }
    }

    private fun analyze(reader: ImageReader) {
        reader.acquireLatestImage()?.use { image ->
            val now = SystemClock.elapsedRealtime()
            if (now - sampleMs < (if (onCode != null) 250 else 80)) return
            sampleMs = now
            val p = image.planes[0]
            if (onCode != null) {
                readQr(p.buffer, image.width, image.height, p.rowStride, p.pixelStride)?.let(onCode)
                return
            }
            val q = Quality.measure(p.buffer, image.width, image.height, p.rowStride, p.pixelStride)
            quality = q
            val hint = judge.inspect(q, speed(), focusing, now)
            onHint(hint)
            if (automatic && hint == Advice.READY) shoot(false, true)
        }
    }

    fun manual(detail: Boolean) {
        worker.post { guarded { shoot(detail, false) } }
    }

    private fun shoot(detail: Boolean, auto: Boolean) {
        val active = session ?: return
        val output = photo ?: return
        if (ticket != null || closed || whenDrained != null || auto && !automatic) return
        val shot = request(active.device, CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(output.surface)
            set(Q.JPEG_ORIENTATION, rotation)
            set(Q.JPEG_QUALITY, 95.toByte())
        }
        val pending = Ticket(detail, quality, auto, speed())
        ticket = pending
        active.capture(shot.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(s: CameraCaptureSession, q: Q, timestamp: Long, frameNumber: Long) {
                pending.timeMs = System.currentTimeMillis()
            }
            override fun onCaptureCompleted(s: CameraCaptureSession, q: Q, r: TotalCaptureResult) = guarded {
                pending.result = r
                complete(pending)
            }
            override fun onCaptureFailed(s: CameraCaptureSession, q: Q, failure: CaptureFailure) {
                fail(pending, "相机未完成拍摄，请重试")
            }
        }, worker)
        worker.postDelayed({ fail(pending, "收到原片超时，请重拍") }, 6000)
    }

    private fun fail(pending: Ticket, message: String) {
        if (closed || ticket !== pending) return
        ticket = null
        automatic = false
        whenDrained = null
        onError(message)
    }

    private fun complete(pending: Ticket) {
        if (closed || ticket !== pending) return
        val data = pending.jpeg ?: return
        val r = pending.result ?: return
        if (r[R.SENSOR_TIMESTAMP]?.let { it != pending.imageTime } == true) {
            pending.jpeg = null // A late JPEG from a timed-out request must never inherit newer metadata.
            return
        }
        ticket = null
        pending.jpeg = null
        val info = JSONObject().apply {
            put("model", Build.MODEL)
            put("automatic", pending.auto)
            put("sensor_ns", pending.imageTime.toString())
            put("timebase", if (source == C.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) "realtime" else "unknown")
            put("camera_id", camera?.id)
            put("physical_id", r[R.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID])
            put("orientation", rotation)
            put("sensor_width_mm", sensorWidth.toDouble())
            put("focal_mm", r[R.LENS_FOCAL_LENGTH]?.toDouble())
            put("exposure_ns", r[R.SENSOR_EXPOSURE_TIME])
            put("rolling_shutter_ns", r[R.SENSOR_ROLLING_SHUTTER_SKEW])
            put("iso", r[R.SENSOR_SENSITIVITY])
            put("focus_diopters", r[R.LENS_FOCUS_DISTANCE]?.toDouble())
            r[R.SCALER_CROP_REGION]?.let { rect ->
                put("crop", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
            }
            put("gyro_rad_s", pending.speed.toDouble())
            pending.frame?.let { q ->
                put("preview_luma", q.mean)
                put("preview_edges", q.edges)
            }
        }
        pending.frame?.let { judge.saved(it, SystemClock.elapsedRealtime()) }
        onPhoto(data, pending.detail, info, pending.timeMs)
        whenDrained?.invoke()
    }

    fun finish(then: () -> Unit) {
        automatic = false
        worker.post {
            whenDrained = then
            if (ticket == null) then()
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        gyro = sqrt(v[0]*v[0] + v[1]*v[1] + v[2]*v[2])
        gyroTime = SystemClock.elapsedRealtime()
    }

    private fun speed() = if (SystemClock.elapsedRealtime() - gyroTime < 500) gyro else 0f
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun close() {
        if (closed) return
        closed = true
        automatic = false
        worker.post {
            sensors.unregisterListener(this)
            session?.close()
            camera?.close()
            analysis?.close()
            photo?.close()
            preview?.release()
            ticket = null
            thread.quitSafely()
        }
    }
}
