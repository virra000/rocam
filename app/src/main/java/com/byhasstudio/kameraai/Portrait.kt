package com.byhasstudio.kameraai

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions

/** Efek potret: deteksi orang (ML Kit), lalu blur latar belakang dengan tepi halus. */
object Portrait {

    @Volatile
    var personFound = false

    fun apply(src: Bitmap): Bitmap {
        personFound = false
        val w = src.width
        val h = src.height

        val sc = 512f / maxOf(w, h)
        val sw = maxOf(1, (w * sc).toInt())
        val sh = maxOf(1, (h * sc).toInt())
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)

        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
        val segmenter = Segmentation.getClient(options)

        var mw = 0
        var mh = 0
        var maskArr: FloatArray? = null
        try {
            val result = Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)))
            mw = result.width
            mh = result.height
            val buf = result.buffer
            buf.rewind()
            val arr = FloatArray(mw * mh)
            for (i in arr.indices) arr[i] = buf.getFloat()
            maskArr = arr
        } catch (e: Exception) {
            maskArr = null
        } finally {
            segmenter.close()
            small.recycle()
        }

        val m = maskArr ?: return src
        if (mw < 2 || mh < 2) return src

        var fg = 0
        for (v in m) if (v > 0.5f) fg++
        if (fg < m.size * 0.01) return src
        personFound = true

        boxBlurF(m, mw, mh, 2)
        boxBlurF(m, mw, mh, 2)

        // latar blur: kecilkan lalu blur
        val bw = maxOf(16, w / 12)
        val bh = maxOf(16, h / 12)
        val bs = Bitmap.createScaledBitmap(src, bw, bh, true)
        val bp = IntArray(bw * bh)
        bs.getPixels(bp, 0, bw, 0, 0, bw, bh)
        bs.recycle()
        boxBlurRgb(bp, bw, bh, 2)
        boxBlurRgb(bp, bw, bh, 2)

        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)

        val bx0 = IntArray(w)
        val bxt = FloatArray(w)
        val mx0 = IntArray(w)
        val mxt = FloatArray(w)
        for (x in 0 until w) {
            var fx = (x + 0.5f) * bw / w - 0.5f
            if (fx < 0f) fx = 0f
            if (fx > bw - 1f) fx = bw - 1f
            val i0 = minOf(fx.toInt(), bw - 2)
            bx0[x] = i0
            bxt[x] = fx - i0

            var gx = (x + 0.5f) * mw / w - 0.5f
            if (gx < 0f) gx = 0f
            if (gx > mw - 1f) gx = mw - 1f
            val k0 = minOf(gx.toInt(), mw - 2)
            mx0[x] = k0
            mxt[x] = gx - k0
        }

        for (y in 0 until h) {
            var fy = (y + 0.5f) * bh / h - 0.5f
            if (fy < 0f) fy = 0f
            if (fy > bh - 1f) fy = bh - 1f
            val j0 = minOf(fy.toInt(), bh - 2)
            val ty = fy - j0

            var gy = (y + 0.5f) * mh / h - 0.5f
            if (gy < 0f) gy = 0f
            if (gy > mh - 1f) gy = mh - 1f
            val l0 = minOf(gy.toInt(), mh - 2)
            val tl = gy - l0

            for (x in 0 until w) {
                val k0 = mx0[x]
                val tx = mxt[x]
                val m00 = m[l0 * mw + k0]
                val m10 = m[l0 * mw + k0 + 1]
                val m01 = m[(l0 + 1) * mw + k0]
                val m11 = m[(l0 + 1) * mw + k0 + 1]
                val mv = (m00 * (1 - tx) + m10 * tx) * (1 - tl) + (m01 * (1 - tx) + m11 * tx) * tl
                var a = (mv - 0.3f) / 0.4f
                if (a < 0f) a = 0f
                if (a > 1f) a = 1f
                a = a * a * (3f - 2f * a)
                if (a >= 0.995f) continue

                val i0 = bx0[x]
                val t2 = bxt[x]
                val c00 = bp[j0 * bw + i0]
                val c10 = bp[j0 * bw + i0 + 1]
                val c01 = bp[(j0 + 1) * bw + i0]
                val c11 = bp[(j0 + 1) * bw + i0 + 1]
                val br = bil(c00, c10, c01, c11, t2, ty, 16)
                val bg = bil(c00, c10, c01, c11, t2, ty, 8)
                val bb = bil(c00, c10, c01, c11, t2, ty, 0)

                val c = px[y * w + x]
                val r = (((c shr 16) and 255) * a + br * (1f - a)).toInt()
                val g = (((c shr 8) and 255) * a + bg * (1f - a)).toInt()
                val b = ((c and 255) * a + bb * (1f - a)).toInt()
                px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    private fun bil(c00: Int, c10: Int, c01: Int, c11: Int, tx: Float, ty: Float, shift: Int): Int {
        val a = ((c00 shr shift) and 255) * (1f - tx) + ((c10 shr shift) and 255) * tx
        val b = ((c01 shr shift) and 255) * (1f - tx) + ((c11 shr shift) and 255) * tx
        return (a * (1f - ty) + b * ty).toInt()
    }

    private fun boxBlurF(a: FloatArray, w: Int, h: Int, r: Int) {
        val tmp = FloatArray(a.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0f
                var c = 0
                for (k in -r..r) {
                    val xx = x + k
                    if (xx in 0 until w) {
                        s += a[y * w + xx]
                        c++
                    }
                }
                tmp[y * w + x] = s / c
            }
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0f
                var c = 0
                for (k in -r..r) {
                    val yy = y + k
                    if (yy in 0 until h) {
                        s += tmp[yy * w + x]
                        c++
                    }
                }
                a[y * w + x] = s / c
            }
        }
    }

    private fun boxBlurRgb(a: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(a.size)
        for (pass in 0..1) {
            val src = if (pass == 0) a else tmp
            val dst = if (pass == 0) tmp else a
            for (y in 0 until h) {
                for (x in 0 until w) {
                    var sr = 0
                    var sg = 0
                    var sb = 0
                    var c = 0
                    for (k in -r..r) {
                        val xx = if (pass == 0) x + k else x
                        val yy = if (pass == 0) y else y + k
                        if (xx in 0 until w && yy in 0 until h) {
                            val v = src[yy * w + xx]
                            sr += (v shr 16) and 255
                            sg += (v shr 8) and 255
                            sb += v and 255
                            c++
                        }
                    }
                    dst[y * w + x] = (0xFF shl 24) or ((sr / c) shl 16) or ((sg / c) shl 8) or (sb / c)
                }
            }
        }
    }
}
