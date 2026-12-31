package com.aniwa.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CaptureRequest as CR

enum class Mode(val label: String) { NIGHT("Night"), PORTRAIT("Portrait"), PHOTO("Photo"), VIDEO("Video"), PRO("Pro") }

class Lens(val id: String, val c: CC) {
    val front = c[CC.LENS_FACING] == CC.LENS_FACING_FRONT
    val angle: Float = run {
        val f = c[CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: 4f
        val s = c[CC.SENSOR_INFO_PHYSICAL_SIZE]
        if (s == null) 65f else Math.toDegrees(2 * atan((s.width / (2 * f)).toDouble())).toFloat()
    }
    val turn = c[CC.SENSOR_ORIENTATION] ?: 90
    val caps = c[CC.REQUEST_AVAILABLE_CAPABILITIES] ?: IntArray(0)
    val manual = CC.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps && c[CC.SENSOR_INFO_SENSITIVITY_RANGE] != null && c[CC.SENSOR_INFO_EXPOSURE_TIME_RANGE] != null
    val iso: Range<Int> = c[CC.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 800)
    val ns: Range<Long> = c[CC.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(100_000L, 33_000_000L)
    val flash = c[CC.FLASH_INFO_AVAILABLE] == true
    val afModes = c[CC.CONTROL_AF_AVAILABLE_MODES] ?: IntArray(0)
    val focuses = CR.CONTROL_AF_MODE_AUTO in afModes
    val nearest = c[CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
    val maxZoom = min(8f, max(1f, c[CC.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: 1f))
    val active: Rect = c[CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE] ?: Rect(0, 0, 4000, 3000)
    val awb = c[CC.CONTROL_AWB_AVAILABLE_MODES] ?: IntArray(0)
    val evRange: Range<Int> = c[CC.CONTROL_AE_COMPENSATION_RANGE] ?: Range(0, 0)
    val evStep = c[CC.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: 0f
    fun has(key: CC.Key<IntArray>, v: Int) = c[key]?.contains(v) == true
    fun sizes(format: Int): List<Size> {
        val m = c[CC.SCALER_STREAM_CONFIGURATION_MAP] ?: return emptyList()
        val hi = if (CC.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE in caps) m.getHighResolutionOutputSizes(format)?.toList().orEmpty() else emptyList()
        return m.getOutputSizes(format)?.toList().orEmpty() + hi
    }
}

/** What the person has chosen. Zero or null means automatic. */
class Dials {
    @Volatile var zoom = 1f
    @Volatile var ev = 0f            // -2..2 stops
    @Volatile var flash = 0          // 0 off, 1 auto, 2 on
    @Volatile var iso = 0
    @Volatile var ns = 0L
    @Volatile var focus = -1f        // 0 far .. 1 near
    @Volatile var awb = CR.CONTROL_AWB_MODE_AUTO
    @Volatile var glare = 0f         // how much of the preview is burnt out
}

/** A finished burst, waiting to be developed. */
class Shot(val engine: Long, val w: Int, val h: Int, val turn: Int, val mirror: Boolean, val night: Boolean, val dim: Float, val mode: Mode, val note: String)

/** Runs the camera. All camera calls happen on its own thread, so the screen never freezes. */
@SuppressLint("MissingPermission")
class Cam(private val ctx: Context, private val on: Listener) {
    interface Listener {
        fun previewShape(w: Int, h: Int)
        fun ready(lens: Lens)
        fun frame(done: Int, total: Int)
        fun shot(s: Shot)
        fun trouble(message: String)
    }

    private val mgr = ctx.getSystemService(CameraManager::class.java)
    private val ui = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("camera").apply { start() }
    private val bg = Handler(thread.looper)
    private val shooter = Executors.newSingleThreadExecutor()
    private val prefs = ctx.getSharedPreferences("camera", 0)

    val lenses: List<Lens> = runCatching {
        mgr.cameraIdList.map { Lens(it, mgr.getCameraCharacteristics(it)) }.filter {
            CC.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in it.caps && it.sizes(ImageFormat.JPEG).isNotEmpty()
        }
    }.getOrDefault(emptyList())
    val main = lenses.firstOrNull { !it.front }
    val selfie = lenses.firstOrNull { it.front }
    val wide = main?.let { m -> lenses.filter { !it.front && it.id != m.id && it.angle > m.angle * 1.25f }.maxByOrNull { it.angle } }

    val dials = Dials()
    @Volatile var lens: Lens? = main ?: selfie; private set
    @Volatile var mode = Mode.PHOTO; private set
    @Volatile var last: TotalCaptureResult? = null; private set
    @Volatile var busy = false; private set
    @Volatile var recording = false; private set

    private var texture: SurfaceTexture? = null
    private var preview: Surface? = null
    private var gen = 0
    @Volatile private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var builder: CR.Builder? = null
    private var reader: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var tapped = false
    private val lock = Any()
    @Volatile private var collector: Collector? = null

    // ---- Opening and closing ----

    fun start(t: SurfaceTexture) = bg.post { texture = t; reopen() }
    fun stop() { val done = CountDownLatch(1); bg.post { closeAll(); texture = null; done.countDown() }; done.await(2500, TimeUnit.MILLISECONDS) }
    fun use(l: Lens, m: Mode) = bg.post {
        if (busy) return@post
        val same = l.id == lens?.id && device != null
        val shape = (m == Mode.VIDEO) != (mode == Mode.VIDEO)
        lens = l; mode = m; tapped = false
        if (!same) { dials.zoom = 1f; reopen() } else if (shape || session == null) configure() else refresh()
    }

    private fun closeAll() {
        gen++
        if (recording) finishRecorder()
        runCatching { session?.close() }; session = null
        runCatching { device?.close() }; device = null
        runCatching { reader?.close() }; reader = null
        runCatching { preview?.release() }; preview = null
        last = null
    }

    private fun reopen() {
        closeAll()
        val l = lens ?: return tell("This phone did not show me a camera I can use.")
        if (texture == null) return
        val g = gen
        try {
            mgr.openCamera(l.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { if (g != gen) d.close() else { device = d; configure() } }
                override fun onDisconnected(d: CameraDevice) { d.close(); if (g == gen) { device = null; session = null; again("Another app took the camera. Come back to Aniwa when it is closed.") } }
                override fun onError(d: CameraDevice, e: Int) { d.close(); if (g == gen) { device = null; session = null; again("The camera stopped (error $e). Close other camera apps and open Aniwa again.") } }
            }, bg)
        } catch (e: Exception) { again("The camera could not open: ${e.message}") }
    }

    private var tries = 0
    /** Cameras sometimes drop out. Open it again quietly a few times before bothering anyone. */
    private fun again(message: String) {
        if (texture == null) return
        if (++tries > 4) { tries = 0; return tell(message) }
        val g = gen
        bg.postDelayed({ if (g == gen && texture != null) reopen() }, 500L * tries)
    }

    /** How this phone gives full-size photos. Starts with the best way and steps down if the phone refuses. */
    private fun step(l: Lens) = prefs.getInt("step-${l.id}", 0)
    fun source(l: Lens): Pair<Int, Size> {
        val jpg = l.sizes(ImageFormat.JPEG).filter(::fourThree).ifEmpty { l.sizes(ImageFormat.JPEG) }.filter { area(it) <= 17_000_000 }.maxByOrNull(::area) ?: Size(1920, 1080)
        val yuv = l.sizes(ImageFormat.YUV_420_888).filter { fourThree(it) && area(it) <= 17_000_000 }.sortedByDescending(::area)
        val best = yuv.firstOrNull()
        return when (step(l)) {
            0 -> if (best != null && area(best) >= area(jpg) * .6) ImageFormat.YUV_420_888 to best else ImageFormat.JPEG to jpg
            1 -> ImageFormat.JPEG to jpg
            else -> yuv.firstOrNull { area(it) <= 8_500_000 }?.let { ImageFormat.YUV_420_888 to it } ?: (ImageFormat.JPEG to jpg)
        }
    }
    private var refusals = 0; private var empty = 0 // only a repeated failure means the phone really can't do it
    private fun stepDown(l: Lens): Boolean { val s = step(l); if (s >= 2) return false; prefs.edit().putInt("step-${l.id}", s + 1).apply(); return true }
    private fun area(s: Size) = s.width * s.height
    private fun fourThree(s: Size) = abs(s.width * 3 - s.height * 4) < s.width / 20

    private fun configure() {
        val d = device ?: return; val l = lens ?: return; val t = texture ?: return
        runCatching { session?.close() }; session = null
        runCatching { reader?.close() }; reader = null
        last = null
        val video = mode == Mode.VIDEO
        val ps = l.c[CC.SCALER_STREAM_CONFIGURATION_MAP]?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val p = ps.filter { it.width <= 1920 && it.height <= 1088 && if (video) abs(it.width * 9 - it.height * 16) < 40 else fourThree(it) }.maxByOrNull(::area)
            ?: ps.filter { it.width <= 1920 }.maxByOrNull(::area) ?: Size(640, 480)
        t.setDefaultBufferSize(p.width, p.height)
        val s = preview ?: Surface(t).also { preview = it }
        ui.post { on.previewShape(p.height, p.width) }
        val outs = arrayListOf(s)
        if (!video) {
            val (f, z) = source(l)
            val r = ImageReader.newInstance(z.width, z.height, f, 4)
            r.setOnImageAvailableListener({ q -> runCatching { q.acquireNextImage() }.getOrNull()?.use { i -> collector?.take(i) } }, bg)
            reader = r; outs += r.surface
        }
        open(d, outs, if (video) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW) { ok ->
            if (ok) ui.post { on.ready(l) }
            else if (refusals++ == 0) again("The camera did not start. Open Aniwa again.") // may be a passing hiccup
            else if (!video && stepDown(l)) configure() else tell("This phone refused the camera settings. Open Settings, then Camera checker, and send me the report.")
        }
    }

    @Suppress("DEPRECATION")
    private fun open(d: CameraDevice, outs: List<Surface>, template: Int, done: (Boolean) -> Unit) {
        val g = gen
        try {
            d.createCaptureSession(outs, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(c: CameraCaptureSession) {
                    if (g != gen) return
                    session = c
                    val b = d.createCaptureRequest(template)
                    b.addTarget(outs[0]); if (template == CameraDevice.TEMPLATE_RECORD && outs.size > 1) b.addTarget(outs[1])
                    synchronized(lock) { builder = b }
                    done(refresh())
                }
                override fun onConfigureFailed(c: CameraCaptureSession) { if (g == gen) done(false) }
            }, bg)
        } catch (e: Exception) { done(false) }
    }

    // ---- Live settings ----

    private val watch = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CR, t: TotalCaptureResult) { last = t }
    }

    fun apply() = bg.post { if (!busy) refresh() }

    private fun refresh(): Boolean = synchronized(lock) {
        val b = builder ?: return false; val l = lens ?: return false; val s = session ?: return false
        common(b, l)
        val m = b[CR.CONTROL_AF_MODE]
        if (dials.focus >= 0 && mode == Mode.PRO && l.nearest > 0) { b[CR.CONTROL_AF_MODE] = CR.CONTROL_AF_MODE_OFF; b[CR.LENS_FOCUS_DISTANCE] = dials.focus * l.nearest }
        else if (!(tapped && m == CR.CONTROL_AF_MODE_AUTO)) b[CR.CONTROL_AF_MODE] = continuous(l)
        if (mode == Mode.VIDEO) b[CR.FLASH_MODE] = if (dials.flash == 2 && l.flash) CR.FLASH_MODE_TORCH else CR.FLASH_MODE_OFF
        return runCatching { s.setRepeatingRequest(b.build(), watch, bg) }.isSuccess
    }

    private fun continuous(l: Lens): Int {
        val want = if (mode == Mode.VIDEO) CR.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CR.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        return if (want in l.afModes) want else if (l.focuses) CR.CONTROL_AF_MODE_AUTO else CR.CONTROL_AF_MODE_OFF
    }

    private fun common(b: CR.Builder, l: Lens) {
        val pro = mode == Mode.PRO
        b[CR.CONTROL_MODE] = CR.CONTROL_MODE_AUTO
        b[CR.SCALER_CROP_REGION] = crop(l)
        b[CR.CONTROL_AWB_MODE] = if (pro && dials.awb in l.awb) dials.awb else CR.CONTROL_AWB_MODE_AUTO
        if (pro && l.manual && (dials.iso > 0 || dials.ns > 0)) {
            val i = last?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 200; val t = last?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 10_000_000L
            val ns = if (dials.ns > 0) dials.ns else t; val iso = if (dials.iso > 0) dials.iso else i
            b[CR.CONTROL_AE_MODE] = CR.CONTROL_AE_MODE_OFF
            b[CR.SENSOR_SENSITIVITY] = iso.coerceIn(l.iso.lower, l.iso.upper); b[CR.SENSOR_EXPOSURE_TIME] = ns.coerceIn(l.ns.lower, l.ns.upper)
            b[CR.SENSOR_FRAME_DURATION] = max(33_333_333L, ns)
        } else {
            b[CR.CONTROL_AE_MODE] = CR.CONTROL_AE_MODE_ON
            if (l.evStep > 0) b[CR.CONTROL_AE_EXPOSURE_COMPENSATION] = Math.round(dials.ev / l.evStep).coerceIn(l.evRange.lower, l.evRange.upper)
            fps(l)?.let { b[CR.CONTROL_AE_TARGET_FPS_RANGE] = it }
        }
        val ois = l.has(CC.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, CR.LENS_OPTICAL_STABILIZATION_MODE_ON)
        if (ois) b[CR.LENS_OPTICAL_STABILIZATION_MODE] = CR.LENS_OPTICAL_STABILIZATION_MODE_ON
        if (mode == Mode.VIDEO && !ois && l.has(CC.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, CR.CONTROL_VIDEO_STABILIZATION_MODE_ON))
            b[CR.CONTROL_VIDEO_STABILIZATION_MODE] = CR.CONTROL_VIDEO_STABILIZATION_MODE_ON
    }

    private fun fps(l: Lens): Range<Int>? {
        val r = l.c[CC.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]?.filter { it.upper == 30 }.orEmpty()
        return if (mode == Mode.VIDEO) r.firstOrNull { it.lower == 30 } ?: r.maxByOrNull { it.lower } else r.minByOrNull { it.lower }
    }

    private fun crop(l: Lens): Rect {
        val a = l.active; val z = dials.zoom.coerceIn(1f, l.maxZoom); val w = (a.width() / z).toInt(); val h = (a.height() / z).toInt()
        val x = (a.width() - w) / 2; val y = (a.height() - h) / 2
        return Rect(x, y, x + w, y + h)
    }

    /** Tap to focus. x and y are 0..1 across the upright preview. */
    fun focusAt(x: Float, y: Float) = bg.post {
        val l = lens ?: return@post
        if (busy) return@post
        val px = if (l.front) 1 - x else x
        val (sx, sy) = when (l.turn) { 90 -> y to 1 - px; 270 -> 1 - y to px; 180 -> 1 - px to 1 - y; else -> px to y }
        val c = crop(l); val r = c.width() / 14
        val cx = c.left + (sx * c.width()).toInt(); val cy = c.top + (sy * c.height()).toInt()
        val m = arrayOf(MeteringRectangle(Rect(max(c.left, cx - r), max(c.top, cy - r), min(c.right, cx + r), min(c.bottom, cy + r)), 1000))
        synchronized(lock) {
            val b = builder ?: return@post; val s = session ?: return@post
            runCatching {
                if ((l.c[CC.CONTROL_MAX_REGIONS_AE] ?: 0) > 0) b[CR.CONTROL_AE_REGIONS] = m
                if (l.focuses) {
                    if ((l.c[CC.CONTROL_MAX_REGIONS_AF] ?: 0) > 0) b[CR.CONTROL_AF_REGIONS] = m
                    tapped = true
                    b[CR.CONTROL_AF_MODE] = CR.CONTROL_AF_MODE_AUTO
                    trigger(b, s, CR.CONTROL_AF_TRIGGER_CANCEL); s.setRepeatingRequest(b.build(), watch, bg); trigger(b, s, CR.CONTROL_AF_TRIGGER_START)
                } else s.setRepeatingRequest(b.build(), watch, bg)
            }
        }
        bg.removeCallbacks(relax); bg.postDelayed(relax, 6000)
    }

    private val relax = Runnable { if (!busy) unlock() }

    private fun trigger(b: CR.Builder, s: CameraCaptureSession, v: Int) {
        b[CR.CONTROL_AF_TRIGGER] = v; s.capture(b.build(), watch, bg); b[CR.CONTROL_AF_TRIGGER] = CR.CONTROL_AF_TRIGGER_IDLE
    }

    private fun unlock() {
        synchronized(lock) {
            val b = builder ?: return; val s = session ?: return
            runCatching {
                if (lens?.focuses == true) trigger(b, s, CR.CONTROL_AF_TRIGGER_CANCEL)
                b[CR.CONTROL_AF_REGIONS] = null; b[CR.CONTROL_AE_REGIONS] = null
                b[CR.CONTROL_AE_LOCK] = false; b[CR.FLASH_MODE] = CR.FLASH_MODE_OFF
            }
            tapped = false
        }
        refresh()
    }

    // ---- Taking a photo ----

    private inner class Collector(val want: Int, val jpeg: Boolean) {
        val done = CountDownLatch(want)
        var engine = 0L; var w = 0; var h = 0
        val files = ArrayList<ByteArray>()
        var got = 0; var closed = false; var error: Throwable? = null
        @Synchronized fun take(i: Image) {
            if (closed || got >= want) return
            try {
                val p = i.planes
                if (jpeg) files += ByteArray(p[0].buffer.remaining()).also { p[0].buffer.get(it) }
                else {
                    if (engine == 0L) { w = i.width and 1.inv(); h = i.height and 1.inv(); engine = Native.create(w, h) }
                    Native.addYuv(engine, p[0].buffer, p[0].rowStride, p[1].buffer, p[2].buffer, p[1].rowStride, p[1].pixelStride)
                }
                got++
                val n = got; ui.post { on.frame(n, want) }
            } catch (e: Throwable) { error = e }
            done.countDown()
        }
        @Synchronized fun close() { closed = true }
    }

    fun shoot(upright: Int, mirror: Boolean) {
        if (busy || session == null || mode == Mode.VIDEO) return
        busy = true
        shooter.execute {
            var s: Shot? = null
            try { s = take(upright, mirror) } catch (e: Throwable) { tell("That photo did not work: ${e.message ?: e.javaClass.simpleName}. Try again.") }
            collector = null; busy = false
            bg.post { unlock() }
            s?.let { ui.post { on.shot(it) } } ?: ui.post { on.frame(0, 0) }
        }
    }

    private fun wait(ms: Long, ok: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) { if (ok()) return true; Thread.sleep(15) }
        return ok()
    }

    private fun take(upright: Int, mirror: Boolean): Shot? {
        val l = lens ?: return null; val s = session ?: return null; val d = device ?: return null; val r = reader ?: return null; val b = builder ?: return null
        val pro = mode == Mode.PRO
        val iso0 = last?.get(CaptureResult.SENSOR_SENSITIVITY); val ns0 = last?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val dark = iso0 != null && ns0 != null && Exposure.dark(iso0, ns0)
        val night = mode == Mode.NIGHT || (mode == Mode.PHOTO && dark)
        val fixed = pro && l.manual && (dials.iso > 0 || dials.ns > 0)
        // Bright skies or windows: take less light, then open the shadows afterwards.
        val dim = if (pro || night) 1f else if (dials.glare > .06f) .5f else if (dials.glare > .012f) .7f else 1f

        // Light first: a steady light during the whole burst, so every frame matches.
        val torch = l.flash && !pro && (dials.flash == 2 || (dials.flash == 1 && dark))
        if (torch) {
            synchronized(lock) { b[CR.FLASH_MODE] = CR.FLASH_MODE_TORCH; s.setRepeatingRequest(b.build(), watch, bg) }
            Thread.sleep(350); wait(1200) { settled() }
        }
        // Then focus, and hold it. Most blurry photos are taken before the lens has finished focusing.
        var sharp = "fixed focus"
        if (l.focuses && !(pro && dials.focus >= 0)) {
            val af = { last?.get(CaptureResult.CONTROL_AF_STATE) }
            if (tapped && af() == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) sharp = "tapped focus"
            else {
                fun go(mode: Int, ms: Long): Boolean {
                    synchronized(lock) {
                        b[CR.CONTROL_AF_MODE] = mode
                        s.setRepeatingRequest(b.build(), watch, bg)
                        trigger(b, s, CR.CONTROL_AF_TRIGGER_START)
                    }
                    Thread.sleep(60)
                    wait(ms) { af() == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || af() == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED }
                    return af() == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                }
                sharp = if (go(continuous(l), 1200)) "focus locked"
                else {
                    synchronized(lock) { trigger(b, s, CR.CONTROL_AF_TRIGGER_CANCEL) }
                    if (go(CR.CONTROL_AF_MODE_AUTO, 1500)) "focus locked, second try" else "focus not sure"
                }
            }
        }
        val mIso = last?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0; val mNs = last?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
        val plan = if (fixed || !l.manual || mIso <= 0 || mNs <= 0) null
        else Exposure.plan(mIso, mNs, l.iso.lower, l.iso.upper, l.ns.lower, l.ns.upper, dim, night, l.front)
        if (plan == null && !fixed) synchronized(lock) { // no manual control on this phone: ask the automatic exposure for the same thing
            if (dim < 1 && l.evStep > 0) b[CR.CONTROL_AE_EXPOSURE_COMPENSATION] = Math.round((dials.ev + if (dim < .6f) -1f else -.5f) / l.evStep).coerceIn(l.evRange.lower, l.evRange.upper)
            s.setRepeatingRequest(b.build(), watch, bg)
        }
        if (plan == null && !fixed && dim < 1) { Thread.sleep(250); wait(700) { settled() } }

        val jpeg = r.imageFormat == ImageFormat.JPEG
        val room = (270_000_000L / (r.width.toLong() * r.height * 3 / 2)).toInt()
        val n = when {
            fixed && dials.ns > 200_000_000L -> 1
            jpeg -> 5
            night || dials.zoom >= 1.5f -> min(10, room)
            else -> min(8, room)
        }.coerceAtLeast(1)
        val still = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        still.addTarget(r.surface); common(still, l)
        still[CR.CONTROL_AF_MODE] = b[CR.CONTROL_AF_MODE]; b[CR.LENS_FOCUS_DISTANCE]?.let { still[CR.LENS_FOCUS_DISTANCE] = it }
        if (torch) still[CR.FLASH_MODE] = CR.FLASH_MODE_TORCH
        if (plan != null) {
            still[CR.CONTROL_AE_MODE] = CR.CONTROL_AE_MODE_OFF
            still[CR.SENSOR_SENSITIVITY] = plan.iso; still[CR.SENSOR_EXPOSURE_TIME] = plan.ns; still[CR.SENSOR_FRAME_DURATION] = max(33_333_333L, plan.ns)
        } else if (!fixed) { still[CR.CONTROL_AE_EXPOSURE_COMPENSATION] = b[CR.CONTROL_AE_EXPOSURE_COMPENSATION]; still[CR.CONTROL_AE_LOCK] = true }
        if (l.c[CC.CONTROL_AWB_LOCK_AVAILABLE] == true) still[CR.CONTROL_AWB_LOCK] = true
        // The phone's own smoothing smears detail, so switch it off and let the merge clean the photo.
        listOf(CR.NOISE_REDUCTION_MODE_MINIMAL, CR.NOISE_REDUCTION_MODE_OFF, CR.NOISE_REDUCTION_MODE_FAST).firstOrNull { l.has(CC.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, it) }?.let { still[CR.NOISE_REDUCTION_MODE] = it }
        listOf(CR.EDGE_MODE_OFF, CR.EDGE_MODE_FAST).firstOrNull { l.has(CC.EDGE_AVAILABLE_EDGE_MODES, it) }?.let { still[CR.EDGE_MODE] = it }
        if (jpeg) still[CR.JPEG_QUALITY] = 98.toByte()

        val c = Collector(n, jpeg); collector = c
        val t0 = SystemClock.elapsedRealtime()
        val used = arrayOfNulls<TotalCaptureResult>(1)
        s.captureBurst(List(n) { still.build() }, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(x: CameraCaptureSession, q: CR, t: TotalCaptureResult) { used[0] = t }
            override fun onCaptureFailed(x: CameraCaptureSession, q: CR, f: CaptureFailure) { c.done.countDown() }
        }, bg)
        val perFrame = max(plan?.ns ?: 0L, if (fixed) dials.ns else 0L) / 1_000_000
        val limit = SystemClock.elapsedRealtime() + 6000 + n * (400 + perFrame)
        while (!c.done.await(200, TimeUnit.MILLISECONDS) && SystemClock.elapsedRealtime() < limit && device != null) Unit
        c.close(); collector = null
        val burst = SystemClock.elapsedRealtime() - t0
        ui.post { on.frame(-1, n) }
        if (jpeg) {
            val o = BitmapFactory.Options()
            for (f in c.files) {
                val bmp = BitmapFactory.decodeByteArray(f, 0, f.size, o) ?: continue
                if (c.engine == 0L) { c.w = bmp.width and 1.inv(); c.h = bmp.height and 1.inv(); c.engine = Native.create(c.w, c.h) }
                if (bmp.width >= c.w && bmp.height >= c.h) Native.addBitmap(c.engine, bmp)
                bmp.recycle()
            }
            c.files.clear()
        }
        if (c.engine == 0L || Native.count(c.engine) == 0) {
            if (c.engine != 0L) Native.free(c.engine)
            val repeated = ++empty >= 2 && device != null
            if (repeated) { empty = 0; stepDown(l) }
            bg.post { reopen() }
            tell(if (repeated) "The camera sent no picture. I have switched to another way of taking photos, so please try again." else "The camera hiccuped. Please take that photo again.")
            return null
        }
        empty = 0; refusals = 0; tries = 0
        val turn = (l.turn + (if (l.front) -upright else upright) + 360) % 360
        val ri = used[0]?.get(CaptureResult.SENSOR_SENSITIVITY); val rn = used[0]?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val note = "${c.w}x${c.h} ${if (jpeg) "JPEG" else "YUV"}, burst ${c.got}/$n in ${burst} ms, $sharp, ISO ${ri ?: "?"}, 1/${rn?.let { if (it > 0) (1e9 / it).toInt() else 0 } ?: "?"} s, manual=${plan != null || fixed}, dim=$dim, night=$night"
        return Shot(c.engine, c.w, c.h, turn, l.front && mirror, night, dim, mode, note)
    }

    private fun settled() = last?.get(CaptureResult.CONTROL_AE_STATE).let { it == null || it == CaptureResult.CONTROL_AE_STATE_CONVERGED || it == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || it == CaptureResult.CONTROL_AE_STATE_LOCKED }

    // ---- Video ----

    @Suppress("DEPRECATION")
    fun record(fd: FileDescriptor, upright: Int, sound: Boolean, started: (Boolean) -> Unit) = bg.post {
        val d = device; val l = lens; val p = preview
        if (d == null || l == null || p == null || recording) { ui.post { started(false) }; return@post }
        try {
            val m = l.c[CC.SCALER_STREAM_CONFIGURATION_MAP]!!.getOutputSizes(MediaRecorder::class.java)
            val z = m.filter { it.width <= 1920 && abs(it.width * 9 - it.height * 16) < 40 }.maxByOrNull(::area) ?: m.filter { it.width <= 1920 }.maxByOrNull(::area)!!
            val r = MediaRecorder(); recorder = r
            if (sound) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(fd)
            r.setVideoEncodingBitRate(if (z.height >= 1080) 20_000_000 else 10_000_000)
            r.setVideoFrameRate(30); r.setVideoSize(z.width, z.height)
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (sound) { r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC); r.setAudioEncodingBitRate(192_000); r.setAudioSamplingRate(48_000) }
            r.setOrientationHint((l.turn + (if (l.front) -upright else upright) + 360) % 360)
            r.prepare()
            runCatching { session?.close() }; session = null
            open(d, listOf(p, r.surface), CameraDevice.TEMPLATE_RECORD) { ok ->
                val go = ok && runCatching { r.start() }.isSuccess
                recording = go
                if (!go) { runCatching { r.release() }; recorder = null; configure() }
                ui.post { started(go) }
            }
        } catch (e: Exception) { runCatching { recorder?.release() }; recorder = null; configure(); ui.post { started(false) } }
    }

    private fun finishRecorder(): Boolean {
        runCatching { session?.stopRepeating() }
        val ok = runCatching { recorder?.stop() }.isSuccess
        runCatching { recorder?.release() }; recorder = null; recording = false
        return ok
    }

    fun stopRecording(done: (Boolean) -> Unit) = bg.post { val ok = recording && finishRecorder(); configure(); ui.post { done(ok) } }

    private fun tell(m: String) { ui.post { on.trouble(m) } }

    /** Plain-language list of what this phone lets apps do. */
    fun report(): String = buildString {
        append("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}\n")
        for (l in lenses) {
            val level = when (l.c[CC.INFO_SUPPORTED_HARDWARE_LEVEL]) { 0 -> "LIMITED"; 1 -> "FULL"; 2 -> "LEGACY"; 3 -> "LEVEL 3"; else -> "other" }
            fun big(f: Int) = l.sizes(f).maxByOrNull(::area)?.let { "$it" } ?: "none"
            fun yes(b: Boolean) = if (b) "yes" else "no"
            val (f, z) = source(l)
            append("\nCamera ${l.id}: ${if (l.front) "front" else if (l === main) "back, main" else if (l === wide) "back, wide" else "back"}\n")
            append("Control level: $level\nView: ${l.angle.toInt()} degrees\n")
            append("Fast shutter control: ${yes(l.manual)}${if (l.manual) " (ISO ${l.iso}, up to ${l.ns.upper / 1_000_000} ms)" else ""}\n")
            append("Autofocus: ${yes(l.focuses)}\nFlash: ${yes(l.flash)}\nRAW: ${yes(CC.REQUEST_AVAILABLE_CAPABILITIES_RAW in l.caps)}\n")
            append("Lens stabiliser: ${yes(l.has(CC.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, 1))}\n")
            append("Can switch off smoothing: ${yes(l.has(CC.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, 0) || l.has(CC.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, 3))}\n")
            append("Largest JPEG: ${big(ImageFormat.JPEG)}, largest YUV: ${big(ImageFormat.YUV_420_888)}\n")
            append("Aniwa uses: ${if (f == ImageFormat.JPEG) "JPEG" else "YUV"} $z (step ${step(l)})\n")
        }
    }
}
