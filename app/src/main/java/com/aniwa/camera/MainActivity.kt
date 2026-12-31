package com.aniwa.camera

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.media.MediaActionSound
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : Activity(), Cam.Listener, TextureView.SurfaceTextureListener {
    private lateinit var cam: Cam
    private lateinit var dev: Develop
    private val work = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("ui", 0) }
    private val sound by lazy { MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) } }

    private lateinit var root: FrameLayout
    private lateinit var stage: FrameLayout
    private lateinit var view: TextureView
    private lateinit var over: Overlay
    private lateinit var tip: Label
    private lateinit var count: Label
    private lateinit var lensRow: LinearLayout
    private lateinit var tray: FrameLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var shutter: Shutter
    private lateinit var thumb: ImageView
    private lateinit var flash: Icon
    private lateinit var timer: Icon
    private lateinit var evBar: SeekBar

    private var mode = Mode.PHOTO
    private var look = Look.CLEAR
    private var blur = 1f
    private var light = Light.STUDIO
    private var delay = 0
    private var upright = 0
    private var photo: Photo? = null
    private var sheet: View? = null
    private var clearing = false
    private var counting = false
    private var ratio = 3f / 4
    private var textureUp = false
    private var resumed = false
    private var videoFile: ParcelFileDescriptor? = null
    private var videoUri: Uri? = null
    private var videoStart = 0L
    private var proKnob = "ISO"
    private val turner by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(a: Int) {
                if (a < 0) return
                val n = (a + 45) / 90 % 4 * 90
                if (n != upright && minOf(abs(a - n), 360 - abs(a - n)) < 35) { upright = n; spin() }
                var t = (a - n).toFloat(); if (t > 180) t -= 360
                over.tilt = t
            }
        }
    }

    // ---- Screen ----

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        cam = Cam(this, this); dev = Develop(this)
        look = runCatching { Look.valueOf(prefs.getString("look", "CLEAR")!!) }.getOrDefault(Look.CLEAR)
        build()
        pick(Mode.PHOTO)
        incoming(intent)
        if (!allowed(Manifest.permission.CAMERA)) requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    private fun box(w: Int, h: Int, g: Int = Gravity.NO_GRAVITY) = FrameLayout.LayoutParams(w, h, g)
    private fun row(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

    @SuppressLint("ClickableViewAccessibility")
    private fun build() {
        root = FrameLayout(this).apply { setBackgroundColor(Ink.BACK) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col, box(MATCH_PARENT, MATCH_PARENT))

        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(4)) }
        flash = Icon(this, "flash0", "Flash off")
        timer = Icon(this, "timer0", "Timer off")
        val rescue = Icon(this, "rescue", "Rescue an old photo")
        val set = Icon(this, "settings", "Settings")
        flash.setOnClickListener { val n = if (mode == Mode.VIDEO) (if (cam.dials.flash == 2) 0 else 2) else (cam.dials.flash + 1) % 3; setFlash(n) }
        timer.setOnClickListener { delay = when (delay) { 0 -> 3; 3 -> 10; else -> 0 }; timer.kind = "timer$delay"; timer.on = delay > 0; timer.contentDescription = if (delay == 0) "Timer off" else "Timer $delay seconds"; say(if (delay == 0) "Timer off" else "Timer: $delay seconds") }
        rescue.setOnClickListener { if (!locked()) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), 7) }
        set.setOnClickListener { if (!locked()) settings() }
        for ((i, v) in listOf(flash, timer, rescue, set).withIndex()) { if (i == 2) top.addView(View(this), row(0, 1, 1f)); top.addView(v, row(dp(48), dp(48))) }
        col.addView(top, row(MATCH_PARENT, WRAP_CONTENT))

        stage = object : FrameLayout(this) {
            override fun onMeasure(w: Int, h: Int) { // keep the camera's own shape, as large as fits
                val mw = MeasureSpec.getSize(w); val mh = MeasureSpec.getSize(h)
                var x = mw; var y = (mw / ratio).roundToInt(); if (y > mh) { y = mh; x = (mh * ratio).roundToInt() }
                super.onMeasure(MeasureSpec.makeMeasureSpec(x, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(y, MeasureSpec.EXACTLY))
            }
        }
        stage.outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(20).toFloat()) }
        stage.clipToOutline = true
        view = TextureView(this).apply { surfaceTextureListener = this@MainActivity }
        over = Overlay(this).apply { grid = prefs.getBoolean("grid", false) }
        tip = Label(this, "", 14f).apply { background = round(0xCC0A0D0F.toInt(), dp(18).toFloat()); setPadding(dp(14), dp(10), dp(14), dp(10)); gravity = Gravity.CENTER; visibility = View.GONE; setLineSpacing(0f, 1.15f) }
        count = Label(this, "", 96f).apply { gravity = Gravity.CENTER; visibility = View.GONE; setShadowLayer(12f, 0f, 2f, 0x99000000.toInt()) }
        lensRow = LinearLayout(this).apply { background = round(0x990A0D0F.toInt(), 999f); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        evBar = SeekBar(this).apply {
            max = 40; progress = 20; contentDescription = "Brightness"; visibility = View.GONE
            thumbTintList = android.content.res.ColorStateList.valueOf(Ink.TEXT); progressTintList = android.content.res.ColorStateList.valueOf(Ink.WATER)
            setOnSeekBarChangeListener(slide { cam.dials.ev = (it - 20) / 10f; cam.apply(); stayEv() })
        }
        stage.addView(view, box(MATCH_PARENT, MATCH_PARENT)); stage.addView(over, box(MATCH_PARENT, MATCH_PARENT))
        stage.addView(count, box(MATCH_PARENT, MATCH_PARENT))
        stage.addView(tip, box(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(14); leftMargin = dp(20); rightMargin = dp(20) })
        stage.addView(evBar, box(dp(240), dp(48), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(62) })
        stage.addView(lensRow, box(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(14) })
        val holder = FrameLayout(this); holder.addView(stage, box(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        col.addView(holder, row(MATCH_PARENT, 0, 1f))

        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { zoom(cam.dials.zoom * d.scaleFactor); return true }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean { if (cam.busy) return true; over.focus(e.x, e.y); cam.focusAt(e.x / over.width, e.y / over.height); if (mode != Mode.PRO) { evBar.visibility = View.VISIBLE; stayEv() }; return true }
            override fun onFling(a: MotionEvent?, e: MotionEvent, vx: Float, vy: Float): Boolean {
                if (abs(vx) > abs(vy) * 1.5f && abs(vx) > dp(500) && !pinch.isInProgress) { val i = mode.ordinal + if (vx < 0) 1 else -1; Mode.entries.getOrNull(i)?.let { pick(it) }; return true }
                return false
            }
        })
        over.setOnTouchListener { _, e -> pinch.onTouchEvent(e); if (e.pointerCount == 1 && !pinch.isInProgress) taps.onTouchEvent(e); true }

        tray = FrameLayout(this)
        col.addView(tray, row(MATCH_PARENT, dp(56)))
        modeRow = LinearLayout(this).apply { gravity = Gravity.CENTER }
        for (m in Mode.entries) modeRow.addView(Label(this, m.label, 14f).apply {
            tag = m; gravity = Gravity.CENTER; setPadding(dp(13), 0, dp(13), 0); setOnClickListener { pick(m) }; contentDescription = "${m.label} mode"
        }, row(WRAP_CONTENT, dp(48)))
        col.addView(modeRow, row(MATCH_PARENT, dp(48)))

        val bar = FrameLayout(this)
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; background = round(Ink.CARD, dp(14).toFloat()); clipToOutline = true; contentDescription = "Last photo"
            setOnClickListener { photo?.let { review(it) } ?: gallery() }
        }
        shutter = Shutter(this).apply { setOnClickListener { press() } }
        val flip = Icon(this, "flip", "Switch camera").apply { background = touchable(Ink.CARD, 999f) }
        flip.setOnClickListener { if (!locked() && cam.selfie != null && cam.main != null) cam.use(if (cam.lens?.front == true) cam.main!! else cam.selfie!!, mode) }
        bar.addView(thumb, box(dp(54), dp(54), Gravity.CENTER_VERTICAL or Gravity.START).apply { leftMargin = dp(30) })
        bar.addView(shutter, box(dp(82), dp(82), Gravity.CENTER))
        bar.addView(flip, box(dp(54), dp(54), Gravity.CENTER_VERTICAL or Gravity.END).apply { rightMargin = dp(30) })
        col.addView(bar, row(MATCH_PARENT, dp(112)))
        setContentView(root)
    }

    private fun slide(f: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar?, v: Int, user: Boolean) { if (user) f(v) }
        override fun onStartTrackingTouch(s: SeekBar?) {}
        override fun onStopTrackingTouch(s: SeekBar?) {}
    }

    private val hideEv = Runnable { evBar.visibility = View.GONE }
    private fun stayEv() { ui.removeCallbacks(hideEv); ui.postDelayed(hideEv, 3500) }
    private val hideTip = Runnable { tip.visibility = View.GONE }
    private fun say(t: String, ms: Long = 2600, aloud: Boolean = true) { tip.text = t; tip.visibility = View.VISIBLE; if (aloud) tip.announceForAccessibility(t); ui.removeCallbacks(hideTip); if (ms > 0) ui.postDelayed(hideTip, ms) }
    private fun locked() = cam.busy || clearing || cam.recording || counting
    private fun spin() { val a = (when (upright) { 90 -> -90; 270 -> 90; else -> upright }).toFloat(); for (v in listOf(flash, timer, thumb)) v.animate().rotation(a).setDuration(200).start() }

    private fun setFlash(n: Int) {
        cam.dials.flash = n; flash.kind = "flash$n"; flash.on = n > 0
        val t = when (n) { 0 -> "Flash off"; 1 -> "Flash automatic"; else -> if (mode == Mode.VIDEO) "Light on" else "Flash on" }
        flash.contentDescription = t; if (mode == Mode.VIDEO) cam.apply()
    }

    private fun pick(m: Mode) {
        if (locked()) return
        mode = m
        for (i in 0 until modeRow.childCount) (modeRow.getChildAt(i) as Label).apply { val on = tag == m; setTextColor(if (on) Ink.WATER else Ink.DIM); isSelected = on }
        shutter.state = if (m == Mode.VIDEO) Shutter.State.VIDEO else Shutter.State.READY
        shutter.contentDescription = if (m == Mode.VIDEO) "Record video" else "Take photo"
        if (m == Mode.VIDEO && cam.dials.flash == 1) setFlash(0)
        evBar.progress = 20; cam.dials.ev = 0f; evBar.visibility = View.GONE
        fillTray()
        cam.lens?.let { cam.use(it, m) }
        if (m == Mode.VIDEO && !allowed(Manifest.permission.RECORD_AUDIO)) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
        when (m) {
            Mode.NIGHT -> say("Night: hold still until the ring fills")
            Mode.PORTRAIT -> say("Portrait: about 1 to 2 metres from the person works best")
            else -> { tip.visibility = View.GONE }
        }
    }

    private fun chip(t: String, on: Boolean, f: () -> Unit) = Label(this, t, 13f, if (on) Ink.BACK else Ink.TEXT).apply {
        gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0); background = touchable(if (on) Ink.WATER else Ink.CARD, dp(18).toFloat()); isSelected = on; setOnClickListener { f() }
    }

    private fun faceLight() = if (prefs.getBoolean("facelight", true)) Light.NATURAL else Light.NONE

    private fun fillTray() {
        val old = tray.findViewWithTag<View>("lights")?.scrollX ?: 0
        tray.removeAllViews()
        tray.layoutParams = tray.layoutParams.apply { height = dp(if (mode == Mode.PORTRAIT) 100 else 56) }
        if (mode == Mode.VIDEO) return
        val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0) }
        fun add(v: View, w: Int = WRAP_CONTENT, weight: Float = 0f) = line.addView(v, LinearLayout.LayoutParams(w, dp(36), weight).apply { rightMargin = dp(8) })
        if (mode == Mode.PRO) {
            val l = cam.lens ?: return; val d = cam.dials
            val names = buildList { if (l.manual) { add("ISO"); add("Shutter") }; if (l.nearest > 0) add("Focus"); add("Colour"); add("Light") }
            if (proKnob !in names) proKnob = names.first()
            val value = when (proKnob) {
                "ISO" -> if (d.iso > 0) "${d.iso}" else "Auto"
                "Shutter" -> if (d.ns > 0) speed(d.ns) else "Auto"
                "Focus" -> if (d.focus >= 0) "${(d.focus * 100).toInt()}" else "Auto"
                "Colour" -> awbNames[d.awb] ?: "Auto"
                else -> "%+.1f".format(d.ev)
            }
            val v = Label(this, value, 13f, Ink.WATER).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.END; contentDescription = "$proKnob $value" }
            add(chip("$proKnob  \u25BE", false) { proKnob = names[(names.indexOf(proKnob) + 1) % names.size]; fillTray() }.apply { contentDescription = "Change control, now $proKnob" })
            val wb = listOf(1) + l.awb.filter { it != 1 && it in awbNames }
            val bar = SeekBar(this).apply {
                contentDescription = "$proKnob control"; progressTintList = android.content.res.ColorStateList.valueOf(Ink.WATER); thumbTintList = android.content.res.ColorStateList.valueOf(Ink.TEXT)
                max = if (proKnob == "Colour") wb.size - 1 else if (proKnob == "Light") 40 else 100
                progress = when (proKnob) {
                    "ISO" -> if (d.iso > 0) back(d.iso.toDouble(), l.iso.lower.toDouble(), l.iso.upper.toDouble()) else 0
                    "Shutter" -> if (d.ns > 0) back(d.ns.toDouble(), l.ns.lower.toDouble(), longest(l)) else 0
                    "Focus" -> if (d.focus >= 0) 1 + (d.focus * 99).toInt() else 0
                    "Colour" -> wb.indexOf(d.awb).coerceAtLeast(0)
                    else -> ((d.ev * 10) + 20).toInt()
                }
                setOnSeekBarChangeListener(slide { p ->
                    when (proKnob) { // all the way left means automatic
                        "ISO" -> d.iso = if (p == 0) 0 else forth(p, l.iso.lower.toDouble(), l.iso.upper.toDouble()).toInt()
                        "Shutter" -> d.ns = if (p == 0) 0 else forth(p, l.ns.lower.toDouble(), longest(l)).toLong()
                        "Focus" -> d.focus = if (p == 0) -1f else (p - 1) / 99f
                        "Colour" -> d.awb = wb[p]
                        else -> d.ev = (p - 20) / 10f
                    }
                    v.text = when (proKnob) { "ISO" -> if (d.iso > 0) "${d.iso}" else "Auto"; "Shutter" -> if (d.ns > 0) speed(d.ns) else "Auto"; "Focus" -> if (d.focus >= 0) "${(d.focus * 100).toInt()}" else "Auto"; "Colour" -> awbNames[d.awb] ?: "Auto"; else -> "%+.1f".format(d.ev) }
                    cam.apply()
                })
            }
            add(bar, 0, 1f); line.addView(v, row(dp(74), dp(36)))
            tray.addView(line, box(MATCH_PARENT, MATCH_PARENT)); return
        }
        if (mode == Mode.PORTRAIT) {
            add(Label(this, "Blur", 13f, Ink.DIM).apply { gravity = Gravity.CENTER })
            add(SeekBar(this).apply { max = 100; progress = ((blur - .3f) / 1.5f * 100).toInt(); contentDescription = "Background blur"; progressTintList = android.content.res.ColorStateList.valueOf(Ink.WATER); thumbTintList = android.content.res.ColorStateList.valueOf(Ink.TEXT); setOnSeekBarChangeListener(slide { blur = .3f + it / 100f * 1.5f }) }, 0, 1f)
            val lights = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(6), 0) }
            for (k in listOf(Light.STUDIO, Light.NATURAL, Light.SIDE, Light.STAGE, Light.GOLDEN, Light.NONE))
                lights.addView(chip(k.label, k == light) { light = k; fillTray() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(36)).apply { rightMargin = dp(8) })
            val roll = HorizontalScrollView(this).apply { tag = "lights"; isHorizontalScrollBarEnabled = false; addView(lights, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT)); post { scrollX = old } }
            tray.addView(roll, box(MATCH_PARENT, dp(52), Gravity.TOP)); tray.addView(line, box(MATCH_PARENT, dp(46), Gravity.BOTTOM)); return
        }
        for (k in Look.entries) add(chip(k.label, k == look) { look = k; prefs.edit().putString("look", k.name).apply(); fillTray() })
        tray.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(line, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT)) }, box(MATCH_PARENT, MATCH_PARENT))
    }

    private val awbNames = mapOf(1 to "Auto", 2 to "Bulb", 3 to "Tube light", 5 to "Daylight", 6 to "Cloudy", 8 to "Shade")
    private fun longest(l: Lens) = minOf(l.ns.upper, 1_000_000_000L).toDouble()
    private fun forth(p: Int, lo: Double, hi: Double) = lo * (hi / lo).pow((p - 1) / 99.0)
    private fun back(v: Double, lo: Double, hi: Double) = (1 + 99 * ln(v / lo) / ln(hi / lo)).roundToInt().coerceIn(1, 100)
    private fun speed(ns: Long) = if (ns >= 300_000_000) "%.1f s".format(ns / 1e9) else "1/${(1e9 / ns).roundToInt()}"

    private fun fillLens() {
        lensRow.removeAllViews(); val l = cam.lens ?: return
        val z = cam.dials.zoom
        fun b(t: String, on: Boolean, name: String, f: () -> Unit) = lensRow.addView(Label(this, t, 13f, if (on) Ink.BACK else Ink.TEXT).apply {
            gravity = Gravity.CENTER; background = touchable(if (on) Ink.WATER else 0, 999f); contentDescription = name; setOnClickListener { f() }
        }, row(dp(44), dp(36)))
        val w = cam.wide
        if (!l.front && w != null) b(".6", l.id == w.id, "Wide lens") { if (!locked()) cam.use(w, mode) }
        val isWide = w != null && l.id == w.id
        val shown = if (z < 1.95f) "%.1f".format(z).removeSuffix(".0") else "1"
        b(shown, !isWide && z < 1.95f, "Zoom 1") { if (!locked()) { if (isWide) cam.use(cam.main!!, mode); zoom(1f) } }
        if (l.maxZoom >= 2) b(if (!isWide && z >= 1.95f) "%.1f".format(z).removeSuffix(".0") else "2", !isWide && z >= 1.95f, "Zoom 2") { if (!locked()) { if (isWide) cam.use(cam.main!!, mode); zoom(2f) } }
    }

    private fun zoom(z: Float) { val l = cam.lens ?: return; if (cam.busy) return; cam.dials.zoom = z.coerceIn(1f, l.maxZoom); cam.apply(); fillLens() }

    // ---- Shooting ----

    private fun press() {
        if (mode == Mode.VIDEO) { if (cam.recording) endVideo() else beginVideo(); return }
        if (locked()) { if (clearing) say("Still making your last photo clear"); return }
        if (cam.last == null) { say("The camera is still opening"); return }
        if (delay == 0) { fire(); return }
        counting = true; count.visibility = View.VISIBLE; var n = delay
        ui.post(object : Runnable {
            override fun run() {
                if (!resumed) { counting = false; count.visibility = View.GONE; return }
                if (n == 0) { counting = false; count.visibility = View.GONE; fire() } else { count.text = "$n"; n--; ui.postDelayed(this, 1000) }
            }
        })
    }

    private fun fire() {
        shutter.filled = 0f; shutter.state = Shutter.State.TAKING
        say(if (mode == Mode.NIGHT) "Hold still" else "Focusing, hold still", 0)
        cam.shoot(upright, prefs.getBoolean("mirror", true))
    }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        if ((k == KeyEvent.KEYCODE_VOLUME_DOWN || k == KeyEvent.KEYCODE_VOLUME_UP) && sheet == null) { if (e.repeatCount == 0) press(); return true }
        return super.onKeyDown(k, e)
    }

    override fun frame(done: Int, total: Int) {
        if (done == 0) { idle(); return }
        if (done < 0) { shutter.state = Shutter.State.CLEARING; clearing = true; say("You can move now. Making it clear", 0); return }
        if (done == 1) { if (prefs.getBoolean("sound", true)) sound.play(MediaActionSound.SHUTTER_CLICK); shutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }
        shutter.filled = done.toFloat() / total
    }

    private fun idle() { clearing = false; shutter.state = if (mode == Mode.VIDEO) Shutter.State.VIDEO else Shutter.State.READY; if (tip.text.startsWith("Focus") || tip.text.startsWith("Hold") || tip.text.startsWith("You can") || tip.text.startsWith("Rescuing")) tip.visibility = View.GONE }

    override fun shot(s: Shot) {
        clearing = true; val lk = look.takeIf { s.mode == Mode.PHOTO || s.mode == Mode.NIGHT } ?: Look.CLEAR; val bl = blur; val li = if (s.mode == Mode.PORTRAIT) light else if (s.mode == Mode.PRO) Light.NONE else faceLight()
        work.execute {
            val r = runCatching { dev.shot(s, lk, bl, li) }
            ui.post { finished(r, false) }
        }
    }

    private fun finished(r: Result<Photo>, open: Boolean) {
        idle()
        r.onSuccess {
            photo = it; thumb.setImageBitmap(it.after); thumb.scaleX = .6f; thumb.scaleY = .6f; thumb.animate().scaleX(1f).scaleY(1f).setDuration(260).start()
            if (it.message != null) say(it.message, 4000)
            if (open && !isDestroyed) review(it) else if (!prefs.getBoolean("taught", false)) { prefs.edit().putBoolean("taught", true).apply(); say("Tap the small picture to see before and after", 5000) }
        }.onFailure { e -> say(if (e is OutOfMemoryError) "Your phone ran out of memory. Close other apps and try again." else "The photo could not be finished: ${e.message}", 6000) }
    }

    private fun beginVideo() {
        if (locked()) return
        val v = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "ANIWA_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4"); put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Aniwa"); put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val u = runCatching { contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) }.getOrNull()
        val f = u?.let { runCatching { contentResolver.openFileDescriptor(it, "rw") }.getOrNull() } ?: return say("The phone would not save a video. Is storage full?")
        videoUri = u; videoFile = f
        cam.record(f.fileDescriptor, upright, allowed(Manifest.permission.RECORD_AUDIO)) { ok ->
            if (!ok) { dropVideo(); say("Video could not start on this phone") }
            else { shutter.state = Shutter.State.RECORDING; shutter.contentDescription = "Stop recording"; videoStart = SystemClock.elapsedRealtime(); tick() }
        }
    }
    private fun tick() { if (!cam.recording) return; val s = (SystemClock.elapsedRealtime() - videoStart) / 1000; say("%d:%02d".format(s / 60, s % 60), 0, false); ui.postDelayed({ tick() }, 500) }
    private fun dropVideo() { runCatching { videoFile?.close() }; videoUri?.let { runCatching { contentResolver.delete(it, null, null) } }; videoFile = null; videoUri = null }
    private fun keepVideo(ok: Boolean) {
        tip.visibility = View.GONE; shutter.state = Shutter.State.VIDEO; shutter.contentDescription = "Record video"
        if (!ok) { dropVideo(); return say("That video was too short to save") }
        runCatching { videoFile?.close() }; videoFile = null
        videoUri?.let { contentResolver.update(it, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null) }; videoUri = null
        say("Video saved")
    }
    private fun endVideo() { if (SystemClock.elapsedRealtime() - videoStart < 900) return; cam.stopRecording { keepVideo(it) } }

    // ---- From the camera ----

    override fun previewShape(w: Int, h: Int) { ratio = w.toFloat() / h; stage.requestLayout() }
    override fun ready(lens: Lens) {
        flash.visibility = if (lens.flash) View.VISIBLE else View.INVISIBLE
        fillLens(); if (mode == Mode.PRO) fillTray()
    }
    override fun trouble(message: String) { say(message, 7000) }

    /** Looks at a tiny copy of the preview twice a second, to spot burnt-out skies. */
    private val glare = object : Runnable {
        private var tiny: Bitmap? = null; private val px = IntArray(48 * 64)
        override fun run() {
            if (!resumed) return
            if (textureUp && !cam.busy && sheet == null && mode != Mode.VIDEO) runCatching {
                val b = tiny ?: Bitmap.createBitmap(48, 64, Bitmap.Config.ARGB_8888).also { tiny = it }
                view.getBitmap(b); b.getPixels(px, 0, 48, 0, 0, 48, 64)
                cam.dials.glare = px.count { Color.green(it) > 248 && Color.red(it) > 240 } / px.size.toFloat()
            }
            ui.postDelayed(this, 500)
        }
    }

    // ---- Looking at a photo ----

    private fun open(v: View) { shut(); sheet = v; root.addView(v, box(MATCH_PARENT, MATCH_PARENT)); v.alpha = 0f; v.animate().alpha(1f).setDuration(160).start() }
    private fun shut() { sheet?.let { root.removeView(it) }; sheet = null }

    private fun button(t: String, main: Boolean = false, f: () -> Unit) = Label(this, t, 14f, if (main) Ink.BACK else Ink.TEXT).apply {
        gravity = Gravity.CENTER; background = touchable(if (main) Ink.WATER else Ink.CARD, dp(16).toFloat()); setPadding(dp(10), 0, dp(10), 0); setOnClickListener { f() }
    }

    private fun review(p: Photo) {
        val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ink.BACK); isClickable = true }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(4), dp(16), dp(4)) }
        top.addView(Icon(this, "back", "Back to camera").apply { setOnClickListener { shut() } }, row(dp(48), dp(48)))
        top.addView(Label(this, "Drag to compare, pinch to zoom", 15f, Ink.DIM), row(0, WRAP_CONTENT, 1f))
        top.addView(Label(this, "${p.w} x ${p.h}", 13f, Ink.WATER).apply { contentDescription = "Photo size ${p.w} by ${p.h}" })
        c.addView(top)
        val k = Compare(this, p.before, p.after, p.w, { p.beforeFile.takeIf { it.exists() }?.inputStream() }, { contentResolver.openInputStream(p.uri) }); c.addView(k, row(MATCH_PARENT, 0, 1f))
        ValueAnimator.ofFloat(0f, .5f).apply { duration = 700; startDelay = 250; addUpdateListener { k.split = it.animatedValue as Float }; start() }
        val a = LinearLayout(this).apply { setPadding(dp(12), dp(12), dp(12), dp(20)) }
        fun add(v: View) = a.addView(v, LinearLayout.LayoutParams(0, dp(50), 1f).apply { leftMargin = dp(4); rightMargin = dp(4) })
        add(button("Delete") {
            AlertDialog.Builder(this).setMessage("Delete this photo from your phone? This can't be undone.").setNegativeButton("Keep", null).setPositiveButton("Delete") { _, _ ->
                runCatching { contentResolver.delete(p.uri, null, null) }; if (photo === p) { photo = null; thumb.setImageDrawable(null) }; shut(); say("Photo deleted")
            }.show()
        })
        add(button("Before + after") { Toast.makeText(this, "Making a 4K before and after", Toast.LENGTH_SHORT).show(); work.execute { val u = runCatching { dev.pair(p) }.getOrNull(); ui.post { if (u != null) share(u) else say("Could not make that picture. Close other apps and try again.") } } })
        add(button("Share", true) { share(p.uri) })
        c.addView(a); open(c)
    }

    /** Chat apps shrink photos. Sending one as a file keeps every pixel. */
    private fun share(u: Uri) = AlertDialog.Builder(this).setTitle("How should it go?")
        .setItems(arrayOf("Full 4K quality, sent as a file", "Normal photo, smaller")) { _, i -> send(u, if (i == 0) "application/octet-stream" else "image/jpeg") }.show()
    private fun send(u: Uri, type: String) = startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri(null, u) }, "Share photo"))
    private fun gallery() { runCatching { startActivity(Intent(Intent.ACTION_VIEW).setType("image/*").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { say("Take a photo first") } }

    private fun rescue(u: Uri) {
        if (locked()) return
        clearing = true; shutter.state = Shutter.State.CLEARING; say("Rescuing your photo", 0); val lk = look; val bl = if (mode == Mode.PORTRAIT) blur else 0f; val li = if (mode == Mode.PORTRAIT) light else faceLight()
        work.execute { val r = runCatching { dev.rescue(u, lk, bl, li) }; ui.post { finished(r, true) } }
    }

    private fun incoming(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        @Suppress("DEPRECATION") val u = i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: return
        i.action = Intent.ACTION_MAIN; ui.post { rescue(u) }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); incoming(i) }
    @Deprecated("Deprecated in Java") override fun onActivityResult(q: Int, r: Int, d: Intent?) { super.onActivityResult(q, r, d); if (q == 7 && r == RESULT_OK) d?.data?.let { rescue(it) } }

    // ---- Settings ----

    private fun page(title: String): Pair<View, LinearLayout> {
        val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ink.BACK); isClickable = true }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(4), dp(16), dp(4)) }
        top.addView(Icon(this, "back", "Back to camera").apply { setOnClickListener { shut() } }, row(dp(48), dp(48))); top.addView(Label(this, title, 20f))
        c.addView(top)
        val b = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(28)) }
        c.addView(ScrollView(this).apply { addView(b) }, row(MATCH_PARENT, 0, 1f)); return c to b
    }

    private fun settings() {
        val (v, b) = page("Settings")
        fun toggle(t: String, sub: String, key: String, def: Boolean, f: (Boolean) -> Unit = {}) {
            val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(68) }
            val x = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            x.addView(Label(this, t, 16f)); x.addView(Label(this, sub, 13f, Ink.DIM).apply { typeface = android.graphics.Typeface.DEFAULT; setPadding(0, dp(5), dp(12), 0) })
            val s = Switch(this).apply { isChecked = prefs.getBoolean(key, def); contentDescription = t; setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(key, on).apply(); f(on) } }
            r.addView(x, row(0, WRAP_CONTENT, 1f)); r.addView(s); r.setOnClickListener { s.toggle() }; b.addView(r)
        }
        toggle("Crystal clear", "Undo the softness of the lens. Turn off for a softer look", "crystal", true)
        toggle("Light on faces", "Adds a gentle natural light when there is a face in the photo", "facelight", true)
        toggle("Grid and level", "Lines that help you keep the photo straight", "grid", false) { over.grid = it }
        toggle("Shutter sound", "A click when the burst starts", "sound", true)
        toggle("Mirror selfies", "Save selfies the way you see them on screen", "mirror", true)
        b.addView(button("Camera checker") { checker() }, row(MATCH_PARENT, dp(52)).apply { topMargin = dp(20) })
        b.addView(Label(this, "Photos blurry? Wipe the lens with a soft cloth, tap what you want sharp, and hold still until the ring fills. Aniwa can hide small shakes, but it can't bring back detail the lens never caught.\n\nYour photos stay on this phone. Aniwa has no internet access.\n\nAniwa ${packageManager.getPackageInfo(packageName, 0).versionName}", 13f, Ink.DIM).apply { typeface = android.graphics.Typeface.DEFAULT; setLineSpacing(0f, 1.3f); setPadding(0, dp(24), 0, 0) })
        open(v)
    }

    private fun checker() {
        val (v, b) = page("Camera checker")
        val crash = App.crashFile(this).takeIf { it.exists() }?.readText()
        val t = cam.report() + "\nLast photo:\n" + dev.lastNote + (crash?.let { "\n\nLast crash:\n$it" } ?: "")
        b.addView(button("Send this report", true) { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t), "Send report")) }, row(MATCH_PARENT, dp(52)))
        b.addView(Label(this, t, 13f, Ink.DIM).apply { typeface = android.graphics.Typeface.DEFAULT; setLineSpacing(0f, 1.3f); setPadding(0, dp(18), 0, 0); setTextIsSelectable(true) })
        open(v)
    }

    // ---- Life of the app ----

    private fun allowed(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    override fun onRequestPermissionsResult(q: Int, p: Array<out String>, r: IntArray) {
        if (q == 1) { if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) go() else needCamera() }
        if (q == 2 && r.firstOrNull() != PackageManager.PERMISSION_GRANTED) say("Videos will have no sound until you allow the microphone", 4000)
    }
    private fun needCamera() {
        AlertDialog.Builder(this).setMessage("Aniwa needs the camera to take photos. You can allow it in the phone's settings.").setNegativeButton("Not now", null)
            .setPositiveButton("Open settings") { _, _ -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }.show()
    }
    private fun go() { if (resumed && textureUp && allowed(Manifest.permission.CAMERA)) view.surfaceTexture?.let { cam.start(it) } }
    override fun onResume() { super.onResume(); resumed = true; go(); if (turner.canDetectOrientation()) turner.enable(); ui.post(glare) }
    override fun onPause() {
        resumed = false; turner.disable(); val was = cam.recording
        if (was) cam.stopRecording { keepVideo(it) }
        cam.stop(); super.onPause()
    }
    override fun onDestroy() { work.shutdown(); super.onDestroy() }
    @Deprecated("Deprecated in Java") override fun onBackPressed() { if (sheet != null) shut() else super.onBackPressed() }
    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) { textureUp = true; go() }
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean { textureUp = false; cam.stop(); return true }
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
}
