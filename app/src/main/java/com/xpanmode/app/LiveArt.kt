package com.xpanmode.app

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Live Art: ảnh động như Live Photo. Khi bật, app thêm một luồng YUV nhỏ vào phiên xem trước của camera và liên tục giữ ~1,5s khung hình
 * THẬT gần nhất (đã cắt đúng khung 65:24 + zoom như ảnh chụp). Bấm chụp thì giữ thêm ~1,5s nữa. Sau khi ảnh tĩnh đã xử lí và lưu xong,
 * màu các khung video được KHỚP THEO ẢNH TĨNH (khớp histogram từng kênh: luồng xem trước của camera thường lệch màu so với JPEG, vd. giấy trắng
 * ám xanh lục lam), mã hoá MP4 H.264 ~3s với dấu thời gian thật rồi NHÚNG vào chính JPEG theo định dạng Motion Photo
 * (XMP Google: MotionPhoto / MicroVideo, MP4 nối cuối tệp). Chỉ áp dụng cho ảnh thường (không HQ / UP / thiếu sáng / phơi sáng lâu).
 */
object LiveArt {
    const val FPS = 30
    const val BEFORE_MS = 1500L
    const val AFTER_MS = 1500L
    private const val OUT_W = 960
    private const val MAX_FRAMES = 70

    /** Lý do Live Art không ghép được vào ảnh lần gần nhất (null = ổn). MainActivity hiện lên cho người dùng để biết máy nào lỗi ở đâu. */
    @Volatile var lastError: String? = null

    class Frame(val bmp: Bitmap, val t: Long, val rot: Int)

    /** Một đoạn clip đang ghi; [frames] có sau ~AFTER_MS kể từ lúc bấm chụp. */
    class Clip(val rotation: Int) {
        /** Thời điểm bấm chụp trên trục thời gian của khung hình camera (µs). */
        @Volatile var shutterT = 0L
        @Volatile var frames: List<Frame>? = null
        val ready = CountDownLatch(1)
        fun await(timeoutMs: Long): List<Frame>? {
            try { ready.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
            return frames
        }
    }

    /**
     * Vòng đệm khung hình: [onFrame] được gọi từ luồng ImageReader của camera cho mỗi khung YUV; chỉ lấy ~FPS khung/giây, đổi sang
     * bitmap nhỏ đã cắt khung. [active] cho biết Live Art có đang hoạt động không; [rotationNow] là góc xoay ảnh hiện tại.
     */
    class Recorder(private val active: () -> Boolean, private val rotationNow: () -> Int) {
        private val lock = Any()
        private val ring = ArrayList<Frame>()
        private var clip: Clip? = null
        private var collectUntil = 0L
        private var lastT = 0L          // dấu thời gian cảm biến (µs) của khung gần nhất được nhận vào vòng đệm
        private var lastTs = 0L          // dấu thời gian cảm biến (µs) của khung YUV mới nhất camera trả về
        private var lastArr = 0L         // lúc app nhận khung đó (uptimeMillis)
        private var yBuf = ByteArray(0)
        private var uBuf = ByteArray(0)
        private var vBuf = ByteArray(0)

        fun reset() {
            synchronized(lock) {
                clearRing()
                clip?.let { it.ready.countDown() }
                clip = null
            }
        }

        private fun clearRing() {
            for (f in ring) try { f.bmp.recycle() } catch (_: Throwable) {}
            ring.clear()
        }

        /** Bấm chụp: trả về clip sẽ có khung hình sau ~1,5s; null nếu Live Art không hoạt động / chưa có khung / đang ghi clip trước. */
        fun shutter(rotation: Int): Clip? = synchronized(lock) {
            if (clip != null || ring.isEmpty() || !active()) return@synchronized null
            val c = Clip(rotation)
            // đổi "bây giờ" sang trục thời gian của camera: dấu thời gian khung mới nhất + thời gian đã trôi từ lúc nhận nó
            val now = lastTs + (SystemClock.uptimeMillis() - lastArr) * 1000L
            c.shutterT = now
            clip = c
            collectUntil = now + AFTER_MS * 1000L
            c
        }

        fun onFrame(img: Image, zoom: Float) {
            if (!active()) {
                synchronized(lock) { if (clip == null && ring.isNotEmpty()) clearRing() }
                return
            }
            // dùng dấu thời gian CẢM BIẾN (đều đặn) thay vì lúc app nhận khung (lệch vài ms) -> nhịp khung video đều, không giật
            val now = img.timestamp / 1000L
            lastTs = now
            lastArr = SystemClock.uptimeMillis()
            if (now - lastT < 1_000_000L / FPS - 12_000L) return
            lastT = now
            val rot = rotationNow()
            val bmp = toBitmap(img, zoom, rot) ?: return
            synchronized(lock) {
                ring.add(Frame(bmp, now, rot))
                val c = clip
                if (c == null) {
                    val limit = now - (BEFORE_MS + 250L) * 1000L
                    while (ring.isNotEmpty() && (ring[0].t < limit || ring.size > MAX_FRAMES)) ring.removeAt(0).bmp.recycle()
                } else if (now >= collectUntil || ring.size > MAX_FRAMES + 60) {
                    val from = c.shutterT - BEFORE_MS * 1000L
                    val sel = ArrayList<Frame>()
                    for (f in ring) if (f.t >= from && f.rot == c.rotation) sel.add(f) else f.bmp.recycle()
                    ring.clear()
                    clip = null
                    c.frames = if (sel.size >= 4) sel else { sel.forEach { it.bmp.recycle() }; null }
                    c.ready.countDown()
                }
            }
        }

        /** Cắt YUV theo cùng cách cắt của ảnh chụp (giữa khung, tỉ lệ 65:24 / 24:65 theo góc xoay, chia zoom), thu nhỏ về ~OUT_W, sang ARGB. */
        private fun toBitmap(img: Image, zoom: Float, rot: Int): Bitmap? {
            val w = img.width
            val h = img.height
            val pl = img.planes
            if (pl.size < 3 || w < 64 || h < 64) return null
            val aspect = Body.ratio   // dải 65:24 theo cạnh dài cảm biến; rot chỉ dùng để xoay khi dựng video
            val z = max(zoom, 1f)
            var cw = w / z
            var ch = cw / aspect
            if (ch > h / z) { ch = h / z; cw = ch * aspect }
            val cl = ((w - cw) / 2f).toInt().coerceAtLeast(0)
            val ct = ((h - ch) / 2f).toInt().coerceAtLeast(0)
            var dw: Int
            var dh: Int
            if (cw >= ch) { dw = min(OUT_W, cw.toInt()); dh = (dw * ch / cw).toInt() }
            else { dh = min(OUT_W, ch.toInt()); dw = (dh * cw / ch).toInt() }
            dw = dw and 1.inv()
            dh = dh and 1.inv()
            if (dw < 32 || dh < 32) return null
            val yp = pl[0]
            val up = pl[1]
            val vp = pl[2]
            yBuf = fill(yBuf, yp.buffer)
            uBuf = fill(uBuf, up.buffer)
            vBuf = fill(vBuf, vp.buffer)
            val rsY = yp.rowStride
            val rsC = up.rowStride
            val psC = up.pixelStride
            val px = IntArray(dw * dh)
            val sx = cw / dw
            val sy = ch / dh
            for (y in 0 until dh) {
                val yy = min(h - 1, ct + ((y + 0.5f) * sy).toInt())
                val rowY = yy * rsY
                val rowC = (yy shr 1) * rsC
                for (x in 0 until dw) {
                    val xx = min(w - 1, cl + ((x + 0.5f) * sx).toInt())
                    val yv = yBuf[rowY + xx].toInt() and 255
                    val ci = rowC + (xx shr 1) * psC
                    val u = (uBuf[ci].toInt() and 255) - 128
                    val v = (vBuf[ci].toInt() and 255) - 128
                    var r = yv + ((1436 * v) shr 10)
                    var g = yv - ((352 * u + 731 * v) shr 10)
                    var b = yv + ((1814 * u) shr 10)
                    if (r < 0) r = 0 else if (r > 255) r = 255
                    if (g < 0) g = 0 else if (g > 255) g = 255
                    if (b < 0) b = 0 else if (b > 255) b = 255
                    px[y * dw + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            val bmp = Bitmap.createBitmap(dw, dh, Bitmap.Config.RGB_565)     // 2 byte/điểm: ~80 khung vẫn nhẹ
            bmp.setPixels(px, 0, dw, 0, 0, dw, dh)
            return bmp
        }

        private fun fill(dst: ByteArray, src: java.nio.ByteBuffer): ByteArray {
            val n = src.remaining()
            val d = if (dst.size >= n) dst else ByteArray(n)
            src.get(d, 0, n)
            return d
        }
    }

    // ---------------- nhúng vào ảnh đã lưu ----------------

    private class Prepared(val w: Int, val h: Int, val data: Array<ByteArray>)

    /**
     * Khớp màu video theo ảnh tĩnh (CHỈ phần ảnh, không tính khung), dựng khung + watermark quanh từng khung video bằng đúng hàm dựng khung của ảnh
     * tĩnh, mã hoá MP4 rồi nhúng vào JPEG ở [uri] (Motion Photo). Lỗi thì giữ nguyên ảnh tĩnh.
     * [ref] = ảnh tĩnh đã xử lí, chưa khung (thu nhỏ); [framer] = hàm dựng khung (null = ảnh không khung).
     */
    fun embed(ctx: Context, uri: Uri, clip: Clip, ref: Bitmap?, framer: ((Bitmap) -> Bitmap)?) {
        lastError = null
        val frames = clip.await(8_000)
        if (frames == null || frames.size < 2) {
            lastError = "không thu đủ khung hình cho clip"
            try { ref?.recycle() } catch (_: Throwable) {}
            return
        }
        var mp4: File? = null
        try {
            val lut = try { buildLut(ctx, uri, ref, frames, clip.shutterT) } catch (_: Throwable) { identityLut() }
            val prep = prepare(frames, lut, clip.rotation, framer) ?: run { lastError = "dựng khung hình video lỗi"; return }
            val t0 = frames[0].t
            val ts = LongArray(frames.size) { frames[it].t - t0 }
            mp4 = File.createTempFile("liveart_", ".mp4", ctx.cacheDir)
            if (!encode(prep, ts, mp4)) { if (lastError == null) lastError = "máy không mã hoá được video H.264"; return }
            val cr = ctx.contentResolver
            val jpg = cr.openInputStream(uri)?.use { it.readBytes() } ?: run { lastError = "không đọc lại được ảnh để ghép"; return }
            val video = mp4.readBytes()
            val stillUs = max(0L, clip.shutterT - t0)
            val merged = buildMotionPhoto(jpg, video, stillUs) ?: run { lastError = "không ghép được Motion Photo (JPEG lạ hoặc XMP quá lớn)"; return }
            writeBack(cr, uri, merged)
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message ?: "?"}"
        } finally {
            frames.forEach { try { it.bmp.recycle() } catch (_: Throwable) {} }
            try { ref?.recycle() } catch (_: Throwable) {}
            mp4?.delete()
        }
    }

    /**
     * Ghi đè ảnh bằng bản đã nhúng video. Ảnh tĩnh đã được MediaStore quét lúc lưu (IS_PENDING = 0) nên nếu cứ ghi đè lặng lẽ thì
     * MediaProvider và thư viện ảnh của nhiều hãng (OnePlus, iQOO/vivo, Xiaomi...) vẫn nhớ "đây là ảnh thường" (kích thước, định dạng đặc biệt Motion Photo
     * lưu trong cơ sở dữ liệu) và không hiện Live. Đặt lại IS_PENDING = 1 trước khi ghi rồi về 0 sau khi ghi để buộc quét lại tệp mới.
     */
    private fun writeBack(cr: ContentResolver, uri: Uri, data: ByteArray) {
        var pending = false
        try {
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }, null, null)
            pending = true
        } catch (_: Throwable) {}
        try {
            val os = cr.openOutputStream(uri, "wt") ?: throw IOException("không mở được ảnh để ghi")
            os.use { it.write(data) }
        } finally {
            val done = ContentValues().apply {
                if (pending) put(MediaStore.MediaColumns.IS_PENDING, 0)
                put(MediaStore.MediaColumns.SIZE, data.size.toLong())
                put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
            }
            try { cr.update(uri, done, null, null) } catch (_: Throwable) {
                try { cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) } catch (_: Throwable) {}
            }
        }
    }

    private fun identityLut(): Array<IntArray> = Array(3) { IntArray(256) { it } }

    /**
     * Khớp histogram từng kênh: khung gần lúc bấm chụp (±1) -> phần ẢNH của ảnh tĩnh (ảnh tham chiếu chưa khung). Cho ra bảng tra LUT 3×256.
     * Không cần căn thẳng hàng hai ảnh; làm trơn LUT để tránh sọc màu. (Nếu tính cả viền nhoè của khung ảnh, màu video bị lệch / nhạt.)
     */
    private fun buildLut(ctx: Context, uri: Uri, ref: Bitmap?, frames: List<Frame>, shutterT: Long): Array<IntArray> {
        var still: Bitmap? = null
        var own = false
        if (ref != null && !ref.isRecycled) {
            still = ref
        } else {
            val cr = ctx.contentResolver
            val bo = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bo) }
            if (bo.outWidth <= 0) return identityLut()
            var ss = 1
            while (bo.outWidth / ss > 800) ss *= 2
            still = cr.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = ss; inPreferredConfig = Bitmap.Config.ARGB_8888 })
            } ?: return identityLut()
            own = true
        }
        val hs = Array(3) { LongArray(256) }
        val hf = Array(3) { LongArray(256) }
        accumulate(still!!, hs)
        if (own) still.recycle()
        var nearest = 0
        var best = Long.MAX_VALUE
        for (i in frames.indices) {
            val d = abs(frames[i].t - shutterT)
            if (d < best) { best = d; nearest = i }
        }
        for (i in max(0, nearest - 1)..min(frames.size - 1, nearest + 1)) accumulate(frames[i].bmp, hf)
        val lut = Array(3) { IntArray(256) }
        for (c in 0 until 3) {
            val cs = cdf(hs[c])
            val cf = cdf(hf[c])
            var u = 0
            val raw = IntArray(256)
            for (v in 0 until 256) {
                while (u < 255 && cs[u] < cf[v]) u++
                raw[v] = u
            }
            var prev = 0
            for (v in 0 until 256) {
                var sum = 0
                var n = 0
                for (k in -3..3) { val j = v + k; if (j in 0..255) { sum += raw[j]; n++ } }
                val o = max(prev, sum / n)
                lut[c][v] = o.coerceIn(0, 255)
                prev = lut[c][v]
            }
        }
        return lut
    }

    private fun accumulate(b: Bitmap, h: Array<LongArray>) {
        val w = b.width
        val ht = b.height
        val px = IntArray(w * ht)
        b.getPixels(px, 0, w, 0, 0, w, ht)
        for (c in px) {
            h[0][(c shr 16) and 255]++
            h[1][(c shr 8) and 255]++
            h[2][c and 255]++
        }
    }

    private fun cdf(h: LongArray): DoubleArray {
        var total = 0L
        for (v in h) total += v
        val out = DoubleArray(256)
        var acc = 0L
        for (i in 0 until 256) { acc += h[i]; out[i] = if (total > 0) acc.toDouble() / total else i / 255.0 }
        return out
    }

    /**
     * Mỗi khung: áp LUT màu -> xoay đúng chiều ảnh -> dựng khung + watermark (như ảnh tĩnh) -> I420. Làm SONG SONG trên vài luồng nên 24 khung/giây
     * vẫn xử lí nhanh. Trả về null nếu có khung lỗi.
     */
    private fun prepare(frames: List<Frame>, lut: Array<IntArray>, rotation: Int, framer: ((Bitmap) -> Bitmap)?): Prepared? {
        val n = frames.size
        val data = arrayOfNulls<ByteArray>(n)
        val next = java.util.concurrent.atomic.AtomicInteger(0)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        val dw = java.util.concurrent.atomic.AtomicInteger(0)
        val dh = java.util.concurrent.atomic.AtomicInteger(0)
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val threads = (0 until cores).map {
            Thread {
                while (!failed.get()) {
                    val k = next.getAndIncrement()
                    if (k >= n) break
                    try {
                        val src = frames[k].bmp
                        val sw = src.width
                        val sh = src.height
                        val px = IntArray(sw * sh)
                        src.getPixels(px, 0, sw, 0, 0, sw, sh)
                        for (i in px.indices) {
                            val c = px[i]
                            px[i] = (0xFF shl 24) or (lut[0][(c shr 16) and 255] shl 16) or (lut[1][(c shr 8) and 255] shl 8) or lut[2][c and 255]
                        }
                        var up = Bitmap.createBitmap(px, sw, sh, Bitmap.Config.ARGB_8888)
                        if (rotation != 0) {
                            val m = android.graphics.Matrix()
                            m.postRotate(rotation.toFloat())
                            val r = Bitmap.createBitmap(up, 0, 0, up.width, up.height, m, true)
                            up.recycle()
                            up = r
                        }
                        val framed = if (framer != null) framer(up) else up
                        if (framed !== up && !up.isRecycled) up.recycle()
                        val fw = framed.width
                        val fh = framed.height
                        val w = fw and 1.inv()
                        val h = fh and 1.inv()
                        dw.compareAndSet(0, w)
                        dh.compareAndSet(0, h)
                        if (w != dw.get() || h != dh.get()) throw IllegalStateException("khung không cùng kích thước")
                        val fp = IntArray(fw * fh)
                        framed.getPixels(fp, 0, fw, 0, 0, fw, fh)
                        framed.recycle()
                        data[k] = toI420(fp, fw, w, h)
                    } catch (_: Throwable) {
                        failed.set(true)
                    }
                }
            }.also { it.start() }
        }
        for (t in threads) try { t.join() } catch (_: InterruptedException) {}
        if (failed.get() || dw.get() < 16 || dh.get() < 16) return null
        return Prepared(dw.get(), dh.get(), Array(n) { data[it] ?: return null })
    }

    /** ARGB -> I420 (BT.601 giới hạn); chroma lấy trung bình khối 2×2. [stride] = chiều rộng thật của [fp]. */
    private fun toI420(fp: IntArray, stride: Int, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h * 3 / 2)
        val uOff = w * h
        val vOff = uOff + (w / 2) * (h / 2)
        for (y in 0 until h) {
            val o = y * stride
            for (x in 0 until w) {
                val c = fp[o + x]
                val r = (c shr 16) and 255
                val g = (c shr 8) and 255
                val b = c and 255
                out[y * w + x] = ((((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(16, 235)).toByte()
            }
        }
        for (y in 0 until h / 2) {
            for (x in 0 until w / 2) {
                val i0 = (2 * y) * stride + 2 * x
                val i1 = i0 + stride
                val c0 = fp[i0]; val c1 = fp[i0 + 1]; val c2 = fp[i1]; val c3 = fp[i1 + 1]
                val r = (((c0 shr 16) and 255) + ((c1 shr 16) and 255) + ((c2 shr 16) and 255) + ((c3 shr 16) and 255)) shr 2
                val g = (((c0 shr 8) and 255) + ((c1 shr 8) and 255) + ((c2 shr 8) and 255) + ((c3 shr 8) and 255)) shr 2
                val b = ((c0 and 255) + (c1 and 255) + (c2 and 255) + (c3 and 255)) shr 2
                val idx = y * (w / 2) + x
                out[uOff + idx] = ((((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(16, 240)).toByte()
                out[vOff + idx] = ((((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(16, 240)).toByte()
            }
        }
        return out
    }

    /** Các bộ mã hoá H.264 của máy: phần cứng trước, phần mềm (c2.android..., OMX.google...) sau để dự phòng. */
    private fun avcEncoders(): List<MediaCodecInfo> {
        val all = try { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList() } catch (_: Throwable) { emptyList() }
        return all.filter { i -> i.isEncoder && i.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
            .sortedBy { if (it.isSoftwareOnly) 1 else 0 }
    }

    /**
     * MP4 H.264: thử lần lượt từng bộ mã hoá của máy (mỗi bộ thử đủ khoá định dạng rồi bản tối giản), tự căn kích thước theo yêu cầu
     * của từng bộ (chip khác nhau đòi bội số 2 / 16 hoặc có giới hạn cỡ). Bộ nào ra được video thì dùng; hỏng hết thì ghi lý do vào [lastError].
     */
    private fun encode(prep: Prepared, ts: LongArray, out: File): Boolean {
        val list = avcEncoders()
        if (list.isEmpty()) { lastError = "máy không có bộ mã hoá H.264"; return false }
        var last = ""
        for (info in list) {
            for (lite in booleanArrayOf(false, true)) {
                try {
                    out.delete()
                    if (encodeWith(info, lite, prep, ts, out)) return true
                    last = "${info.name}: không ra video"
                } catch (t: Throwable) {
                    last = "${info.name}: ${t.javaClass.simpleName} ${t.message ?: ""}".trim()
                }
            }
        }
        lastError = "mã hoá video lỗi (${last.take(140)})"
        return false
    }

    /** Đổi kích thước ảnh I420 (cắt mép nếu chỉ lệch vài điểm ảnh, ngược lại thu nhỏ). [nw], [nh] phải chẵn. */
    private fun resizeI420(src: ByteArray, w: Int, h: Int, nw: Int, nh: Int): ByteArray {
        val out = ByteArray(nw * nh * 3 / 2)
        val crop = w - nw in 0..31 && h - nh in 0..31
        for (y in 0 until nh) {
            val sy = if (crop) y else y * h / nh
            for (x in 0 until nw) out[y * nw + x] = src[sy * w + (if (crop) x else x * w / nw)]
        }
        val cw = w / 2; val ch = h / 2; val ncw = nw / 2; val nch = nh / 2
        for (p in 0..1) {
            val so = w * h + p * cw * ch
            val d0 = nw * nh + p * ncw * nch
            for (y in 0 until nch) {
                val sy = if (crop) y else y * ch / nch
                for (x in 0 until ncw) out[d0 + y * ncw + x] = src[so + sy * cw + (if (crop) x else x * cw / ncw)]
            }
        }
        return out
    }

    /** Mã hoá bằng đúng một bộ mã hoá [info]. [lite] = bỏ các khoá tuỳ chọn (màu BT.601...) cho những chip khó tính. */
    private fun encodeWith(info: MediaCodecInfo, lite: Boolean, prep: Prepared, ts: LongArray, out: File): Boolean {
        val cap = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val vc = cap.videoCapabilities
        var w = prep.w
        var h = prep.h
        var data = prep.data
        val wa = max(2, vc.widthAlignment)
        val ha = max(2, vc.heightAlignment)
        var tw = (w / wa * wa).coerceAtLeast(wa)
        var th = (h / ha * ha).coerceAtLeast(ha)
        var guard = 0
        var sc = 1.0
        while (!vc.isSizeSupported(tw, th) && guard++ < 14) {
            sc *= 0.85
            tw = ((prep.w * sc).toInt() / wa * wa).coerceAtLeast(wa)
            th = ((prep.h * sc).toInt() / ha * ha).coerceAtLeast(ha)
        }
        if (!vc.isSizeSupported(tw, th)) throw IllegalStateException("không hỗ trợ cỡ ${prep.w}x${prep.h}")
        if (tw != w || th != h) {
            val src = prep.data
            val sw = w
            val sh = h
            data = Array(src.size) { resizeI420(src[it], sw, sh, tw, th) }
            w = tw
            h = th
        }
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        val wantBr = (w * h * FPS * 0.14).toInt().coerceIn(3_000_000, 12_000_000)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, try { vc.bitrateRange.clamp(wantBr) } catch (_: Throwable) { wantBr })
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        if (!lite && Build.VERSION.SDK_INT >= 24) {
            fmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC)
            fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            fmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        val enc = MediaCodec.createByCodecName(info.name)
        var muxer: MediaMuxer? = null
        var ok = false
        try {
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            val mux = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mux
            var track = -1
            var started = false
            val binfo = MediaCodec.BufferInfo()

            fun drain(end: Boolean) {
                var tries = 0
                while (true) {
                    val i = enc.dequeueOutputBuffer(binfo, if (end) 10_000L else 0L)
                    if (i == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!end) return
                        if (++tries > 300) return
                    } else if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = mux.addTrack(enc.outputFormat)
                        mux.start()
                        started = true
                    } else if (i >= 0) {
                        val buf = enc.getOutputBuffer(i)
                        if (binfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) binfo.size = 0
                        if (binfo.size > 0 && started && buf != null) {
                            buf.position(binfo.offset)
                            buf.limit(binfo.offset + binfo.size)
                            mux.writeSampleData(track, buf, binfo)
                        }
                        enc.releaseOutputBuffer(i, false)
                        if (binfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }

            var lastPts = 0L
            for (k in data.indices) {
                var idx = -1
                var tries = 0
                while (idx < 0) {
                    idx = enc.dequeueInputBuffer(10_000L)
                    drain(false)
                    if (idx < 0 && ++tries > 300) return false
                }
                val img = enc.getInputImage(idx) ?: return false
                putI420(img, data[k], w, h)
                lastPts = ts[k]
                enc.queueInputBuffer(idx, 0, w * h * 3 / 2, lastPts, 0)
                drain(false)
            }
            var idx = -1
            var tries = 0
            while (idx < 0) {
                idx = enc.dequeueInputBuffer(10_000L)
                if (idx < 0 && ++tries > 300) return false
            }
            enc.queueInputBuffer(idx, 0, 0, lastPts + 1_000_000L / FPS, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
            if (started) { mux.stop(); ok = true }
        } finally {
            try { enc.stop() } catch (_: Throwable) {}
            try { enc.release() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
        }
        return ok
    }

    /** Chép I420 vào các mặt phẳng của Image đầu vào bộ mã hoá (tôn trọng rowStride / pixelStride). */
    private fun putI420(img: Image, d: ByteArray, w: Int, h: Int) {
        val pl = img.planes
        val yb = pl[0].buffer
        val rsY = pl[0].rowStride
        for (y in 0 until h) { yb.position(y * rsY); yb.put(d, y * w, w) }
        val cw = w / 2
        val ch = h / 2
        var off = w * h
        for (p in 1..2) {
            val b = pl[p].buffer
            val rs = pl[p].rowStride
            val ps = pl[p].pixelStride
            for (y in 0 until ch) {
                if (ps == 1) { b.position(y * rs); b.put(d, off + y * cw, cw) }
                else for (x in 0 until cw) b.put(y * rs + x * ps, d[off + y * cw + x])
            }
            off += cw * ch
        }
    }

    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)

    /** Ghép JPEG + XMP Motion Photo (cả khai báo v1 "MicroVideo" lẫn v2 "Container:Directory") + MP4 nối cuối. */
    fun buildMotionPhoto(jpg: ByteArray, mp4: ByteArray, stillUs: Long): ByteArray? {
        if (jpg.size < 4 || (jpg[0].toInt() and 255) != 0xFF || (jpg[1].toInt() and 255) != 0xD8) return null
        val xml = """<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="XPAN Live Art">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
    xmlns:Container="http://ns.google.com/photos/1.0/container/"
    xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
    GCamera:MotionPhoto="1"
    GCamera:MotionPhotoVersion="1"
    GCamera:MotionPhotoPresentationTimestampUs="$stillUs"
    GCamera:MicroVideo="1"
    GCamera:MicroVideoVersion="1"
    GCamera:MicroVideoOffset="${mp4.size}"
    GCamera:MicroVideoPresentationTimestampUs="$stillUs">
   <Container:Directory>
    <rdf:Seq>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0" Item:Padding="0"/>
     </rdf:li>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="${mp4.size}" Item:Padding="0"/>
     </rdf:li>
    </rdf:Seq>
   </Container:Directory>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>""".toByteArray(Charsets.UTF_8)
        val segLen = 2 + XMP_HEADER.size + xml.size
        if (segLen > 65535) return null
        val out = ByteArrayOutputStream(jpg.size + mp4.size + xml.size + 64)
        out.write(0xFF); out.write(0xD8)
        var pos = 2
        var wrote = false
        fun writeXmp() {
            out.write(0xFF); out.write(0xE1)
            out.write(segLen shr 8); out.write(segLen and 255)
            out.write(XMP_HEADER); out.write(xml)
            wrote = true
        }
        // duyệt các đoạn đầu tệp: giữ nguyên, bỏ XMP cũ (nếu có), chèn XMP mới ngay sau APP0 / APP1(Exif)
        while (pos + 4 <= jpg.size && (jpg[pos].toInt() and 255) == 0xFF) {
            val marker = jpg[pos + 1].toInt() and 255
            if (marker == 0xDA || marker == 0xD9) break
            val len = ((jpg[pos + 2].toInt() and 255) shl 8) or (jpg[pos + 3].toInt() and 255)
            val end = pos + 2 + len
            if (len < 2 || end > jpg.size) return null
            val isXmp = marker == 0xE1 && len - 2 >= XMP_HEADER.size && regionEquals(jpg, pos + 4, XMP_HEADER)
            val isHead = marker == 0xE0 || (marker == 0xE1 && !isXmp)
            if (!isHead && !wrote) writeXmp()
            if (!isXmp) out.write(jpg, pos, end - pos)
            pos = end
        }
        if (!wrote) writeXmp()
        out.write(jpg, pos, jpg.size - pos)
        out.write(mp4)
        return out.toByteArray()
    }

    private fun regionEquals(a: ByteArray, off: Int, b: ByteArray): Boolean {
        if (off + b.size > a.size) return false
        for (i in b.indices) if (a[off + i] != b[i]) return false
        return true
    }
}
