package com.aniwa.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.media.ExifInterface
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.sqrt

enum class Look(val label: String, val warmth: Float, val contrast: Float, val colour: Float, val fade: Float, val mono: Float) {
    CLEAR("Clear", 0f, 0f, 0f, 0f, 0f),
    VIVID("Vivid", .05f, .35f, .30f, 0f, 0f),
    GOLDEN("Golden", .75f, .1f, .08f, 0f, 0f),
    COOL("Cool", -.6f, .15f, .02f, 0f, 0f),
    FILM("Film", .3f, .15f, -.2f, .9f, 0f),
    MONO("Mono", 0f, .45f, 0f, 0f, 1f)
}

class Photo(val uri: Uri, val after: Bitmap, val before: Bitmap, val message: String?)

/** Turns a burst (or an old photo) into the finished picture and saves it. */
class Develop(private val ctx: Context) {
    @Volatile var lastNote = "No photo taken yet"

    private fun settings(night: Float, hdr: Float, clarity: Float, clean: Float, look: Look) =
        floatArrayOf(night, hdr, clarity, clean, .5f + look.colour, look.warmth, look.contrast, look.fade, look.mono)

    fun shot(s: Shot, look: Look, blur: Float): Photo {
        val t = SystemClock.elapsedRealtime()
        try {
            val r = Native.merge(s.engine)
            val t1 = SystemClock.elapsedRealtime()
            val side = s.turn == 90 || s.turn == 270
            val bmp = Bitmap.createBitmap(if (side) s.h else s.w, if (side) s.w else s.h, Bitmap.Config.ARGB_8888)
            Native.plain(s.engine, bmp, s.turn, s.mirror)
            val before = small(bmp)
            val hdr = if (s.dim < .6f) .95f else if (s.dim < 1f) .75f else .5f
            val soft = s.mode == Mode.PORTRAIT
            Native.render(s.engine, settings(if (s.night) .85f else 0f, hdr, if (soft) .48f else .62f, if (soft) .7f else .6f, look), bmp, s.turn, s.mirror)
            Native.free(s.engine)
            val t2 = SystemClock.elapsedRealtime()
            val msg = if (soft) person(bmp, blur) else null
            val uri = save(bmp)
            val after = small(bmp); bmp.recycle()
            lastNote = "${s.note}\nMerged ${r[2].toInt()} of ${r[0].toInt()}, grain ${"%.1f".format(r[3])} to ${"%.1f".format(r[4])}, match ${(r[5] * 100).toInt()}%, sharpness ${r[6].toInt()}\nMerge ${t1 - t} ms, finish ${t2 - t1} ms, total ${SystemClock.elapsedRealtime() - t} ms"
            return Photo(uri, after, before, msg)
        } catch (e: Throwable) { runCatching { Native.free(s.engine) }; throw e }
    }

    fun rescue(src: Uri, look: Look, blur: Float): Photo {
        val t = SystemClock.elapsedRealtime()
        val dec = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, src)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE; d.isMutableRequired = true
            d.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val a = info.size.width.toDouble() * info.size.height
            if (a > 16.5e6) { val k = sqrt(16.5e6 / a); d.setTargetSize((info.size.width * k).toInt(), (info.size.height * k).toInt()) }
        }
        val w = dec.width and 1.inv(); val h = dec.height and 1.inv()
        require(w >= 32 && h >= 32) { "That picture is too small" }
        val before = small(dec)
        val e = Native.create(w, h)
        try {
            Native.addBitmap(e, dec); Native.merge(e)
            val out = if (dec.width == w && dec.height == h) dec else { dec.recycle(); Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }
            Native.render(e, settings(0f, .7f, .75f, .7f, look), out, 0, false)
            val msg = if (blur > 0) person(out, blur) else null
            val uri = save(out); val after = small(out); out.recycle()
            lastNote = "Rescued ${w}x$h in ${SystemClock.elapsedRealtime() - t} ms"
            return Photo(uri, after, before, msg)
        } finally { Native.free(e) }
    }

    private fun person(bmp: Bitmap, blur: Float): String? = try {
        val k = 512f / max(bmp.width, bmp.height)
        val s = Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true)
        val c = Segmentation.getClient(SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build())
        val m = Tasks.await(c.process(InputImage.fromBitmap(s, 0)), 20, TimeUnit.SECONDS)
        val f = m.buffer.apply { rewind() }; val out = ByteArray(m.width * m.height); var sum = 0f
        for (i in out.indices) { val v = f.float; sum += v; out[i] = (v * 255).toInt().toByte() }
        c.close()
        if (sum / out.size < .02f) "I couldn't find a person, so the background stays sharp."
        else { Native.portrait(bmp, out, m.width, m.height, blur); null }
    } catch (e: Exception) { Log.w("Aniwa", "portrait", e); "Background blur didn't work on this photo, so I saved it sharp." }

    private fun small(b: Bitmap, side: Int = 2200): Bitmap {
        val k = side.toFloat() / max(b.width, b.height)
        if (k >= 1) return b.copy(Bitmap.Config.ARGB_8888, false)
        // Halve first, so fine lines do not turn into jagged edges.
        var c = b
        var w = b.width; var h = b.height
        while (max(w, h) > side * 2) { w /= 2; h /= 2; val n = Bitmap.createScaledBitmap(c, w, h, true); if (c !== b) c.recycle(); c = n }
        val o = Bitmap.createScaledBitmap(c, (b.width * k).toInt(), (b.height * k).toInt(), true); if (c !== b && c !== o) c.recycle()
        return o
    }

    fun save(b: Bitmap, tag: String = "ANIWA"): Uri {
        val now = Date(); val r = ctx.contentResolver
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "${tag}_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(now)}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Aniwa")
            put(MediaStore.Images.Media.DATE_TAKEN, now.time); put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val u = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: error("The phone would not save the photo. Is storage full?")
        try {
            r.openOutputStream(u)!!.use { check(b.compress(Bitmap.CompressFormat.JPEG, 95, it)) { "The photo could not be written. Is storage full?" } }
            runCatching {
                r.openFileDescriptor(u, "rw")!!.use {
                    val x = ExifInterface(it.fileDescriptor)
                    x.setAttribute(ExifInterface.TAG_MAKE, android.os.Build.MANUFACTURER); x.setAttribute(ExifInterface.TAG_MODEL, android.os.Build.MODEL)
                    x.setAttribute(ExifInterface.TAG_SOFTWARE, "Aniwa"); x.setAttribute(ExifInterface.TAG_DATETIME, SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(now))
                    x.saveAttributes()
                }
            }
            r.update(u, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) { runCatching { r.delete(u, null, null) }; throw e }
        return u
    }

    /** One picture with before and after side by side, for sharing. */
    fun pair(p: Photo): Uri {
        val w = p.after.width; val h = p.after.height; val across = h >= w; val gap = w / 60; val bar = max(w, h) / 16
        val b = Bitmap.createBitmap(if (across) w * 2 + gap else w, (if (across) h else h * 2 + gap) + bar, Bitmap.Config.ARGB_8888)
        val c = Canvas(b); c.drawColor(Color.rgb(10, 13, 15))
        val q = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        c.drawBitmap(p.before, null, Rect(0, 0, w, h), q)
        c.drawBitmap(p.after, null, if (across) Rect(w + gap, 0, 2 * w + gap, h) else Rect(0, h + gap, w, 2 * h + gap), q)
        q.color = Color.WHITE; q.textSize = bar * .42f; q.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val y = b.height - bar * .34f
        c.drawText(if (across) "Before" else "Before (top), after (bottom)", bar * .4f, y, q)
        if (across) c.drawText("After, with Aniwa", w + gap + bar * .4f, y, q)
        return save(b, "ANIWA_PAIR").also { b.recycle() }
    }
}
