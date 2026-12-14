package com.cwalle.procam

import android.hardware.camera2.CameraMetadata
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class Scene(val title: String) {
    STANDARD("STANDARD"), PORTRAIT("PORTRAIT"), LANDSCAPE("LANDSCAPE"), NIGHT("NIGHT"),
    LOW_LIGHT("LOW LIGHT"), HIGH_CONTRAST("HIGH CONTRAST"), BACKLIT("BACKLIT"), ACTION("ACTION"),
    MACRO("MACRO"), FOOD("FOOD"), SUNSET("SUNSET")
}

class Decision(val scene: Scene, val evSteps: Int, val awb: Int)

class ShotPlan(val kind: Kind, val exposures: List<Pair<Int, Long>>, val label: String) {
    enum class Kind { SINGLE, ACTION, NIGHT, HDR }

    companion object {
        fun single() = ShotPlan(Kind.SINGLE, emptyList(), "Single HQ shot")
    }
}

/**
 * The "brain": turns live scene stats + ML labels + the camera's own metering into
 * (a) live viewfinder settings and (b) a capture strategy for the shutter press.
 */
class ProTuner {
    @Volatile var labels: List<String> = emptyList()
    @Volatile var decision = Decision(Scene.STANDARD, 0, CameraMetadata.CONTROL_AWB_MODE_AUTO)
    @Volatile var stats: Stats? = null

    private var candidate = Scene.STANDARD
    private var candCount = 0
    private var guard = 0.0   // highlight-protection integrator (EV, <= 0)
    private var ev = 0.0      // smoothed EV compensation

    private val landscapeWords = setOf(
        "sky", "mountain", "cloud", "lake", "beach", "sea", "river", "field", "skyscraper",
        "bridge", "waterfall", "desert", "snow", "forest", "city", "building", "tower", "landscape", "horizon"
    )
    private val foodWords = setOf(
        "food", "dish", "cuisine", "dessert", "cake", "fruit", "bread", "pizza", "vegetable",
        "sushi", "cookie", "fast food", "meal", "salad", "pasta", "burger", "sandwich"
    )
    private val personWords = setOf("selfie", "smile", "person", "beard", "eyelash", "skin", "hair")
    private val sunsetWords = setOf("sunset", "sunrise", "dusk")

    fun update(s: Stats, iso: Int, expNs: Long, focusDiopters: Float, faceCount: Int, cam: CamInfo) {
        stats = s
        val ei = iso * (expNs / 1e9) // exposure index: ~0.05 daylight, ~10 indoor, 40+ night
        val lb = labels.map { it.lowercase() }
        fun has(set: Set<String>) = lb.any { it in set }
        val wideRange = s.clipHigh > 0.01f && s.clipLow > 0.03f
        val backlit = s.clipHigh > 0.008f && s.centerMean < s.edgeMean * 0.6f

        val raw = when {
            ei >= 40 -> Scene.NIGHT
            focusDiopters > 6f -> Scene.MACRO
            s.motion > 0.08f && ei < 8 -> Scene.ACTION
            faceCount > 0 || has(personWords) -> Scene.PORTRAIT
            backlit -> Scene.BACKLIT
            wideRange -> Scene.HIGH_CONTRAST
            has(sunsetWords) -> Scene.SUNSET
            has(foodWords) -> Scene.FOOD
            has(landscapeWords) -> Scene.LANDSCAPE
            ei >= 8 -> Scene.LOW_LIGHT
            else -> Scene.STANDARD
        }
        if (raw == candidate) candCount++ else { candidate = raw; candCount = 1 }
        val scene = if (candCount >= 6) raw else decision.scene

        // Highlight protection: slowly pull exposure down while highlights clip, release when clean.
        guard += when {
            s.clipHigh > 0.03f -> -0.04
            s.clipHigh > 0.012f -> -0.015
            s.clipHigh < 0.004f -> 0.015
            else -> 0.0
        }
        guard = guard.coerceIn(-1.3, 0.0)
        var bias = when (scene) {
            Scene.BACKLIT -> 0.7
            Scene.PORTRAIT -> if (backlit) 0.3 else 0.0
            Scene.FOOD -> 0.3
            Scene.SUNSET -> -0.3
            Scene.LANDSCAPE -> -0.15
            Scene.NIGHT -> -0.3
            else -> 0.0
        }
        if (s.mean < 0.2f && s.clipHigh < 0.002f && scene != Scene.NIGHT) bias += 0.3
        val target = if (scene == Scene.BACKLIT) bias else bias + guard
        ev += (target - ev) * 0.15
        val steps = (ev / cam.compStep).roundToInt().coerceIn(cam.compRange.lower, cam.compRange.upper)

        val awb = if (scene == Scene.SUNSET && CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT in cam.awbModes)
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT // keep golden tones instead of neutralising them
        else CameraMetadata.CONTROL_AWB_MODE_AUTO
        decision = Decision(scene, steps, awb)
    }

    fun plan(cam: CamInfo, iso0: Int, t0: Long): ShotPlan {
        if (!cam.manualSensor) return ShotPlan.single()
        val s = stats
        val tot = iso0.toDouble() * t0
        val wideRange = s != null && s.clipHigh > 0.01f && s.clipLow > 0.03f
        return when (decision.scene) {
            Scene.NIGHT -> {
                val e = exp(cam, iso0, tot * 1.25, 66_000_000L, true)
                ShotPlan(ShotPlan.Kind.NIGHT, List(8) { e }, "Night 8× stack")
            }
            Scene.LOW_LIGHT -> {
                val e = exp(cam, iso0, tot * 1.1, 40_000_000L, true)
                ShotPlan(ShotPlan.Kind.NIGHT, List(4) { e }, "Low-light 4× stack")
            }
            Scene.ACTION -> {
                val e = exp(cam, iso0, tot, 2_000_000L, false)
                ShotPlan(ShotPlan.Kind.ACTION, listOf(e), "Action ${Caps.fmtExp(e.second)}")
            }
            Scene.HIGH_CONTRAST, Scene.BACKLIT -> hdr(cam, iso0, tot)
            else -> if (wideRange) hdr(cam, iso0, tot) else ShotPlan.single()
        }
    }

    private fun hdr(cam: CamInfo, iso0: Int, tot: Double) = ShotPlan(
        ShotPlan.Kind.HDR,
        listOf(0.0, -2.0, -1.0, 1.0).map { exp(cam, iso0, tot * 2.0.pow(it), 100_000_000L, false) },
        "HDR 4-frame fusion"
    )

    /** Split a total exposure (ISO × ns) into ISO + shutter within the sensor's limits. */
    private fun exp(cam: CamInfo, iso0: Int, tot: Double, maxT: Long, preferLong: Boolean): Pair<Int, Long> {
        val isoLo = cam.isoRange.lower.toDouble(); val isoHi = cam.isoRange.upper.toDouble()
        val tLo = cam.expRange.lower.toDouble(); val tHi = cam.expRange.upper.toDouble()
        var t = min(maxT.toDouble(), tot / (if (preferLong) isoLo else iso0.toDouble())).coerceIn(tLo, tHi)
        val iso = (tot / t).coerceIn(isoLo, isoHi)
        t = (tot / iso).coerceIn(tLo, tHi)
        return iso.roundToInt() to t.toLong()
    }

    fun summary(cam: CamInfo, iso: Int, t: Long): String {
        val p = plan(cam, iso, t)
        val l = labels
        return "● ${decision.scene.title} · ${p.label}" + if (l.isNotEmpty()) "  ·  ${l.joinToString(", ")}" else ""
    }
}
