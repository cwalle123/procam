package com.cwalle.procam

import android.media.Image
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Per-frame scene measurements from the small live analysis stream. All values 0..1. */
class Stats(
    val mean: Float,
    val clipHigh: Float,
    val clipLow: Float,
    val centerMean: Float,
    val edgeMean: Float,
    val saturation: Float,
    val motion: Float,
)

class SceneAnalyzer {
    private var prev: FloatArray? = null

    fun analyze(img: Image): Stats {
        val w = img.width
        val h = img.height
        val yp = img.planes[0]
        val yb = yp.buffer
        val rs = yp.rowStride
        val ps = yp.pixelStride
        val gw = 16
        val gh = 12
        val grid = FloatArray(gw * gh)
        val gn = IntArray(gw * gh)
        var sum = 0L; var n = 0; var hi = 0; var lo = 0
        var cs = 0L; var cn = 0; var es = 0L; var en = 0
        var y = 0
        while (y < h) {
            val row = y * rs
            val gy = y * gh / h
            val midY = y > h / 3 && y < 2 * h / 3
            var x = 0
            while (x < w) {
                val v = yb.get(row + x * ps).toInt() and 0xFF
                sum += v; n++
                if (v >= 250) hi++
                if (v <= 6) lo++
                if (midY && x > w / 3 && x < 2 * w / 3) { cs += v; cn++ } else { es += v; en++ }
                val gi = gy * gw + x * gw / w
                grid[gi] += v.toFloat(); gn[gi]++
                x += 4
            }
            y += 4
        }
        val mean = sum.toFloat() / max(n, 1)
        for (i in grid.indices) grid[i] = grid[i] / max(gn[i], 1) / max(mean, 1f)
        var motion = 0f
        prev?.let { p ->
            var d = 0f
            for (i in grid.indices) d += abs(grid[i] - p[i])
            motion = d / grid.size
        }
        prev = grid

        val up = img.planes[1]; val vp = img.planes[2]
        val ub = up.buffer; val vb = vp.buffer
        var sat = 0.0; var sn = 0
        var yy = 0
        while (yy < h / 2) {
            var xx = 0
            while (xx < w / 2) {
                val u = (ub.get(yy * up.rowStride + xx * up.pixelStride).toInt() and 0xFF) - 128
                val v = (vb.get(yy * vp.rowStride + xx * vp.pixelStride).toInt() and 0xFF) - 128
                sat += sqrt((u * u + v * v).toDouble()); sn++
                xx += 4
            }
            yy += 4
        }
        return Stats(
            mean = mean / 255f,
            clipHigh = hi.toFloat() / max(n, 1),
            clipLow = lo.toFloat() / max(n, 1),
            centerMean = cs.toFloat() / max(cn, 1) / 255f,
            edgeMean = es.toFloat() / max(en, 1) / 255f,
            saturation = (sat / max(sn, 1) / 128.0).toFloat(),
            motion = motion,
        )
    }

    companion object {
        /** Packs a YUV_420_888 frame into NV21 for ML Kit. */
        fun toNv21(img: Image): ByteArray {
            val w = img.width; val h = img.height
            val out = ByteArray(w * h + 2 * (w / 2) * (h / 2))
            val yp = img.planes[0]
            val yb = yp.buffer.duplicate()
            var o = 0
            for (y in 0 until h) {
                val r = y * yp.rowStride
                if (yp.pixelStride == 1) {
                    yb.position(r); yb.get(out, o, w); o += w
                } else {
                    for (x in 0 until w) out[o++] = yb.get(r + x * yp.pixelStride)
                }
            }
            val up = img.planes[1]; val vp = img.planes[2]
            val ub = up.buffer; val vb = vp.buffer
            for (y in 0 until h / 2) for (x in 0 until w / 2) {
                out[o++] = vb.get(y * vp.rowStride + x * vp.pixelStride)
                out[o++] = ub.get(y * up.rowStride + x * up.pixelStride)
            }
            return out
        }
    }
}
