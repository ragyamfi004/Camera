package com.aniwa.camera

import kotlin.math.max
import kotlin.math.min

/** Chooses shutter speed and ISO for each frame of a burst. */
object Exposure {
    data class Plan(val iso: Int, val ns: Long)

    /**
     * Shaky hands need a fast shutter. Grain does not matter as much, because merging removes it.
     * So the light the phone measured is kept, but taken faster at a higher ISO.
     * @param dim 1 = as measured, 0.5 = half the light, which keeps bright skies from burning out
     */
    fun plan(iso: Int, ns: Long, minIso: Int, maxIso: Int, minNs: Long, maxNs: Long, dim: Float, night: Boolean, front: Boolean): Plan {
        val light = iso.toDouble() * ns * dim * (if (night) 1.6 else 1.0)
        val isoCap = min(maxIso, if (night) 3200 else 2000).toDouble()
        val steady = if (night) 66_000_000.0 else if (front) 12_500_000.0 else 10_000_000.0
        var t = if (night) max(min(light / max(minIso, 100), steady), min(ns * dim.toDouble(), steady)) else min(ns * dim.toDouble(), steady)
        var s = light / t
        if (s > isoCap) { s = isoCap; t = min(light / s, if (night) 100_000_000.0 else 50_000_000.0) }
        if (s < minIso) { s = minIso.toDouble(); t = light / s }
        return Plan(s.toInt().coerceIn(minIso, maxIso), t.toLong().coerceIn(minNs, maxNs))
    }

    /** True when the scene is so dark that night settings give a better photo. */
    fun dark(iso: Int, ns: Long) = iso * (ns / 1e9) > 40
}
