package com.aniwa.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.TextView
import java.io.InputStream
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object Ink {
    const val BACK = 0xFF0A0D0F.toInt()
    const val CARD = 0xFF161B1E.toInt()
    const val TEXT = 0xFFF4FBFC.toInt()
    const val DIM = 0xFF9AA8AD.toInt()
    const val WATER = 0xFF8FE3EA.toInt()
    const val WARN = 0xFFFFB59E.toInt()
    const val REC = 0xFFFF5A4F.toInt()
    val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun Context.dp(v: Number) = (v.toFloat() * resources.displayMetrics.density + .5f).toInt()
fun round(color: Int, r: Float) = GradientDrawable().apply { setColor(color); cornerRadius = r }
fun touchable(color: Int, r: Float) = RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), round(color, r), round(-1, r))

@SuppressLint("ViewConstructor")
class Label(c: Context, t: String, size: Float = 14f, color: Int = Ink.TEXT) : TextView(c) {
    init { text = t; textSize = size; setTextColor(color); typeface = Ink.medium; includeFontPadding = false }
}

/** Small line icons, drawn rather than shipped as pictures. */
@SuppressLint("ViewConstructor")
class Icon(c: Context, kind: String, label: String) : View(c) {
    var kind = kind; set(v) { field = v; invalidate() }
    var on = false; set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    init { contentDescription = label; isClickable = true; isFocusable = true; background = touchable(0, 999f) }
    override fun onDraw(k: Canvas) {
        val s = resources.displayMetrics.density
        k.translate(width / 2f, height / 2f); k.scale(s, s)
        p.strokeWidth = 1.8f; p.color = if (on) Ink.WATER else Ink.TEXT; p.style = Paint.Style.STROKE
        fun path(vararg v: Float, close: Boolean = false) = k.drawPath(Path().apply { moveTo(v[0], v[1]); for (i in 2 until v.size step 2) lineTo(v[i], v[i + 1]); if (close) close() }, p)
        fun text(t: String, x: Float, y: Float, z: Float) { p.style = Paint.Style.FILL; p.typeface = Ink.medium; p.textSize = z; p.textAlign = Paint.Align.CENTER; k.drawText(t, x, y, p); p.style = Paint.Style.STROKE }
        when (kind) {
            "flash0", "flash1", "flash2" -> {
                path(1.5f, -9f, -5.5f, 1.5f, -.5f, 1.5f, -1.5f, 9f, 5.5f, -1.5f, .5f, -1.5f, close = true)
                if (kind == "flash0") path(-8f, -8f, 8f, 8f)
                if (kind == "flash1") text("A", 9f, 9f, 9f)
            }
            "timer0", "timer3", "timer10" -> { k.drawCircle(0f, 1f, 8f, p); path(-2.5f, -10f, 2.5f, -10f); if (kind == "timer0") path(0f, 1f, 0f, -3.5f) else text(kind.drop(5), 0f, 4.2f, 9f) }
            "rescue" -> { // a wand with a clear drop
                path(-8f, 8f, 2.5f, -2.5f); path(5.5f, -9f, 5.5f, -5f); path(3.5f, -7f, 7.5f, -7f); path(8f, 1f, 8f, 4f); path(6.5f, 2.5f, 9.5f, 2.5f); path(-4f, -8f, -4f, -5f); path(-5.5f, -6.5f, -2.5f, -6.5f)
            }
            "settings" -> for ((y, x) in listOf(-6f to 3f, 0f to -4f, 6f to 1f)) { path(-9f, y, 9f, y); p.style = Paint.Style.FILL; val c = p.color; p.color = Ink.BACK; k.drawCircle(x, y, 3.4f, p); p.color = c; p.style = Paint.Style.STROKE; k.drawCircle(x, y, 2.6f, p) }
            "flip" -> { val r = RectF(-8f, -8f, 8f, 8f); k.drawArc(r, 200f, 130f, false, p); k.drawArc(r, 20f, 130f, false, p); path(7.6f, -8f, 7f, -3.6f, 2.8f, -4.6f); path(-7.6f, 8f, -7f, 3.6f, -2.8f, 4.6f) }
            "back" -> path(3f, -7f, -4f, 0f, 3f, 7f)
        }
    }
}

/** The shutter: eight strokes, one for each frame, that fill as the burst comes in. */
class Shutter(c: Context) : View(c) {
    enum class State { READY, TAKING, CLEARING, VIDEO, RECORDING }
    var state = State.READY; set(v) { field = v; spin = 0f; invalidate() }
    var filled = 0f; set(v) { field = v; invalidate() }
    private var spin = 0f
    private var press = 1f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    init { isClickable = true; isFocusable = true; contentDescription = "Take photo" }
    override fun drawableStateChanged() { super.drawableStateChanged(); press = if (isPressed) .92f else 1f; invalidate() }
    override fun onDraw(k: Canvas) {
        val r = min(width, height) / 2f; k.translate(width / 2f, height / 2f)
        val ring = r * .9f; val o = RectF(-ring, -ring, ring, ring)
        p.style = Paint.Style.STROKE; p.strokeWidth = r * .09f; p.strokeCap = Paint.Cap.ROUND
        for (i in 0 until 8) {
            val lit = when (state) {
                State.TAKING -> if (i < filled * 8 - .01f) 1f else .22f
                State.CLEARING -> { val d = ((spin / 45f - i) % 8 + 8) % 8; max(.22f, 1 - d / 5f) }
                else -> 1f
            }
            p.color = if (state == State.TAKING || state == State.CLEARING) Ink.WATER else Ink.TEXT
            p.alpha = (lit * 255).toInt()
            k.drawArc(o, i * 45f - 90 + 7, 31f, false, p)
        }
        p.style = Paint.Style.FILL; p.color = if (state == State.VIDEO || state == State.RECORDING) Ink.REC else Ink.TEXT
        p.alpha = if (state == State.TAKING || state == State.CLEARING) 90 else 255
        if (state == State.RECORDING) { val q = r * .32f; k.drawRoundRect(-q, -q, q, q, q * .3f, q * .3f, p) } else k.drawCircle(0f, 0f, r * .72f * press, p)
        if (state == State.CLEARING) { spin += 5f; postInvalidateOnAnimation() }
    }
}

/** Sits over the preview: grid, level line and focus ring. */
class Overlay(c: Context) : View(c) {
    var grid = false; set(v) { field = v; invalidate() }
    var tilt = 0f; set(v) { val b = abs(v) < 12 || abs(field) < 12; field = v; if (b && grid) invalidate() }
    private var fx = -1f; private var fy = -1f; private var born = 0L
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    fun focus(x: Float, y: Float) { fx = x; fy = y; born = System.currentTimeMillis(); invalidate() }
    override fun onDraw(k: Canvas) {
        val d = resources.displayMetrics.density; val w = width.toFloat(); val h = height.toFloat()
        p.style = Paint.Style.STROKE
        if (grid) {
            p.strokeWidth = d * .7f; p.color = 0x55FFFFFF
            for (i in 1..2) { k.drawLine(w * i / 3, 0f, w * i / 3, h, p); k.drawLine(0f, h * i / 3, w, h * i / 3, p) }
            if (abs(tilt) < 12) {
                val flat = abs(tilt) < 1; p.strokeWidth = d * 2; p.color = if (flat) Ink.WATER else Ink.TEXT
                k.save(); k.rotate(-tilt, w / 2, h / 2); k.drawLine(w / 2 - 40 * d, h / 2, w / 2 + 40 * d, h / 2, p); k.restore()
            }
        }
        val age = System.currentTimeMillis() - born
        if (fx >= 0 && age < 1600) {
            val t = min(1f, age / 220f); val r = d * (46 - 14 * t); p.strokeWidth = d * 1.8f; p.color = Ink.WATER
            p.alpha = if (age > 1200) (255 * (1600 - age) / 400).toInt() else 255
            for (i in 0 until 4) k.drawArc(fx - r, fy - r, fx + r, fy + r, i * 90f + 20, 50f, false, p)
            postInvalidateOnAnimation()
        }
    }
}

/** Before and after on one screen. Drag the line; pinch to zoom in and check the detail. */
@SuppressLint("ViewConstructor")
class Compare(c: Context, private val before: Bitmap, private val after: Bitmap, private val fullW: Int, openBefore: () -> InputStream?, openAfter: () -> InputStream?) : View(c) {
    // Zoomed in, the part you look at is read again from the full-size photos.
    private val reader = Executors.newSingleThreadExecutor()
    private var full: List<BitmapRegionDecoder?> = listOf(null, null)
    private class Tile(val at: RectF, val pics: List<Bitmap?>)
    private var tile: Tile? = null
    private var ticket = 0
    private val sharpen = Runnable { loadTile() }
    init {
        reader.execute {
            @Suppress("DEPRECATION")
            val f = listOf(openBefore, openAfter).map { o -> runCatching { o()?.use { BitmapRegionDecoder.newInstance(it, false) } }.getOrNull() }
            post { full = f; loadTile() }
        }
    }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); removeCallbacks(sharpen); val f = full; reader.execute { f.forEach { it?.recycle() } }; reader.shutdown() }
    private fun loadTile() {
        if (width == 0 || !isAttachedToWindow) return
        val a = area(); if (a.width() <= after.width * 1.05f) { tile = null; invalidate(); return }
        // the visible part, as a share of the whole picture
        val v = RectF(((-a.left) / a.width()).coerceIn(0f, 1f), ((-a.top) / a.height()).coerceIn(0f, 1f), ((width - a.left) / a.width()).coerceIn(0f, 1f), ((height - a.top) / a.height()).coerceIn(0f, 1f))
        val t = ++ticket; val f = full; val shown = a.width()
        reader.execute {
            val pics = f.map { d ->
                if (d == null) null else runCatching {
                    val r = Rect((v.left * d.width).toInt(), (v.top * d.height).toInt(), (v.right * d.width).toInt(), (v.bottom * d.height).toInt())
                    var s = 1; while (d.width / (s * 2) >= shown) s *= 2
                    d.decodeRegion(r, BitmapFactory.Options().apply { inSampleSize = s })
                }.getOrNull()
            }
            post { if (t == ticket) { tile = Tile(v, pics); invalidate() } }
        }
    }
    private fun soon() { removeCallbacks(sharpen); postDelayed(sharpen, 90) }
    private fun paint(k: Canvas, a: RectF, base: Bitmap, i: Int) {
        k.drawBitmap(base, null, a, p)
        val t = tile ?: return; val b = t.pics[i] ?: return
        k.drawBitmap(b, null, RectF(a.left + t.at.left * a.width(), a.top + t.at.top * a.height(), a.left + t.at.right * a.width(), a.top + t.at.bottom * a.height()), p)
    }
    private val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    var split = 0f; set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    private var zoom = 1f; private var ox = 0f; private var oy = 0f
    private val pinch = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val z = (zoom * d.scaleFactor).coerceIn(1f, deepest()); val k = z / zoom
            ox = d.focusX - (d.focusX - ox - width / 2f) * k - width / 2f; oy = d.focusY - (d.focusY - oy - height / 2f) * k - height / 2f
            zoom = z; limit(); return true
        }
    })
    private val taps = GestureDetector(c, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean { if (zoom > 1.1f) { zoom = 1f; ox = 0f; oy = 0f } else { zoom = 3f; ox = (width / 2f - e.x) * 2; oy = (height / 2f - e.y) * 2 }; limit(); return true }
    })
    private var lx = 0f; private var ly = 0f; private var fingers = 0; private var dragLine = false
    init { contentDescription = "Before and after" }
    /** As far as three screen dots for each dot in the photo. */
    private fun deepest() = max(4f, 3f * fullW / (after.width * fit()))
    private fun fit() = min(width / after.width.toFloat(), height / after.height.toFloat())
    private fun limit() {
        val w = after.width * fit() * zoom; val h = after.height * fit() * zoom
        val mx = max(0f, (w - width) / 2); val my = max(0f, (h - height) / 2); ox = ox.coerceIn(-mx, mx); oy = oy.coerceIn(-my, my); invalidate(); soon()
    }
    private fun area(): RectF { val w = after.width * fit() * zoom; val h = after.height * fit() * zoom; val x = width / 2f + ox - w / 2; val y = height / 2f + oy - h / 2; return RectF(x, y, x + w, y + h) }
    private fun line(): Float { val a = area(); return max(0f, a.left) + split * (min(width.toFloat(), a.right) - max(0f, a.left)) }
    override fun onDraw(k: Canvas) {
        if (width == 0) return
        val d = resources.displayMetrics.density; val a = area(); val x = line()
        paint(k, a, after, 1)
        k.save(); k.clipRect(0f, 0f, x, height.toFloat()); paint(k, a, before, 0); k.restore()
        val top = max(0f, a.top); val bot = min(height.toFloat(), a.bottom)
        p.color = Ink.TEXT; p.strokeWidth = 2 * d; k.drawLine(x, top, x, bot, p)
        val cy = (top + bot) / 2; k.drawCircle(x, cy, 16 * d, p); p.color = Ink.BACK; p.strokeWidth = 2 * d; p.strokeCap = Paint.Cap.ROUND
        for (s in intArrayOf(-1, 1)) { k.drawLine(x + s * 8 * d, cy, x + s * 4 * d, cy - 4 * d, p); k.drawLine(x + s * 8 * d, cy, x + s * 4 * d, cy + 4 * d, p) }
        p.typeface = Ink.medium; p.textSize = 13 * d
        fun tag(t: String, tx: Float) { val w = p.measureText(t); p.color = 0xAA0A0D0F.toInt(); k.drawRoundRect(tx, top + 12 * d, tx + w + 20 * d, top + 38 * d, 13 * d, 13 * d, p); p.color = Ink.TEXT; k.drawText(t, tx + 10 * d, top + 29.5f * d, p) }
        val wb = p.measureText("Before") + 20 * d; val wa = p.measureText("After") + 20 * d
        if (x - max(0f, a.left) > wb + 16 * d) tag("Before", max(0f, a.left) + 12 * d)
        if (min(width.toFloat(), a.right) - x > wa + 16 * d) tag("After", min(width.toFloat(), a.right) - wa - 12 * d)
    }
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e); taps.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { fingers = 1; lx = e.x; ly = e.y; dragLine = zoom <= 1.01f || abs(e.x - line()) < 36 * resources.displayMetrics.density }
            MotionEvent.ACTION_POINTER_DOWN -> { fingers = 2; dragLine = false }
            MotionEvent.ACTION_POINTER_UP -> { val i = if (e.actionIndex == 0) 1 else 0; lx = e.getX(i); ly = e.getY(i) }
            MotionEvent.ACTION_MOVE -> {
                if (dragLine && fingers == 1) { val a = area(); val l = max(0f, a.left); split = (e.x - l) / (min(width.toFloat(), a.right) - l) }
                else if (!pinch.isInProgress && zoom > 1) { ox += e.x - lx; oy += e.y - ly; limit() }
                lx = e.x; ly = e.y
            }
        }
        return true
    }
}
