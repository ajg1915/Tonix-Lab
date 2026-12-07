package com.tonixlab.karaoke

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Front camera: a live preview on the Sing screen, and a video-only recording of you
 * while you sing. The sound comes from the karaoke mix afterwards (see Video.kt), so your
 * voice effects stay exactly as they are.
 */
@SuppressLint("MissingPermission")
class Cam(private val ctx: Context, private val view: TextureView, private val onProblem: (String) -> Unit) {

    /** A finished camera clip. [startNanos] is when its first frame was taken (System.nanoTime clock). */
    class Clip(val file: File, val startNanos: Long, val rotation: Int)

    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var th: HandlerThread? = null
    private var h: Handler? = null

    // ---- owned by the camera thread ----
    private var dev: CameraDevice? = null
    private var opening = false
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var recorder: MediaRecorder? = null
    private var recFile: File? = null
    private var tsRealtime = false
    private var previewSize = Size(1280, 720)
    private var videoSize = Size(1280, 720)
    private var rotation = 270

    @Volatile private var wanted = false
    @Volatile var ready = false
        private set
    @Volatile var recording = false
        private set
    @Volatile private var armedAt = 0L
    @Volatile private var firstFrame = 0L

    private val frameCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
            val armed = armedAt
            if (firstFrame == 0L && armed > 0L) {
                val n = toNano(timestamp)
                if (n >= armed) firstFrame = n
            }
        }
    }

    init {
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, hgt: Int) {
                h?.post { if (wanted) { if (dev == null) openDevice() else startPreview() } }
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, hgt: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                val hh = h
                if (hh == null) return true
                val latch = CountDownLatch(1)
                hh.post {
                    try {
                        if (!recording) {
                            try { session?.close() } catch (e: Exception) { }
                            session = null
                            ready = false
                        }
                        previewSurface?.release()
                        previewSurface = null
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(2, TimeUnit.SECONDS)
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    /** Turns the front camera on (preview). Safe to call more than once. */
    fun open() {
        wanted = true
        if (th == null) {
            val t = HandlerThread("karaoke-cam").also { it.start() }
            th = t
            h = Handler(t.looper)
        }
        h?.post { openDevice() }
    }

    /** Turns the camera off. A clip that is still recording is thrown away. */
    fun close() {
        wanted = false
        h?.post {
            if (recording) {
                recording = false
                try { recorder?.stop() } catch (e: Exception) { }
                recFile?.delete()
            }
            cleanupRecorder()
            try { session?.close() } catch (e: Exception) { }
            session = null
            dev?.close()
            dev = null
            ready = false
        }
    }

    fun shutdown() {
        close()
        th?.quitSafely()
        th = null
        h = null
    }

    // ------------------------------------------------------------ camera thread

    private fun findFront(): String? = try {
        cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        }
    } catch (e: Exception) {
        null
    }

    private fun pick(sizes: Array<Size>?, maxW: Int, maxH: Int): Size {
        if (sizes.isNullOrEmpty()) return Size(1280, 720)
        val fits = sizes.filter { it.width <= maxW && it.height <= maxH }
        val wide = fits.filter { it.width * 9 == it.height * 16 }
        return (wide.ifEmpty { fits }).maxByOrNull { it.width * it.height } ?: Size(1280, 720)
    }

    private fun openDevice() {
        if (dev != null || opening || !wanted) return
        if (!view.isAvailable) return // opened when the preview surface is ready
        val id = findFront()
        if (id == null) {
            onProblem("This phone has no front camera.")
            return
        }
        try {
            val ch = cm.getCameraCharacteristics(id)
            rotation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
            tsRealtime = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            previewSize = pick(map?.getOutputSizes(SurfaceTexture::class.java), 1280, 720)
            videoSize = pick(map?.getOutputSizes(MediaRecorder::class.java), 1920, 1080)
            opening = true
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    opening = false
                    if (!wanted) { d.close(); return }
                    dev = d
                    startPreview()
                }
                override fun onDisconnected(d: CameraDevice) {
                    opening = false
                    d.close()
                    if (dev === d) dev = null
                    ready = false
                }
                override fun onError(d: CameraDevice, error: Int) {
                    opening = false
                    d.close()
                    if (dev === d) dev = null
                    ready = false
                    onProblem("The camera is busy in another app. Close it and come back to Sing.")
                }
            }, h)
        } catch (e: Exception) {
            opening = false
            onProblem("Could not open the camera: ${e.message ?: "unknown error"}")
        }
    }

    private fun previewTarget(): Surface? {
        previewSurface?.let { return it }
        val st = view.surfaceTexture ?: return null
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        return Surface(st).also { previewSurface = it }
    }

    private fun startPreview() {
        val d = dev ?: return
        val ps = previewTarget() ?: return
        try { session?.close() } catch (e: Exception) { }
        session = null
        ready = false
        try {
            @Suppress("DEPRECATION")
            d.createCaptureSession(listOf(ps), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (dev !== d) { s.close(); return }
                    session = s
                    try {
                        val rb = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        rb.addTarget(ps)
                        rb.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                        s.setRepeatingRequest(rb.build(), null, h)
                        ready = true
                    } catch (e: Exception) {
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    onProblem("Could not start the camera preview.")
                }
            }, h)
        } catch (e: Exception) {
            onProblem("Could not start the camera preview.")
        }
    }

    /** Starts filming into [file]. [done] is called on the camera thread with true once frames are going in. */
    fun startRecording(file: File, done: (Boolean) -> Unit) {
        val hh = h ?: return done(false)
        hh.post {
            val d = dev
            val ps = previewTarget()
            if (d == null || ps == null || recording) { done(false); return@post }
            try {
                try { session?.close() } catch (e: Exception) { }
                session = null
                ready = false
                val mr = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder()
                recorder = mr
                recFile = file
                mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mr.setOutputFile(file.absolutePath)
                mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                mr.setVideoSize(videoSize.width, videoSize.height)
                mr.setVideoFrameRate(30)
                mr.setVideoEncodingBitRate(if (videoSize.width * videoSize.height >= 1920 * 1080) 10_000_000 else 6_000_000)
                mr.setOrientationHint(rotation)
                mr.prepare()
                val rs = mr.surface
                @Suppress("DEPRECATION")
                d.createCaptureSession(listOf(ps, rs), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        try {
                            val rb = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                            rb.addTarget(ps)
                            rb.addTarget(rs)
                            rb.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                            firstFrame = 0L
                            armedAt = 0L
                            s.setRepeatingRequest(rb.build(), frameCb, h)
                            armedAt = System.nanoTime()
                            mr.start()
                            recording = true
                            ready = true
                            done(true)
                        } catch (e: Exception) {
                            cleanupRecorder()
                            file.delete()
                            startPreview()
                            done(false)
                        }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        cleanupRecorder()
                        file.delete()
                        startPreview()
                        done(false)
                    }
                }, h)
            } catch (e: Exception) {
                cleanupRecorder()
                file.delete()
                startPreview()
                done(false)
            }
        }
    }

    /** Stops filming and returns the clip, or null if nothing usable was filmed. Do not call on the camera thread. */
    fun stopRecording(): Clip? {
        val hh = h ?: return null
        var out: Clip? = null
        val latch = CountDownLatch(1)
        hh.post {
            try {
                if (recording) {
                    recording = false
                    try { session?.stopRepeating() } catch (e: Exception) { }
                    val f = recFile
                    val ok = try { recorder?.stop(); true } catch (e: Exception) { false }
                    cleanupRecorder()
                    if (ok && f != null && f.length() > 0) {
                        out = Clip(f, if (firstFrame > 0L) firstFrame else armedAt, rotation)
                    } else {
                        f?.delete()
                    }
                    if (wanted) startPreview()
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(8, TimeUnit.SECONDS)
        return out
    }

    private fun cleanupRecorder() {
        recorder?.let {
            try { it.reset() } catch (e: Exception) { }
            try { it.release() } catch (e: Exception) { }
        }
        recorder = null
        recFile = null
    }

    /** Camera timestamps to the System.nanoTime clock the audio engine uses. */
    private fun toNano(ts: Long): Long {
        val now = System.nanoTime()
        val rt = SystemClock.elapsedRealtimeNanos()
        if (tsRealtime) return ts - rt + now
        if (kotlin.math.abs(ts - now) < 5_000_000_000L) return ts
        if (kotlin.math.abs(ts - rt) < 5_000_000_000L) return ts - rt + now
        return now
    }
}
