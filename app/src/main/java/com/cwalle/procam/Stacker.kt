package com.cwalle.procam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Multi-frame merging: aligned night stacking and HDR exposure fusion. */
object Stacker {

    private fun decode(b: ByteArray, mutable: Boolean = false): Bitmap {
        val o = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = mutable
        }
        return BitmapFactory.decodeByteArray(b, 0, b.size, o) ?: throw IllegalStateException("decode failed")
    }

    private class Lum(val w: Int, val h: Int, val v: FloatArray)

    private fun lum(bmp: Bitmap, div: Int, normalize: Boolean): Lum {
        val w = max(8, bmp.width / div); val h = max(8, bmp.height / div)
        val s = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        s.getPixels(px, 0, w, 0, 0, w, h)
        if (s !== bmp) s.recycle()
        val v = FloatArray(w * h)
        var m = 0.0
        for (i in px.indices) {
            val p = px[i]
            val l = (((p shr 16) and 255) * 3 + ((p shr 8) and 255) * 6 + (p and 255)) / 10f
            v[i] = l; m += l
        }
        if (normalize) {
            val mean = (m / v.size).toFloat()
            var sd = 0.0
            for (x in v) sd += ((x - mean) * (x - mean)).toDouble()
            val dev = sqrt(sd / v.size).toFloat().coerceAtLeast(1f)
            for (i in v.indices) v[i] = (v[i] - mean) / dev
        }
        return Lum(w, h, v)
    }

    /** Best integer translation (dx,dy) so b(x+dx, y+dy) ≈ a(x, y). */
    private fun shift(a: Lum, b: Lum, cx: Int, cy: Int, r: Int): IntArray {
        var best = Float.MAX_VALUE; var bx = cx; var by = cy
        val m = r + max(abs(cx), abs(cy)) + 1
        if (a.w <= 2 * m + 4 || a.h <= 2 * m + 4) return intArrayOf(cx, cy)
        for (dy in cy - r..cy + r) for (dx in cx - r..cx + r) {
            var s = 0f; var n = 0
            var y = m
            while (y < a.h - m) {
                val ya = y * a.w; val yb = (y + dy) * b.w
                var x = m
                while (x < a.w - m) {
                    s += abs(a.v[ya + x] - b.v[yb + x + dx]); n++
                    x += 2
                }
                y += 2
            }
            if (n > 0) { s /= n; if (s < best) { best = s; bx = dx; by = dy } }
        }
        return intArrayOf(bx, by)
    }

    private fun align(r16: Lum, r4: Lum, cur: Bitmap): IntArray {
        val c = shift(r16, lum(cur, 16, true), 0, 0, 8)
        val f = shift(r4, lum(cur, 4, true), c[0] * 4, c[1] * 4, 3)
        return intArrayOf(f[0] * 4, f[1] * 4)
    }

    private fun pack(r0: Int, g0: Int, b0: Int, sat: Float): Int {
        val l = (r0 * 3 + g0 * 6 + b0) / 10f
        val r = (l + (r0 - l) * sat + 0.5f).toInt().coerceIn(0, 255)
        val g = (l + (g0 - l) * sat + 0.5f).toInt().coerceIn(0, 255)
        val b = (l + (b0 - l) * sat + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** Average aligned frames (noise ↓ by √N) with per-pixel ghost rejection, then lift shadows. */
    fun night(jpegs: List<ByteArray>): Bitmap {
        val ref = decode(jpegs[0], true)
        val w = ref.width; val h = ref.height; val n = w * h
        val r16 = lum(ref, 16, true); val r4 = lum(ref, 4, true)
        val sr = ShortArray(n); val sg = ShortArray(n); val sb = ShortArray(n); val cnt = ByteArray(n)
        val a = IntArray(w); val c = IntArray(w)
        for (y in 0 until h) {
            ref.getPixels(a, 0, w, 0, y, w, 1)
            val o = y * w
            for (x in 0 until w) {
                val p = a[x]
                sr[o + x] = ((p shr 16) and 255).toShort()
                sg[o + x] = ((p shr 8) and 255).toShort()
                sb[o + x] = (p and 255).toShort()
                cnt[o + x] = 1
            }
        }
        for (k in 1 until jpegs.size) {
            val cur = try { decode(jpegs[k]) } catch (e: Exception) { continue }
            if (cur.width != w || cur.height != h) { cur.recycle(); continue }
            val s = align(r16, r4, cur)
            val dx = s[0]; val dy = s[1]
            val x0 = max(0, -dx); val x1 = min(w, w - dx)
            for (y in 0 until h) {
                val yy = y + dy
                if (yy < 0 || yy >= h) continue
                ref.getPixels(a, 0, w, 0, y, w, 1)
                cur.getPixels(c, 0, w, 0, yy, w, 1)
                val o = y * w
                for (x in x0 until x1) {
                    val p = a[x]; val q = c[x + dx]
                    val qr = (q shr 16) and 255; val qg = (q shr 8) and 255; val qb = q and 255
                    val d = max(abs(qr - ((p shr 16) and 255)), max(abs(qg - ((p shr 8) and 255)), abs(qb - (p and 255))))
                    if (d < 48) {
                        val i = o + x
                        sr[i] = (sr[i] + qr).toShort()
                        sg[i] = (sg[i] + qg).toShort()
                        sb[i] = (sb[i] + qb).toShort()
                        cnt[i] = (cnt[i] + 1).toByte()
                    }
                }
            }
            cur.recycle()
        }
        var ms = 0L; var mn = 0; var i = 0
        while (i < n) { ms += sg[i] / cnt[i]; mn++; i += 97 }
        val mean = ms.toFloat() / max(mn, 1) / 255f
        val gamma = when { mean < 0.18f -> 0.72; mean < 0.3f -> 0.85; else -> 1.0 }
        val lut = IntArray(256) { (255.0 * (it / 255.0).pow(gamma) + 0.5).toInt().coerceIn(0, 255) }
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) {
                val j = o + x; val k = cnt[j].toInt()
                a[x] = pack(lut[sr[j] / k], lut[sg[j] / k], lut[sb[j] / k], 1.12f)
            }
            ref.setPixels(a, 0, w, 0, y, w, 1)
        }
        return ref
    }

    /** Exposure fusion: per-pixel blend of bracketed frames, weighted by smooth well-exposedness maps. */
    fun hdr(jpegs: List<ByteArray>): Bitmap {
        val ref = decode(jpegs[0], true)
        val w = ref.width; val h = ref.height
        val frames = arrayListOf(ref)
        val shifts = arrayListOf(intArrayOf(0, 0))
        val r16 = lum(ref, 16, true); val r4 = lum(ref, 4, true)
        for (k in 1 until jpegs.size) {
            val b = try { decode(jpegs[k]) } catch (e: Exception) { continue }
            if (b.width != w || b.height != h) { b.recycle(); continue }
            frames.add(b); shifts.add(align(r16, r4, b))
        }
        val div = 8
        var mw = 0; var mh = 0
        val maps = frames.map { f ->
            val l = lum(f, div, false)
            mw = l.w; mh = l.h
            blur(l); blur(l)
            FloatArray(l.v.size) { i ->
                val z = l.v[i] / 255f - 0.5f
                exp(-(z * z) / (2f * 0.2f * 0.2f)) + 1e-3f
            }
        }
        val sx = mw.toFloat() / w; val sy = mh.toFloat() / h
        val xi0 = IntArray(w); val xi1 = IntArray(w); val xf = FloatArray(w)
        for (x in 0 until w) {
            val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (mw - 1).toFloat())
            val i0 = fx.toInt()
            xi0[x] = i0; xi1[x] = min(i0 + 1, mw - 1); xf[x] = fx - i0
        }
        val kN = frames.size
        val rows = Array(kN) { IntArray(w) }
        val wrow = Array(kN) { FloatArray(mw) }
        val out = IntArray(w)
        for (y in 0 until h) {
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (mh - 1).toFloat())
            val y0 = fy.toInt(); val y1 = min(y0 + 1, mh - 1); val ty = fy - y0
            for (k in 0 until kN) {
                val yy = (y + shifts[k][1]).coerceIn(0, h - 1)
                frames[k].getPixels(rows[k], 0, w, 0, yy, w, 1)
                val m = maps[k]; val wr = wrow[k]
                for (i in 0 until mw) wr[i] = m[y0 * mw + i] * (1 - ty) + m[y1 * mw + i] * ty
            }
            for (x in 0 until w) {
                var ws = 0f; var r = 0f; var g = 0f; var b = 0f
                val f = xf[x]; val i0 = xi0[x]; val i1 = xi1[x]
                for (k in 0 until kN) {
                    val wr = wrow[k]
                    val wt = wr[i0] * (1 - f) + wr[i1] * f
                    val p = rows[k][(x + shifts[k][0]).coerceIn(0, w - 1)]
                    r += wt * ((p shr 16) and 255); g += wt * ((p shr 8) and 255); b += wt * (p and 255)
                    ws += wt
                }
                out[x] = pack((r / ws).toInt(), (g / ws).toInt(), (b / ws).toInt(), 1.06f)
            }
            ref.setPixels(out, 0, w, 0, y, w, 1)
        }
        for (k in 1 until kN) frames[k].recycle()
        return ref
    }

    private fun blur(l: Lum) {
        val w = l.w; val h = l.h; val src = l.v.copyOf()
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var n = 0
            for (dy in -1..1) for (dx in -1..1) {
                val yy = y + dy; val xx = x + dx
                if (yy in 0 until h && xx in 0 until w) { s += src[yy * w + xx]; n++ }
            }
            l.v[y * w + x] = s / n
        }
    }
}
