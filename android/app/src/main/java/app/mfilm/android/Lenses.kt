package app.mfilm.android

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * One stop of the lens key. [mm] is the 35 mm equivalent (null when the phone doesn't say),
 * [ratio] the zoom that gives it, [real] a lens of its own rather than a crop of one.
 */
data class Lens(val mm: Int?, val ratio: Float, val real: Boolean) {
    val label: String get() = mm?.let { "${it}mm" } ?: if (ratio < 1f) "%.1fx".format(ratio) else "%.0fx".format(ratio)
}

/** 35 mm equivalent of a focal length, by width: the app's 3:2 frame keeps the sensor's full width */
fun equivalentMm(focal: Float, sensorWidth: Float): Float? =
    if (focal > 0f && sensorWidth > 0f) focal * 36f / sensorWidth else null

private val STANDARD_MM = listOf(24, 28, 35, 50, 85, 135)
private const val NEAR = 0.08f          // closer than this and two focal lengths are one
private const val MAX_CROP = 3f         // beyond the longest lens, more crop isn't worth a stop

/**
 * The stops to offer. [main] is the main lens's mm (zoom 1), [others] the mm of the other lenses
 * behind the same camera, [minZoom]..[maxZoom] what the camera accepts.
 */
fun lensPresets(main: Float?, others: List<Float>, minZoom: Float, maxZoom: Float): List<Lens> {
    if (main == null || main <= 0f) {
        return buildList {
            if (minZoom <= 0.65f) add(Lens(null, maxOf(0.6f, minZoom), true))
            add(Lens(null, 1f, true))
            if (maxZoom >= 2f) add(Lens(null, 2f, false))
        }
    }
    fun near(a: Float, b: Float) = abs(a - b) <= b * NEAR
    val real = mutableListOf(main)
    // the ultra-wide is as far out as the camera zooms
    if (minZoom < 0.95f) real += main * minZoom
    for (mm in others) if (mm > main && mm / main <= maxZoom && real.none { near(mm, it) }) real += mm
    val limit = minOf(main * maxZoom, real.max() * MAX_CROP)
    val out = real.map { Lens(it.roundToInt(), it / main, true) }.toMutableList()
    for (mm in STANDARD_MM) {
        if (mm < main * minZoom || mm > limit || real.any { near(mm.toFloat(), it) }) continue
        out += Lens(mm, mm / main, false)
    }
    return out.sortedBy { it.ratio }.map { if (it.mm == main.roundToInt()) it.copy(ratio = 1f) else it }
}
