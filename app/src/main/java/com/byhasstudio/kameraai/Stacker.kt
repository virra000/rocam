package com.byhasstudio.kameraai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import kotlin.math.ln
import kotlin.math.pow

/**
 * Inti "kamera AI": gabung banyak frame (burst) jadi satu foto.
 * 1. Sejajarkan tiap frame ke frame acuan (pencarian geser bertingkat, kasar ke halus).
 * 2. Gabung rata-rata per piksel, piksel yang beda jauh (objek bergerak) dibuang agar tidak ada hantu.
 * 3. Tone mapping otomatis (angkat bayangan, kontras, warna) + penajaman halus.
 */
object Stacker {

    class Params(
        val ghostThreshold: Int,
        val frameReject: Double,
        val targetMid: Double,
        val saturation: Float,
        val sharpen: Float,
        val contrast: Float
    )

    val AUTO = Params(34, 24.0, 0.42, 1.12f, 0.65f, 0.18f)
    val MALAM = Params(60, 40.0, 0.40, 1.08f, 0.40f, 0.10f)
    val PORTRET = Params(34, 24.0, 0.42, 1.08f, 0.55f, 0.15f)

    private class Fit(val dx: Int, val dy: Int, val cost: Double)

    // ---------- API ----------

    fun merge(frames: List<ByteArray>, rotation: Int, p: Params, onProgress: (Int, Int) -> Unit): Bitmap? {
        if (frames.isEmpty()) return null
        for (sample in intArrayOf(1, 2, 4)) {
            try {
                return mergeInternal(frames, rotation, p, sample, onProgress)
            } catch (e: OutOfMemoryError) {
                System.gc()
            }
        }
        return null
    }

    fun single(bytes: ByteArray, rotation: Int): Bitmap? {
        for (sample in intArrayOf(1, 2, 4)) {
            try {
                return decode(bytes, rotation, autoSample(bytes, sample))
            } catch (e: OutOfMemoryError) {
                System.gc()
            }
        }
        return null
    }

    // ---------- decode ----------

    private fun autoSample(bytes: ByteArray, start: Int): Int {
        val bo = BitmapFactory.Options()
        bo.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bo)
        var s = start
        while (bo.outWidth.toLong() * bo.outHeight / (s.toLong() * s) > 16_500_000L) s *= 2
        return s
    }

    private fun decode(bytes: ByteArray, rotation: Int, sample: Int): Bitmap? {
        val o = BitmapFactory.Options()
        o.inSampleSize = sample
        o.inPreferredConfig = Bitmap.Config.ARGB_8888
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: return null
        if (rotation != 0) {
            val m = Matrix()
            m.postRotate(rotation.toFloat())
            val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (r !== bmp) bmp.recycle()
            bmp = r
        }
        return bmp
    }

    // ---------- merge ----------

    private fun mergeInternal(
        frames: List<ByteArray>, rotation: Int, p: Params, sample0: Int,
        onProgress: (Int, Int) -> Unit
    ): Bitmap? {
        val sample = autoSample(frames[0], sample0)
        val first = decode(frames[0], rotation, sample) ?: return null
        val w = first.width
        val h = first.height
        val px = IntArray(w * h)
        first.getPixels(px, 0, w, 0, 0, w, h)
        first.recycle()

        stackInto(px, w, h, frames, rotation, sample, p, onProgress)
        tone(px, w, h, p)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    /** px masuk berisi frame pertama; keluar berisi hasil gabungan. */
    private fun stackInto(
        px: IntArray, w: Int, h: Int, frames: List<ByteArray>, rotation: Int, sample: Int,
        p: Params, onProgress: (Int, Int) -> Unit
    ) {
        val n = w * h
        val sr = ShortArray(n)
        val sg = ShortArray(n)
        val sb = ShortArray(n)
        val cnt = ByteArray(n)
        val refLuma = ByteArray(n)

        for (i in 0 until n) {
            val c = px[i]
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            sr[i] = r.toShort()
            sg[i] = g.toShort()
            sb[i] = b.toShort()
            cnt[i] = 1
            refLuma[i] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
        }

        val w4 = w / 4
        val h4 = h / 4
        val w16 = w4 / 4
        val h16 = h4 / 4
        val ref4 = grayDown(px, w, h, 4)
        val ref16 = downInt(ref4, w4, h4, 4)
        val curLuma = ByteArray(n)
        val thr = p.ghostThreshold

        for (fi in 1 until frames.size) {
            onProgress(fi, frames.size)
            val bmp = decode(frames[fi], rotation, sample) ?: continue
            if (bmp.width != w || bmp.height != h) {
                bmp.recycle()
                continue
            }
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            bmp.recycle()

            val cur4 = grayDown(px, w, h, 4)
            val cur16 = downInt(cur4, w4, h4, 4)
            val s16 = search(ref16, cur16, w16, h16, 0, 0, 6)
            val s4 = search(ref4, cur4, w4, h4, s16[0] * 4, s16[1] * 4, 3)

            for (i in 0 until n) {
                val c = px[i]
                curLuma[i] = ((((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8).toByte()
            }
            val fit = searchFull(refLuma, curLuma, w, h, s4[0] * 4, s4[1] * 4, 3)
            if (fit.cost > p.frameReject) continue

            val dx = fit.dx
            val dy = fit.dy
            for (y in 0 until h) {
                val ty = y + dy
                if (ty < 0 || ty >= h) continue
                val rowI = y * w
                val rowJ = ty * w
                for (x in 0 until w) {
                    val tx = x + dx
                    if (tx < 0 || tx >= w) continue
                    val i = rowI + x
                    val j = rowJ + tx
                    val d = (curLuma[j].toInt() and 255) - (refLuma[i].toInt() and 255)
                    if (d > thr || d < -thr) continue
                    val c = px[j]
                    sr[i] = (sr[i] + ((c shr 16) and 255)).toShort()
                    sg[i] = (sg[i] + ((c shr 8) and 255)).toShort()
                    sb[i] = (sb[i] + (c and 255)).toShort()
                    cnt[i] = (cnt[i] + 1).toByte()
                }
            }
        }
        onProgress(frames.size, frames.size)

        for (i in 0 until n) {
            val k = cnt[i].toInt()
            val half = k shr 1
            val r = (sr[i] + half) / k
            val g = (sg[i] + half) / k
            val b = (sb[i] + half) / k
            px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    // ---------- alignment helpers ----------

    private fun grayDown(px: IntArray, w: Int, h: Int, f: Int): IntArray {
        val ow = w / f
        val oh = h / f
        val out = IntArray(ow * oh)
        val div = f * f
        for (oy in 0 until oh) {
            for (ox in 0 until ow) {
                var s = 0
                val x0 = ox * f
                val y0 = oy * f
                for (yy in 0 until f) {
                    val row = (y0 + yy) * w + x0
                    for (xx in 0 until f) {
                        val c = px[row + xx]
                        s += (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8
                    }
                }
                out[oy * ow + ox] = s / div
            }
        }
        return out
    }

    private fun downInt(src: IntArray, w: Int, h: Int, f: Int): IntArray {
        val ow = w / f
        val oh = h / f
        val out = IntArray(ow * oh)
        val div = f * f
        for (oy in 0 until oh) {
            for (ox in 0 until ow) {
                var s = 0
                for (yy in 0 until f) {
                    val row = (oy * f + yy) * w + ox * f
                    for (xx in 0 until f) s += src[row + xx]
                }
                out[oy * ow + ox] = s / div
            }
        }
        return out
    }

    /** Cari geser (dx,dy) sehingga cur[(y+dy),(x+dx)] cocok dengan ref[y,x]. */
    private fun search(ref: IntArray, cur: IntArray, w: Int, h: Int, cx: Int, cy: Int, range: Int): IntArray {
        var bestDx = cx
        var bestDy = cy
        var best = Double.MAX_VALUE
        for (dy in cy - range..cy + range) {
            for (dx in cx - range..cx + range) {
                val x0 = maxOf(0, -dx)
                val x1 = minOf(w, w - dx)
                val y0 = maxOf(0, -dy)
                val y1 = minOf(h, h - dy)
                if (x1 - x0 < w / 2 || y1 - y0 < h / 2) continue
                var s = 0L
                for (y in y0 until y1) {
                    val rr = y * w
                    val cr = (y + dy) * w + dx
                    for (x in x0 until x1) {
                        val d = ref[rr + x] - cur[cr + x]
                        s += if (d < 0) -d else d
                    }
                }
                val cost = s.toDouble() / ((x1 - x0).toLong() * (y1 - y0))
                if (cost < best) {
                    best = cost
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return intArrayOf(bestDx, bestDy)
    }

    private fun searchFull(ref: ByteArray, cur: ByteArray, w: Int, h: Int, cx: Int, cy: Int, range: Int): Fit {
        var bestDx = cx
        var bestDy = cy
        var best = Double.MAX_VALUE
        val step = 4
        for (dy in cy - range..cy + range) {
            for (dx in cx - range..cx + range) {
                val x0 = maxOf(0, -dx)
                val x1 = minOf(w, w - dx)
                val y0 = maxOf(0, -dy)
                val y1 = minOf(h, h - dy)
                if (x1 - x0 < w / 2 || y1 - y0 < h / 2) continue
                var s = 0L
                var c = 0L
                var y = y0
                while (y < y1) {
                    val rr = y * w
                    val cr = (y + dy) * w + dx
                    var x = x0
                    while (x < x1) {
                        val d = (ref[rr + x].toInt() and 255) - (cur[cr + x].toInt() and 255)
                        s += if (d < 0) -d else d
                        c++
                        x += step
                    }
                    y += step
                }
                if (c == 0L) continue
                val cost = s.toDouble() / c
                if (cost < best) {
                    best = cost
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return Fit(bestDx, bestDy, best)
    }

    // ---------- tone mapping ----------

    private fun cl(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v

    private fun tone(px: IntArray, w: Int, h: Int, p: Params) {
        val n = w * h

        // histogram luma (sampel tiap 3 piksel)
        val hist = IntArray(256)
        var k = 0
        var total = 0
        while (k < n) {
            val c = px[k]
            val l = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8
            hist[l]++
            total++
            k += 3
        }

        fun pct(f: Double): Int {
            val t = (total * f).toLong()
            var a = 0L
            for (b in 0..255) {
                a += hist[b]
                if (a >= t) return b
            }
            return 255
        }

        val lo = minOf(pct(0.003), 48)
        val hi = maxOf(pct(0.997), 96)
        val med = pct(0.5)
        val range = maxOf(hi - lo, 1).toDouble()
        var medN = (med - lo) / range
        if (medN < 0.02) medN = 0.02
        if (medN > 0.98) medN = 0.98
        var gamma = ln(p.targetMid) / ln(medN)
        if (gamma < 0.45) gamma = 0.45
        if (gamma > 1.1) gamma = 1.1

        val lut = IntArray(256)
        for (v in 0..255) {
            var x = (v - lo) / range
            if (x < 0.0) x = 0.0
            if (x > 1.0) x = 1.0
            var y = x.pow(gamma)
            val s = y * y * (3.0 - 2.0 * y)
            val c = p.contrast.toDouble()
            y = y * (1.0 - c) + s * c
            lut[v] = cl((y * 255.0 + 0.5).toInt())
        }

        val sat = p.saturation
        for (i in 0 until n) {
            val c = px[i]
            var r = lut[(c shr 16) and 255]
            var g = lut[(c shr 8) and 255]
            var b = lut[c and 255]
            val l = (r * 77 + g * 150 + b * 29) shr 8
            r = cl((l + (r - l) * sat).toInt())
            g = cl((l + (g - l) * sat).toInt())
            b = cl((l + (b - l) * sat).toInt())
            px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        // penajaman halus (unsharp mask pada luma, blur 3x3)
        val lum = ByteArray(n)
        for (i in 0 until n) {
            val c = px[i]
            lum[i] = ((((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8).toByte()
        }
        val amt = p.sharpen
        for (y in 1 until h - 1) {
            val r0 = (y - 1) * w
            val r1 = y * w
            val r2 = (y + 1) * w
            for (x in 1 until w - 1) {
                val s = (lum[r0 + x - 1].toInt() and 255) + (lum[r0 + x].toInt() and 255) + (lum[r0 + x + 1].toInt() and 255) +
                        (lum[r1 + x - 1].toInt() and 255) + (lum[r1 + x].toInt() and 255) + (lum[r1 + x + 1].toInt() and 255) +
                        (lum[r2 + x - 1].toInt() and 255) + (lum[r2 + x].toInt() and 255) + (lum[r2 + x + 1].toInt() and 255)
                val l = lum[r1 + x].toInt() and 255
                val d = ((l * 9 - s) * amt / 9f).toInt()
                if (d > 1 || d < -1) {
                    val c = px[r1 + x]
                    val r = cl(((c shr 16) and 255) + d)
                    val g = cl(((c shr 8) and 255) + d)
                    val b = cl((c and 255) + d)
                    px[r1 + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
    }
}
