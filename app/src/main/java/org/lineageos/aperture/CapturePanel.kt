// SPDX-License-Identifier: Apache-2.0
package org.lineageos.aperture

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ContentValues
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.*
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.*
import android.widget.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.min

/** Temporary capture panel. CameraX releases the lens before we start Camera2. */
internal class CapturePanel(
    private val host: CameraActivity, private val lens: String, private val mode: LensMode,
    private val audio: Boolean,
) : Dialog(host, R.style.Theme_Aperture_Camera) {
    companion object {
        private const val TAG = "ApertureCamera"
        private val writer = Executors.newSingleThreadExecutor()
    }

    private val main = Handler(Looper.getMainLooper())
    private val manager = host.getSystemService(CameraManager::class.java)
    private val info = manager.getCameraCharacteristics(lens)
    private val orientation = info[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90
    private val size = mode.size
    private val displaySize = if (mode.highSpeed) size else
        info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
            .getOutputSizes(SurfaceHolder::class.java).filter { it.width <= 1920 && it.height <= 1080 }
            .minByOrNull { kotlin.math.abs(it.width.toDouble()/it.height - size.width.toDouble()/size.height) -
                it.width * it.height * 1e-10 } ?: Size(1280, 720)
    private val view = SurfaceView(context)
    private val status = text("", 15f)
    private val shutter = Button(context)
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var movie: File? = null
    private var recording = false
    private var closed = false
    private var opening: Job? = null
    private val ready get() = when {
        mode.slowMotion -> "${mode.speedLabel} slow motion  ·  No audio"
        mode.highSpeed -> "High speed  ·  No audio"
        mode.video -> if (audio) "Mic on" else "Mic off"
        else -> "JPEG"
    }
    private fun dp(px: Int) = (px * context.resources.displayMetrics.density).toInt()
    private fun text(s: String, sp: Float) = TextView(context).apply {
        textSize = sp; text = s; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setBackgroundDrawableResource(android.R.color.black)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(12), 0, dp(12))
            setOnApplyWindowInsetsListener { v, insets ->
                val pad = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(pad.left, pad.top + dp(12), pad.right, pad.bottom + dp(12))
                insets
            }
        }
        panel.addView(text(mode.label, 19f), -1, dp(42))
        val box = FrameLayout(context)
        panel.addView(box, LinearLayout.LayoutParams(-1, 0, 1f))
        box.addView(view, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        box.addOnLayoutChangeListener { _, l,t,r,b,_,_,_,_ ->
            val portrait = orientation % 180 != 0
            val w = if (portrait) displaySize.height else displaySize.width
            val h = if (portrait) displaySize.width else displaySize.height
            val scale = min((r-l).toFloat()/w, (b-t).toFloat()/h)
            view.layoutParams = FrameLayout.LayoutParams((w*scale).toInt(), (h*scale).toInt(), Gravity.CENTER)
        }
        status.text = "Opening camera…"
        panel.addView(status, -1, dp(46))
        val actions = FrameLayout(context)
        actions.addView(Button(context).apply {
            text = "Done"; isAllCaps = false; setTextColor(Color.WHITE); setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { dismiss() }
        }, FrameLayout.LayoutParams(dp(96), dp(56), Gravity.START or Gravity.CENTER_VERTICAL))
        actions.addView(shutter, FrameLayout.LayoutParams(dp(82), dp(82), Gravity.CENTER))
        panel.addView(actions, -1, dp(98))
        shutter.setOnClickListener {
            safe {
                if (!mode.video) shoot()
                else if (!recording) startMovie() else stopMovie(true)
            }
        }
        setShutter(false)
        setContentView(panel)
        view.holder.setFixedSize(displaySize.width, displaySize.height)
        view.holder.addCallback(object: SurfaceHolder.Callback {
            override fun surfaceChanged(h: SurfaceHolder, fmt: Int, w: Int, height: Int) {}
            override fun surfaceCreated(h: SurfaceHolder) {
                opening = host.lifecycleScope.launch {
                    host.awaitCameraRelease(lens)
                    if (!closed && h.surface.isValid) open()
                }
            }
            override fun surfaceDestroyed(h: SurfaceHolder) { if (!closed) dismiss() }
        })
    }

    private fun setShutter(enabled: Boolean) {
        shutter.isEnabled = enabled
        shutter.alpha = if (enabled) 1f else 0.45f
        shutter.contentDescription = when {
            !mode.video -> "Take photo"
            recording -> "Stop recording"
            else -> "Start recording"
        }
        shutter.text = if (recording) "■" else ""
        shutter.textSize = 23f
        shutter.setTextColor(Color.WHITE)
        shutter.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(3), Color.WHITE)
            setColor(if (mode.video) host.getColor(R.color.rec_red) else Color.WHITE)
        }
    }

    private fun fail(message: String, error: Exception? = null) {
        if (closed) return
        Log.e(TAG, message, error)
        status.text = message
        setShutter(false)
    }

    private inline fun safe(block: () -> Unit) {
        if (!closed) try { block() } catch (e: Exception) { fail("Capture unavailable. Tap Done to return.", e) }
    }

    @SuppressLint("MissingPermission")
    private fun open(): Unit = safe {
        manager.openCamera(lens, object: CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (closed) { device.close(); return }
                camera = device
                safe { if (mode.video) setupMovie(device) else setupPhoto(device) }
            }
            override fun onDisconnected(device: CameraDevice) {
                release(device)
                fail("Camera disconnected. Tap Done to return.")
            }
            override fun onError(device: CameraDevice, code: Int) {
                release(device)
                fail("Camera unavailable ($code). Tap Done to return.")
            }
        }, main)
    }

    private fun callback(start: (CameraCaptureSession) -> Unit) =
        object: CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (closed || camera == null) { s.close(); return }
                session = s
                safe { start(s); if (!recording) { status.text = ready; setShutter(true) } }
            }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                s.close()
                fail("Session unavailable")
            }
        }

    private fun setupPhoto(device: CameraDevice) {
        val r = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        reader = r
        r.setOnImageAvailableListener({ src ->
            safe {
                val data = src.acquireNextImage()?.use { img ->
                    val bytes = img.planes[0].buffer
                    ByteArray(bytes.remaining()).also { bytes.get(it) }
                } ?: return@safe
                save(null, data)
            }
        }, main)
        val preview = view.holder.surface
        device.createCaptureSession(listOf(preview, r.surface), callback { s ->
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(preview) }
            s.setRepeatingRequest(request.build(), null, main)
        }, main)
    }

    private fun shoot() {
        setShutter(false)
        status.text = "Saving photo…"
        val request = camera!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader!!.surface)
            set(CaptureRequest.JPEG_ORIENTATION, orientation)
            set(CaptureRequest.JPEG_QUALITY, 97.toByte())
        }
        session!!.capture(request.build(), object: CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(s: CameraCaptureSession, req: CaptureRequest, failure: CaptureFailure) {
                fail("Capture failed")
            }
        }, main)
    }

    private fun setupMovie(device: CameraDevice) {
        val file = File.createTempFile("capture", ".mp4", host.cacheDir)
        movie = file
        val rec = MediaRecorder(host)
        recorder = rec
        if (audio) rec.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setOutputFile(file)
        if (audio) rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        // Preserve the profile's bits per captured frame as playback stretches.
        if (mode.slowMotion) rec.setCaptureRate(mode.fps.toDouble())
        rec.setVideoEncodingBitRate((mode.bitrate.toLong() * mode.playbackFps / mode.fps).toInt())
        rec.setVideoFrameRate(mode.playbackFps)
        rec.setVideoSize(size.width, size.height)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.setOrientationHint(orientation)
        rec.setOnErrorListener { _, what, _ -> fail("Recorder error ($what)") }
        rec.prepare()
        val preview = view.holder.surface
        // CamX rejects a preview-only high-speed burst. Keep a normal preview
        // until the shutter starts a constrained session with both targets.
        device.createCaptureSession(listOf(preview), callback { s ->
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
            }
            s.setRepeatingRequest(request.build(), null, main)
        }, main)
    }

    private fun startMovie() {
        setShutter(false)
        status.text = "Starting…"
        val device = camera!!
        val preview = view.holder.surface
        val encoder = recorder!!.surface
        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(encoder)
            addTarget(preview)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(mode.fps, mode.fps))
        }.build()
        session?.stopRepeating()
        session?.close()
        session = null
        val outputs = listOf(preview, encoder).map { android.hardware.camera2.params.OutputConfiguration(it) }
        val sessionType = if (mode.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED
            else SessionConfiguration.SESSION_REGULAR
        val config = SessionConfiguration(
            sessionType,
            outputs, host.mainExecutor, callback { s ->
                if (s is CameraConstrainedHighSpeedCaptureSession) {
                    s.setRepeatingBurst(s.createHighSpeedRequestList(request), null, main)
                } else {
                    s.setRepeatingRequest(request, null, main)
                }
                recorder!!.start()
                showTimer()
            }
        )
        config.sessionParameters = request
        device.createCaptureSession(config)
    }

    private fun showTimer() {
        recording = true
        setShutter(true)
        val start = SystemClock.elapsedRealtime()
        main.post(object: Runnable {
            override fun run() {
                if (closed || !recording) return
                val sec = (SystemClock.elapsedRealtime() - start) / 1000
                status.text = String.format(Locale.US, "Recording  ·  %02d:%02d  ·  No audio", sec / 60, sec % 60)
                main.postDelayed(this, 250)
            }
        })
    }

    private fun stopMovie(reopen: Boolean) {
        if (!recording) return
        recording = false
        setShutter(false)
        status.text = "Saving video…"
        runCatching { session?.stopRepeating() }
        val valid = runCatching { recorder!!.stop() }.isSuccess
        session?.close()
        session = null
        recorder?.release()
        recorder = null
        val file = movie!!
        movie = null
        if (valid && file.length() > 0) save(file, null)
        else {
            file.delete()
            Toast.makeText(host, "Recording too short", Toast.LENGTH_SHORT).show()
        }
        if (reopen) main.postDelayed({ safe { camera?.let { setupMovie(it) } } }, 250)
    }

    private fun save(file: File?, bytes: ByteArray?) {
        val resolver = host.contentResolver
        val target = if (file == null) MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        writer.execute {
            val result = runCatching {
                val values = ContentValues().apply {
                    val suffix = when {
                        file == null -> ".jpg"
                        mode.slowMotion -> "_slow_${mode.fps}fps.mp4"
                        else -> "_${mode.fps}fps.mp4"
                    }
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "ApertureCamera_${System.currentTimeMillis()}$suffix")
                    put(MediaStore.MediaColumns.MIME_TYPE, if (file == null) "image/jpeg" else "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = checkNotNull(resolver.insert(target, values))
                try {
                    checkNotNull(resolver.openOutputStream(uri)).use { out ->
                        if (file != null) file.inputStream().use { it.copyTo(out) }
                        else out.write(bytes!!)
                    }
                    check(resolver.update(uri, ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }, null, null) == 1)
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
            }
            file?.delete()
            result.exceptionOrNull()?.let { Log.e(TAG, "Saving failed", it) }
            main.post {
                if (!closed && !mode.video) {
                    setShutter(true)
                    status.text = if (result.isSuccess) "Photo saved" else "Save failed"
                } else if (result.isFailure || !closed) {
                    Toast.makeText(host, if (result.isSuccess) "Video saved" else "Save failed", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // Yield immediately on preemption. Leave the panel idle until the user
    // returns to the viewfinder, instead of competing with the new client.
    private fun release(device: CameraDevice? = camera) {
        // Keep pending CameraDevice callbacks alive so a late onOpened can close its device.
        opening?.cancel()
        opening = null
        if (recording) stopMovie(false)
        session?.close()
        session = null
        device?.close()
        camera = null
        recorder?.release()
        recorder = null
        reader?.close()
        reader = null
        movie?.delete()
        movie = null
    }

    override fun dismiss() {
        if (!closed) {
            closed = true
            release()
        }
        super.dismiss()
    }
}
