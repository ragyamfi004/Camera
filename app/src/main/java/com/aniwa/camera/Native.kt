package com.aniwa.camera

import android.graphics.Bitmap
import java.nio.ByteBuffer

/** The C++ photo engine (src/main/cpp). */
object Native {
    init { System.loadLibrary("aniwa") }
    external fun create(w: Int, h: Int): Long
    external fun free(h: Long)
    external fun count(h: Long): Int
    external fun addYuv(h: Long, y: ByteBuffer, yRow: Int, u: ByteBuffer, v: ByteBuffer, uvRow: Int, uvPix: Int)
    external fun addBitmap(h: Long, bmp: Bitmap)
    external fun merge(h: Long): FloatArray
    external fun enlarge(h: Long, longSide: Int)
    external fun width(h: Long): Int
    external fun height(h: Long): Int
    external fun softness(h: Long): Float
    external fun plain(h: Long, bmp: Bitmap, rot: Int, mirror: Boolean)
    external fun render(h: Long, settings: FloatArray, bmp: Bitmap, rot: Int, mirror: Boolean)
    external fun portrait(bmp: Bitmap, mask: ByteArray, mw: Int, mh: Int, strength: Float, light: Int, faceX: Float, faceY: Float, faceR: Float)
}
