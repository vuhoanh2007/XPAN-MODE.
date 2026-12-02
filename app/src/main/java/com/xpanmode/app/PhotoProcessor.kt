package com.xpanmode.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class Saved(val uri: Uri, val base: String, val thumb: Bitmap?, val big: Bitmap?, val framed: Boolean = false) {
    /** Kết quả ghép nhiều khung (HQ) để báo người dùng; null nếu không dùng HQ ghép khung. */
    var fuseMsg: String? = null
}

data class Caption(val device: String, val fl: Int, val aperture: String, val shutter: String, val iso: Int)

object PhotoProcessor {
    private const val DIR = "Pictures/Xpan-Mode"

    /** Bật để mỗi lần ghép khung xong hiện thông báo thời gian từng công đoạn (để tìm chỗ chậm). Mặc định tắt: thời gian xử lí đã hiện bằng bộ đếm giây ở vị trí nút XPAN. */
    private const val SHOW_TIMING = false
    /** Lực làm nét hai lượt cho ảnh HQ RAW (HQ thường: 1.0 và 0.7). Tăng nếu còn mềm, giảm nếu viền bị quầng. */
    /** Số tác vụ song song cho bộ ghép HQ (JPEG). Đặt 8 để dùng hết lõi, 4 để về như cũ. */
    private const val HQ_CORES = 6
    /**
     * Hệ số phóng cuối CHỈ cho chế độ UP (Ultra pixel; HQ / HQ RAW thường giữ nguyên 2×). Bộ ghép cho ra lưới 2× (≈ 8192×3024);
     * 1.5 đưa lên 3× (≈ 12288×4536, 55,8 MP). Phần phóng thêm là nội suy Lanczos + làm nét nhẹ (không thêm chi tiết thật).
     */
    private const val UP_OUT_SCALE = 1.5f
    /** Trần số điểm ảnh của ảnh UP sau khi phóng (≈ ảnh XPAN 3×: 55,8 MP). Khổ 4:3 đã 50 MP ở lưới 2× nên bỏ bước phóng 1,5× (113 MP -> hết bộ nhớ, chậm, không thêm chi tiết). */
    private const val UP_MAX_PIXELS = 58_000_000L
    /** Lực làm nét hai lượt của UP (JPEG): lượt 1 bán kính vừa, lượt 2 bán kính nhỏ. Tăng nếu zoom còn mềm, giảm nếu viền quầng/nát hạt. */
    /** Hệ số phóng cuối cho ảnh LUNA Night (2× như HQ). Đặt 1.0f để giữ kích thước ghép gốc. */
    private const val NIGHT_OUT_SCALE = 1.0f   // 1.0: không phóng. Phóng 2x không thêm chi tiết thật mà làm hạt nhiễu to gấp đôi, ảnh 32MP và xử lí chậm gấp ~4 lần
    private const val UP_SHARP1 = 2.2f
    private const val UP_SHARP2 = 0.8f
    private const val RAW_SHARP1 = 1.6f
    private const val RAW_SHARP2 = 1.2f

    /** Hiện thông báo chẩn đoán sau mỗi ảnh thiếu sáng: số khung ghép/bỏ, phơi sáng mỗi khung, ISO. Đặt false khi không cần. */
    private const val NIGHT_DEBUG = false
    /** Chữ logo cho ảnh phơi sáng lâu / thiếu sáng (gộp trong nút Night ART). */
    private const val NIGHT_ART_LOGO = "LUNA. Night Art"

    private fun sec(ms: Long) = String.format(Locale.US, "%.1f", ms / 1000.0)

    private fun timingText(tStart: Long, tMerged: Long, tRefined: Long, tCompressed: Long, raw: Boolean = false): String {
        fun ms(a: Long, b: Long) = (b - a) / 1_000_000L
        val msg = "${if (raw) "RAW" else "JPG"} ${MultiFrame.lastUsed}k: căn ${sec(MultiFrame.lastAlignMs)} ghép ${sec(MultiFrame.lastFuseMs)} nét ${sec(ms(tMerged, tRefined))} nén ${sec(ms(tRefined, tCompressed))} = ${sec(ms(tStart, tCompressed))}s"
        android.util.Log.i("XpanTiming", msg)
        return msg
    }

    private fun orientTag(rot: Int) = when (rot) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    fun defaultDeviceName(): String {
        val man = Build.MANUFACTURER ?: ""
        val model = Build.MODEL ?: ""
        return if (model.startsWith(man, ignoreCase = true)) model else "${man.uppercase(Locale.US)} $model"
    }

    /**
     * Cắt khung 65:24 từ ảnh gốc độ phân giải tối đa (chỉ giải mã đúng vùng cần), áp bộ lọc,
     * lưu JPEG chất lượng 100 kèm EXIF đầy đủ vào Pictures/Xpan-Mode.
     */
    fun errText(t: Throwable): String {
        val top = t.stackTrace.firstOrNull()
        return "${t.javaClass.simpleName}: ${t.message ?: "(không có mô tả)"}" +
            (if (top != null) " @${top.fileName}:${top.lineNumber}" else "")
    }

    fun process(ctx: Context, shot: CameraController.ShotResult, filter: XpanFilter, prefs: Prefs, progress: ((Int) -> Unit)? = null): Saved {
        liveTL.remove()
        val saved = processCore(ctx, shot, filter, prefs, progress)
        // Live Art: nhúng clip vào JPEG vừa lưu (Motion Photo); lỗi thì ảnh tĩnh vẫn nguyên vẹn
        shot.live?.let { clip ->
            val hint = liveTL.get()
            val cap = hint?.cap
            val style = hint?.style ?: 0
            val framer: ((Bitmap) -> Bitmap)? =
                if (saved.framed && cap != null) { photo -> frameBitmap(ctx, photo, cap, style) } else null
            try { LiveArt.embed(ctx, saved.uri, clip, hint?.ref, framer) } catch (t: Throwable) { LiveArt.lastError = errText(t); try { hint?.ref?.recycle() } catch (_: Throwable) {} }
        }
        liveTL.remove()
        return saved
    }

    /** Dữ liệu cho Live Art, lưu theo luồng xử lí: chú thích ảnh (watermark), kiểu khung, ảnh tĩnh chưa khung (thu nhỏ) để khớp màu. */
    private class LiveHint(val cap: Caption?, val style: Int, val ref: Bitmap?)
    private val liveTL = ThreadLocal<LiveHint?>()

    /** Dựng khung + watermark quanh một ảnh (cùng hàm với ảnh tĩnh), dùng cho từng khung video của Live Art. Hàm này tự giải phóng [photo]. */
    fun frameBitmap(ctx: Context, photo: Bitmap, cap: Caption, style: Int): Bitmap = when (style) {
        1 -> composeGallery(ctx, photo, cap)
        2 -> composeStrip(photo, cap)
        3 -> composeInImage(ctx, photo, cap)
        4 -> composeLogoOnly(ctx, photo)
        5 -> composeAmbient(ctx, photo, cap)
        else -> composeClassic(photo, cap)
    }

    /** Ghép khung; hết bộ nhớ thì thử lại với 2/3 số khung (tối thiểu 3) thay vì bỏ cả mẻ và chỉ lưu 1 khung. */
    private fun mergeWithRetry(paths: List<String>, region: Rect, progress: ((Int) -> Unit)?, proc: (IntArray, Int, Int) -> Unit): Bitmap {
        var list = paths
        while (true) {
            try {
                return MultiFrame.merge(list, region, progress, proc)
            } catch (t: OutOfMemoryError) {
                System.gc()
                val next = maxOf(3, list.size * 2 / 3)
                if (next >= list.size) throw t
                list = list.take(next)
            }
        }
    }

    private fun processCore(ctx: Context, shot: CameraController.ShotResult, filter: XpanFilter, prefs: Prefs, progress: ((Int) -> Unit)? = null): Saved {
        if (shot.night != null) return processNight(ctx, shot, filter, prefs, progress)
        if (shot.longExp != null) return processLongExp(ctx, shot, filter, prefs, progress)
        val m = shot.meta
        val tStart = System.nanoTime()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val stampName = "XPAN_$stamp"

        @Suppress("DEPRECATION")
        val dec = BitmapRegionDecoder.newInstance(shot.jpeg.absolutePath, false)
            ?: throw IllegalStateException("Không đọc được ảnh gốc")
        val bw = dec.width
        val bh = dec.height
        val z = m.zoom.coerceAtLeast(1f)
        // dải 65:24 luôn nằm theo cạnh dài cảm biến (đúng khung ngắm); ảnh dọc chỉ khác góc xoay EXIF
        val aspect = Body.ratio
        var cw = bw / z
        var ch = cw / aspect
        if (ch > bh / z) { ch = bh / z; cw = ch * aspect }
        val cwi = (cw.toInt() / 2) * 2
        val chi = (ch.toInt() / 2) * 2
        val left = (bw - cwi) / 2
        val top = (bh - chi) / 2
        val region = Rect(left, top, left + cwi, top + chi)

        // số tác vụ song song của bộ ghép/làm nét: HQ RAW dùng tối đa 8 (Xiaomi 14 có 8 lõi), HQ thường 6 (trước đây 4)
        MultiFrame.coreCap = if (shot.rawIn != null) 8 else HQ_CORES
        var sample = 1
        var fused: Bitmap? = null
        val proc = filter.processor()
        // HQ ghép nhiều khung: căn chỉnh + shift-and-add lên lưới 2×; lỗi/hết bộ nhớ thì quay về một khung
        var rawFailed = false
        var rawUsed = false   // ghép thành công từ khung RAW (dùng đặt hậu tố tên tệp để so sánh HQ và HQ RAW)
        if (shot.extra.isNotEmpty()) {
            val allPaths = listOf(shot.jpeg.absolutePath) + shot.extra.map { it.absolutePath }
            var rendered: RawHq.Rendered? = null
            val rawIn = shot.rawIn
            if (rawIn != null) {
                // HQ RAW: tự dựng từng khung RAW thành ảnh (không làm nét/khử nhiễu của máy) rồi ghép như bình thường
                try {
                    rendered = RawHq.render(ctx.cacheDir, rawIn, shot.jpeg, bw, bh, region) { pct -> progress?.invoke(pct * 40 / 100) }
                } catch (t: Throwable) {
                    rendered = null
                    rawFailed = true
                }
            }
            try {
                val rr = rendered
                if (rr != null) {
                    try {
                        fused = MultiFrame.merge(rr.files.map { it.absolutePath }, Rect(0, 0, rr.w, rr.h), progress = { pct -> progress?.invoke(40 + pct * 60 / 100) }) { b, f, t -> proc(b, f, t) }
                        rawUsed = true
                    } catch (t: Throwable) {
                        // ghép từ RAW lỗi: quay về ghép các khung JPEG của máy
                        rawFailed = true
                        fused = null
                    }
                }
                if (fused == null) {
                    fused = if (shot.trail) MultiFrame.trail(allPaths, region, progress) { b, f, t -> proc(b, f, t) }
                    else mergeWithRetry(allPaths, region, progress) { b, f, t -> proc(b, f, t) }
                }
            } catch (t: Throwable) {
                fused = null
            } finally {
                rendered?.files?.forEach { try { it.delete() } catch (_: Throwable) {} }
            }
        }
        val merged = fused != null && !shot.trail
        val trailed = fused != null && shot.trail
        // hậu tố tên tệp để so sánh: _HQRAW = ghép từ RAW, _HQ = ghép từ JPEG của máy
        val base = if (rawUsed) "${stampName}_HQRAW" else if (merged) "${stampName}_${if (shot.up) (if (shot.upDeviceIsp) "UPDEV" else "UP") else "HQ"}" else stampName
        val tMerged = System.nanoTime()
        var tRefined = tMerged
        var tCompressed = tMerged
        val fuseMsg0: String? = when {
            !shot.wantFuse -> null
            trailed -> null
            shot.trail -> if (shot.extra.isEmpty()) "Vệt sáng không thành công: chỉ nhận được 1 khung — đã lưu ảnh thường" else "Vệt sáng không thành công (lỗi căn chỉnh hoặc thiếu bộ nhớ) — đã lưu ảnh 1 khung"
            merged && rawFailed -> "HQ RAW không dùng được (máy chưa cho đủ dữ liệu RAW) — đã ghép bằng ảnh JPEG"
            merged -> null   // ghép thành công thì không báo (trừ thông báo thời gian bên dưới nếu SHOW_TIMING)
            shot.extra.isEmpty() -> "Ghép không thành công: chỉ nhận được 1 khung — đã lưu ảnh thường"
            else -> "Ghép không thành công (lỗi căn chỉnh hoặc thiếu bộ nhớ) — đã lưu ảnh 1 khung"
        }
        var bmp: Bitmap
        val fz = fused
        if (fz != null) {
            bmp = fz
        } else {
            while (true) {
                try {
                    bmp = Bitmap.createBitmap(cwi / sample, chi / sample, Bitmap.Config.ARGB_8888)
                    break
                } catch (e: OutOfMemoryError) {
                    sample *= 2
                    if (sample > 8) throw e
                }
            }
        }
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = sample
        }
        // Ít dải lớn (~3) thay vì nhiều dải nhỏ: mỗi lần giải mã vùng JPEG phải đọc lại phần đầu tệp
        val rowsSrc = maxOf(512, ((chi / 3 + 255) / 256) * 256)
        var buf = IntArray(bmp.width * (rowsSrc / sample + 2))
        var y = 0
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        while (!merged && !trailed && y < chi) {
            val n = minOf(rowsSrc, chi - y)
            val strip = dec.decodeRegion(Rect(left, top + y, left + cwi, top + y + n), opts)
                ?: throw IllegalStateException("decodeRegion trả về null")
            val sw = strip.width
            val sh = strip.height
            if (buf.size < sw * sh) buf = IntArray(sw * sh)
            strip.getPixels(buf, 0, sw, 0, 0, sw, sh)
            strip.recycle()
            // lọc màu song song trên nhiều lõi CPU
            val total = sw * sh
            val chunk = (total + cores - 1) / cores
            val b = buf
            java.util.stream.IntStream.range(0, cores).parallel().forEach { k ->
                val from = k * chunk
                val to = minOf(total, from + chunk)
                if (from < to) proc(b, from, to)
            }
            val dy = y / sample
            val w2 = minOf(sw, bmp.width)
            val h2 = minOf(sh, bmp.height - dy)
            if (h2 > 0) bmp.setPixels(buf, 0, sw, 0, dy, w2, h2)
            y += n
        }
        dec.recycle()
        if (merged) {
            // ảnh ghép 2×: làm nét cạnh có chọn lọc trên độ sáng (không làm mịn -> không mờ, cổng nhiễu -> không nát hạt)
            try {
                // RAW chưa qua làm nét của máy (demosaic + ghép làm mềm nhẹ) nên cần lực làm nét mạnh hơn JPEG; ngưỡng cạnh giữ nguyên để không nát hạt
                // UP: làm nét mạnh hơn (đo trên mô phỏng: làm nét ở 2× rồi phóng 3× tốt ngang làm nét trên ảnh 3×, mà không tốn thêm bộ nhớ)
                val r = if (shot.up) MultiFrame.refine(bmp, if (shot.upDeviceIsp) 1.0f else UP_SHARP1, 12f) else MultiFrame.refine(bmp, if (rawUsed) RAW_SHARP1 else 1.0f)
                if (r !== bmp) { bmp.recycle(); bmp = r }
                // lượt làm nét thứ hai bán kính nhỏ: lấy lại chi tiết mịn bị Gauss làm mềm nhẹ
                val r2 = MultiFrame.refine(bmp, if (shot.up) (if (shot.upDeviceIsp) 0.7f else UP_SHARP2) else if (rawUsed) RAW_SHARP2 else 0.7f, 14f, MultiFrame.K_FINE)
                if (r2 !== bmp) { bmp.recycle(); bmp = r2 }
            } catch (t: Throwable) {}
            if (filter.sharp > 0f) sharpen(bmp, filter.sharp * (if (rawUsed) 0.7f else 0.4f))
            // phóng 2× -> 3× (Lanczos-3) SAU các bước làm nét ở 2× (rẻ hơn nhiều so với làm nét trên 55,8 MP), rồi làm nét rất nhẹ lấy lại độ gắt do phóng
            // hệ số phóng bị chặn bởi trần điểm ảnh; dưới 1,1× thì không phóng (nội suy ít còn không đáng)
            val upScale = minOf(UP_OUT_SCALE, Math.sqrt(UP_MAX_PIXELS.toDouble() / (bmp.width.toLong() * bmp.height).toDouble()).toFloat())
            if (shot.up && upScale > 1.1f) {
                try {
                    val tw = (bmp.width * upScale).roundToInt()
                    val th = (bmp.height * upScale).roundToInt()
                    val up = MultiFrame.upscale(bmp, tw, th)
                    if (up !== bmp) {
                        bmp.recycle(); bmp = up
                        sharpen(bmp, 0.08f)
                    }
                } catch (t: Throwable) {}
            }
        } else {
            if (prefs.appIsp) {
                // Ảnh thường do app xử lí (máy đã tắt khử nhiễu/làm nét): khử nhiễu màu + độ sáng giữ chi tiết, rồi làm nét có chọn lọc
                try {
                    MultiFrame.denoiseChroma(bmp)
                    MultiFrame.denoiseLuma(bmp)
                    var r = MultiFrame.refine(bmp, 0.5f, 10f)
                    if (r !== bmp) { bmp.recycle(); bmp = r }
                    r = MultiFrame.refine(bmp, 0.8f, 10f, MultiFrame.K_FINE)
                    if (r !== bmp) { bmp.recycle(); bmp = r }
                } catch (t: Throwable) {}
            }
            if (filter.sharp > 0f) sharpen(bmp, filter.sharp * 0.9f)
        }
        tRefined = System.nanoTime()

        // Logo LUNA (chỉ ảnh HQ đã ghép thật): in SAU mọi bước làm nét/khử nhiễu và TRƯỚC lần nén JPEG duy nhất, ở độ phân giải gốc,
        // nên chỉ đổi điểm ảnh ngay chỗ chữ ở góc, phần còn lại của ảnh giữ nguyên từng điểm; khung dựng sau đó nhận ảnh đã có chữ nên chữ luôn nằm trong ảnh.
        if ((merged || shot.nightArt) && prefs.hqLogo) {
            try {
                val tb = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
                drawLunaLogo(tb, m.rotation, if (shot.nightArt) NIGHT_ART_LOGO else if (shot.up) "LUNA. UP" else if (rawUsed) "LUNA. RAW" else "LUNA.")
                if (tb !== bmp) { bmp.recycle(); bmp = tb }
            } catch (t: Throwable) {}
        }

        // ảnh xem trước nhỏ (đã xoay đúng chiều) lấy thẳng từ bitmap đang có, không phải giải mã lại
        val big = try { scaledUpright(bmp, 1800, m.rotation) } catch (t: Throwable) { null }
        val thumb = try { if (big != null) scaledUpright(big, 256, 0) else null } catch (t: Throwable) { null }

        // Live Art: ảnh tĩnh chưa khung (nhỏ) làm chuẩn khớp màu cho video
        val liveRef: Bitmap? = if (shot.live != null && big != null) try { scaledUpright(big, 480, 0) } catch (_: Throwable) { null } else null

        val out = File(ctx.cacheDir, "$base.jpg")
        // ảnh rất lớn (>30 MP, vd 4:3 HQ/UP): nén 95 nhanh hơn rõ rệt và nhẹ tệp, khác biệt thị giác không đáng kể
        val jq = if (bmp.width.toLong() * bmp.height > 30_000_000L) 95 else if (prefs.autoFrame) 100 else 98
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, jq, it) }
        tCompressed = System.nanoTime()
        val fuseMsg: String? = if (merged && SHOW_TIMING) timingText(tStart, tMerged, tRefined, tCompressed, rawUsed) else fuseMsg0
        val outW = bmp.width
        val outH = bmp.height
        bmp.recycle()

        writeExif(out, m, outW, outH)
        if (prefs.autoFrame) {
            // Chế độ "ảnh có khung": CHỈ lưu ảnh có khung + watermark, không lưu ảnh không khung
            val dev = prefs.deviceName.ifBlank { defaultDeviceName() }
            val ff = File(ctx.cacheDir, "${base}_frame.jpg")
            try {
                if (shot.live != null) liveTL.set(LiveHint(try { readCaption(ctx, Uri.fromFile(out), dev) } catch (_: Throwable) { null }, prefs.watermark, liveRef))
                val fb = composeFull(ctx, Uri.fromFile(out), dev, prefs.watermark)
                    ?: throw IllegalStateException("Không tạo được ảnh khung")
                try { FileOutputStream(ff).use { fb.compress(Bitmap.CompressFormat.JPEG, if (fb.width.toLong() * fb.height > 30_000_000L) 95 else 98, it) } } finally { fb.recycle() }
                val furi = saveFile(ctx, ff, "${base}_FRAME.jpg", "image/jpeg")
                return Saved(furi, base, thumb, big, true).also { it.fuseMsg = fuseMsg }
            } finally {
                ff.delete()
                out.delete()
            }
        }
        if (shot.live != null) liveTL.set(LiveHint(null, 0, liveRef))
        val uri = saveFile(ctx, out, "$base.jpg", "image/jpeg")
        out.delete()
        return Saved(uri, base, thumb, big).also { it.fuseMsg = fuseMsg }
    }

    /**
     * Phơi sáng lâu: các khung đã được cộng dồn streaming trong lúc chụp (LongExp.Session); ở đây chỉ hoàn thiện nhẹ:
     * ảnh trung bình đã sạch nhiễu nên chỉ khử nhiễu màu nhẹ + làm nét có cổng, giữ nguyên vệt sáng.
     */
    private fun processLongExp(ctx: Context, shot: CameraController.ShotResult, filter: XpanFilter, prefs: Prefs, progress: ((Int) -> Unit)?): Saved {
        val ses = shot.longExp ?: throw IllegalStateException("Thiếu phiên phơi sáng lâu")
        val m0 = shot.meta
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = "XPAN_${stamp}_LE"
        val proc = filter.processor()
        var bmp = ses.finish({ pct -> progress?.invoke(pct * 80 / 100) }) { b, f, t -> proc(b, f, t) }
        val m = CameraController.ShotMeta(
            exposureNs = m0.exposureNs * maxOf(ses.used, 1), iso = m0.iso, aperture = m0.aperture,
            focalMm = m0.focalMm, eq35 = m0.eq35, zoom = m0.zoom, rotation = m0.rotation
        )
        try {
            MultiFrame.denoiseChroma(bmp)
            progress?.invoke(88)
            var r = MultiFrame.refine(bmp, 0.6f, 14f)
            if (r !== bmp) { bmp.recycle(); bmp = r }
        } catch (t: Throwable) {}
        if (filter.sharp > 0f) sharpen(bmp, filter.sharp * 0.4f)
        progress?.invoke(96)
        // Logo LUNA. Night Art (phơi sáng lâu / thiếu sáng): in SAU mọi bước làm nét, TRƯỚC lần nén JPEG, như logo ảnh HQ
        if (prefs.hqLogo) {
            try {
                val tb = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
                drawLunaLogo(tb, m.rotation, NIGHT_ART_LOGO)
                if (tb !== bmp) { bmp.recycle(); bmp = tb }
            } catch (t: Throwable) {}
        }
        val big = try { scaledUpright(bmp, 1800, m.rotation) } catch (t: Throwable) { null }
        val thumb = try { if (big != null) scaledUpright(big, 256, 0) else null } catch (t: Throwable) { null }
        val out = File(ctx.cacheDir, "$base.jpg")
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, if (prefs.autoFrame) 100 else 98, it) }
        val outW = bmp.width
        val outH = bmp.height
        bmp.recycle()
        writeExif(out, m, outW, outH)
        if (prefs.autoFrame) {
            val dev = prefs.deviceName.ifBlank { defaultDeviceName() }
            val ff = File(ctx.cacheDir, "${base}_frame.jpg")
            try {
                val fb = composeFull(ctx, Uri.fromFile(out), dev, prefs.watermark)
                    ?: throw IllegalStateException("Không tạo được ảnh khung")
                try { FileOutputStream(ff).use { fb.compress(Bitmap.CompressFormat.JPEG, 98, it) } } finally { fb.recycle() }
                val furi = saveFile(ctx, ff, "${base}_FRAME.jpg", "image/jpeg")
                return Saved(furi, base, thumb, big, true)
            } finally {
                ff.delete()
                out.delete()
            }
        }
        val uri = saveFile(ctx, out, "$base.jpg", "image/jpeg")
        out.delete()
        return Saved(uri, base, thumb, big)
    }

    /**
     * LUNA Night: các khung đã được ghép streaming trong lúc chụp (LunaNight.Session); ở đây hoàn thiện ảnh:
     * tone mapping thiếu sáng (trong finish) -> khử nhiễu màu (2 lượt) -> khử nhiễu độ sáng mạnh hơn mức thường
     * (ảnh nâng sáng nên hạt thô hơn) -> làm nét có cổng với ngưỡng cao hơn (không khuếch đại nhiễu còn sót).
     */
    private fun processNight(ctx: Context, shot: CameraController.ShotResult, filter: XpanFilter, prefs: Prefs, progress: ((Int) -> Unit)?): Saved {
        val tP0 = SystemClock.elapsedRealtime()
        val ses = shot.night ?: throw IllegalStateException("Thiếu phiên LUNA Night")
        val m0 = shot.meta
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = "XPAN_$stamp"
        val proc = filter.processor()
        var bmp = ses.finish({ pct -> progress?.invoke(pct * 72 / 100) }) { b, f, t -> proc(b, f, t) }
        // EXIF: thời gian phơi sáng hiệu dụng = tổng các khung đã ghép
        val m = CameraController.ShotMeta(
            exposureNs = m0.exposureNs * maxOf(ses.used, 1), iso = m0.iso, aperture = m0.aperture,
            focalMm = m0.focalMm, eq35 = m0.eq35, zoom = m0.zoom, rotation = m0.rotation
        )
        progress?.invoke(74)
        val tN0 = SystemClock.elapsedRealtime()
        try {
            MultiFrame.denoiseChroma(bmp)
            MultiFrame.denoiseChroma(bmp)
            progress?.invoke(80)
            MultiFrame.denoiseLuma(bmp, 1.35f)
            progress?.invoke(86)
            // vùng tối bị nâng sáng nhiều nên hạt thô hơn: thêm một lượt khử nhiễu mạnh, chỉ trộn vào vùng tối (vùng sáng giữ nguyên chi tiết)
            denoiseShadows(bmp, 2.6f)
        } catch (t: Throwable) {}
        val tN1 = SystemClock.elapsedRealtime()
        try {
            progress?.invoke(91)
            // làm nét có cổng (ngưỡng cao): chỉ khuếch đại cạnh thật, không khuếch đại nhiễu còn sót
            var r = MultiFrame.refine(bmp, 0.9f, 14f)
            if (r !== bmp) { bmp.recycle(); bmp = r }
            r = MultiFrame.refine(bmp, 0.7f, 16f, MultiFrame.K_FINE)
            if (r !== bmp) { bmp.recycle(); bmp = r }
        } catch (t: Throwable) {}
        val tN2 = SystemClock.elapsedRealtime()
        val dbgOf: () -> String? = {
            if (NIGHT_DEBUG) {
                val ms = m0.exposureNs / 1_000_000.0
                val fl = if (ms >= 1.0) "1/${Math.round(1000.0 / ms)}s" else "${String.format(Locale.US, "%.1f", ms)}ms"
                val tot = (SystemClock.elapsedRealtime() - tP0) / 1000.0
                "LUNA Night: ghép ${ses.used} khung, bỏ ${ses.dropped} · mỗi khung $fl · ISO ${m0.iso}\n" +
                    "chờ ${ses.waitMs / 100 / 10.0}s · tone ${ses.toneMs / 100 / 10.0}s · khử nhiễu ${(tN1 - tN0) / 100 / 10.0}s · làm nét ${(tN2 - tN1) / 100 / 10.0}s · xử lí+lưu ${String.format(Locale.US, "%.1f", tot)}s"
            } else null
        }
        // đưa lên 2× số điểm ảnh như ảnh HQ: Lanczos-3 rồi làm nét có cổng ngưỡng cao (đã khử nhiễu ở 1× nên không khuếch đại nhiễu)
        if (NIGHT_OUT_SCALE > 1.001f) {
            try {
                val up = MultiFrame.upscale(bmp, (bmp.width * NIGHT_OUT_SCALE).roundToInt(), (bmp.height * NIGHT_OUT_SCALE).roundToInt())
                if (up !== bmp) {
                    bmp.recycle(); bmp = up
                    val r2 = MultiFrame.refine(bmp, 1.0f, 16f)
                    if (r2 !== bmp) { bmp.recycle(); bmp = r2 }
                }
            } catch (t: Throwable) {}
        }
        if (filter.sharp > 0f) sharpen(bmp, filter.sharp * 0.4f)
        progress?.invoke(96)

        // Logo LUNA. Night Art (phơi sáng lâu / thiếu sáng): in SAU mọi bước làm nét, TRƯỚC lần nén JPEG, như logo ảnh HQ
        if (prefs.hqLogo) {
            try {
                val tb = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
                drawLunaLogo(tb, m.rotation, NIGHT_ART_LOGO)
                if (tb !== bmp) { bmp.recycle(); bmp = tb }
            } catch (t: Throwable) {}
        }

        val big = try { scaledUpright(bmp, 1800, m.rotation) } catch (t: Throwable) { null }
        val thumb = try { if (big != null) scaledUpright(big, 256, 0) else null } catch (t: Throwable) { null }
        val out = File(ctx.cacheDir, "$base.jpg")
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, if (prefs.autoFrame) 100 else 98, it) }
        val outW = bmp.width
        val outH = bmp.height
        bmp.recycle()
        writeExif(out, m, outW, outH)
        if (prefs.autoFrame) {
            val dev = prefs.deviceName.ifBlank { defaultDeviceName() }
            val ff = File(ctx.cacheDir, "${base}_frame.jpg")
            try {
                val fb = composeFull(ctx, Uri.fromFile(out), dev, prefs.watermark)
                    ?: throw IllegalStateException("Không tạo được ảnh khung")
                try { FileOutputStream(ff).use { fb.compress(Bitmap.CompressFormat.JPEG, 98, it) } } finally { fb.recycle() }
                val furi = saveFile(ctx, ff, "${base}_FRAME.jpg", "image/jpeg")
                return Saved(furi, base, thumb, big, true).also { it.fuseMsg = dbgOf() }
            } finally {
                ff.delete()
                out.delete()
            }
        }
        val uri = saveFile(ctx, out, "$base.jpg", "image/jpeg")
        out.delete()
        return Saved(uri, base, thumb, big).also { it.fuseMsg = dbgOf() }
    }

    /**
     * Khử nhiễu mạnh cho vùng tối: chạy một lượt khử nhiễu độ sáng mạnh trên bản sao, rồi trộn vào ảnh gốc theo độ sáng điểm ảnh
     * (tối -> dùng bản mạnh, sáng -> giữ nguyên). Vùng sáng không bị mất chi tiết; vùng tối (bị nâng sáng nhiều) hết hạt.
     */
    private fun denoiseShadows(bmp: Bitmap, strength: Float) {
        val w = bmp.width
        val h = bmp.height
        val strong = bmp.copy(Bitmap.Config.ARGB_8888, true) ?: return
        try {
            MultiFrame.denoiseLuma(strong, strength)
            val sh = 32
            val strips = (h + sh - 1) / sh
            java.util.stream.IntStream.range(0, strips).parallel().forEach { si ->
                val y0 = si * sh
                val rows = minOf(sh, h - y0)
                val a = IntArray(w * rows)
                val b = IntArray(w * rows)
                synchronized(bmp) { bmp.getPixels(a, 0, w, 0, y0, w, rows) }
                strong.getPixels(b, 0, w, 0, y0, w, rows)
                for (i in a.indices) {
                    val pa = a[i]
                    val l = (299 * ((pa shr 16) and 255) + 587 * ((pa shr 8) and 255) + 114 * (pa and 255)) / 1000
                    if (l >= 150) continue
                    // 1 khi l <= 70, giảm mượt về 0 ở l = 150
                    val t = if (l <= 70) 1f else ((150 - l) / 80f)
                    val k = (t * t * (3f - 2f * t) * 256f).toInt()
                    if (k <= 0) continue
                    val pb = b[i]
                    val r = (((pa shr 16) and 255) * (256 - k) + ((pb shr 16) and 255) * k) shr 8
                    val g = (((pa shr 8) and 255) * (256 - k) + ((pb shr 8) and 255) * k) shr 8
                    val bl = ((pa and 255) * (256 - k) + (pb and 255) * k) shr 8
                    a[i] = (pa and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or bl
                }
                synchronized(bmp) { bmp.setPixels(a, 0, w, 0, y0, w, rows) }
            }
        } finally {
            strong.recycle()
        }
    }

    /** Các file phụ (ảnh gốc full-frame, DNG) – chạy sau khi ảnh chính đã xong. */
    fun extras(ctx: Context, shot: CameraController.ShotResult, saved: Saved, prefs: Prefs): String? {
        val warns = ArrayList<String>()
        if (prefs.keepOriginal && shot.night == null && shot.jpeg.exists()) {
            try { saveFile(ctx, shot.jpeg, "${saved.base}_FULL.jpg", "image/jpeg") }
            catch (t: Throwable) { warns.add("ảnh gốc: " + errText(t)) }
        }
        shot.dng?.let {
            try { saveFile(ctx, it, "${saved.base}.dng", "image/x-adobe-dng") }
            catch (t: Throwable) { warns.add("DNG: " + errText(t)) }
        }
        return if (warns.isEmpty()) null else "Đã lưu ảnh chính, nhưng lỗi " + warns.joinToString("; ")
    }

    /** Làm nét kiểu Laplace theo từng hàng (chỉ giữ 3 hàng trong bộ nhớ, không nhân đôi bitmap). */
    private fun sharpen(bmp: Bitmap, amount: Float) {
        val w = bmp.width
        val h = bmp.height
        if (w < 3 || h < 3 || amount <= 0f) return
        val k = (amount * 256f).toInt()
        var prev = IntArray(w)
        var cur = IntArray(w)
        var next = IntArray(w)
        val out = IntArray(w)
        bmp.getPixels(cur, 0, w, 0, 0, w, 1)
        System.arraycopy(cur, 0, prev, 0, w)
        bmp.getPixels(next, 0, w, 0, 1, w, 1)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val xl = if (x > 0) x - 1 else 0
                val xr = if (x < w - 1) x + 1 else x
                val c = cur[x]
                val u = prev[x]; val d = next[x]; val l = cur[xl]; val r = cur[xr]
                var rr = (c shr 16) and 255; var gg = (c shr 8) and 255; var bb = c and 255
                rr += ((4 * rr - (((u shr 16) and 255) + ((d shr 16) and 255) + ((l shr 16) and 255) + ((r shr 16) and 255))) * k) shr 8
                gg += ((4 * gg - (((u shr 8) and 255) + ((d shr 8) and 255) + ((l shr 8) and 255) + ((r shr 8) and 255))) * k) shr 8
                bb += ((4 * bb - ((u and 255) + (d and 255) + (l and 255) + (r and 255))) * k) shr 8
                out[x] = (c and 0xFF000000.toInt()) or (rr.coerceIn(0, 255) shl 16) or (gg.coerceIn(0, 255) shl 8) or bb.coerceIn(0, 255)
            }
            bmp.setPixels(out, 0, w, 0, y, w, 1)
            val t = prev; prev = cur; cur = next; next = t
            if (y + 2 < h) bmp.getPixels(next, 0, w, 0, y + 2, w, 1) else System.arraycopy(cur, 0, next, 0, w)
        }
    }

    /** In chữ LUNA ở góc trên-trái của ảnh THEO CHIỀU HIỂN THỊ (bù xoay EXIF để chữ không bị lệch góc/ngược chiều). */
    private fun drawLunaLogo(bmp: Bitmap, rotation: Int, text: String) {
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val uw = if (rotation == 90 || rotation == 270) h else w
        val cv = Canvas(bmp)
        cv.save()
        when (rotation) {
            90 -> { cv.translate(0f, h); cv.rotate(-90f) }
            180 -> { cv.translate(w, h); cv.rotate(180f) }
            270 -> { cv.translate(w, 0f); cv.rotate(90f) }
        }
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        p.textSize = uw * 0.017f
        p.letterSpacing = 0.28f
        p.color = Color.WHITE
        p.setShadowLayer(uw * 0.0016f, 0f, uw * 0.0008f, 0x66000000)
        val margin = uw * 0.022f
        cv.drawText(text, margin, margin - p.fontMetrics.ascent, p)
        cv.restore()
    }

    private fun scaledUpright(src: Bitmap, maxW: Int, rot: Int): Bitmap {
        val sw = if (src.width > maxW) maxW else src.width
        val sh = (src.height * sw.toFloat() / src.width).roundToInt().coerceAtLeast(1)
        var b = if (sw == src.width) src else Bitmap.createScaledBitmap(src, sw, sh, true)
        if (rot != 0) {
            val mat = Matrix().apply { postRotate(rot.toFloat()) }
            val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, mat, true)
            if (r !== b && b !== src) b.recycle()
            b = r
        }
        return b
    }

    private fun writeExif(f: File, m: CameraController.ShotMeta, w: Int, h: Int) {
        val ex = ExifInterface(f)
        ex.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        ex.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        if (m.aperture > 0f) ex.setAttribute(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.1f", m.aperture))
        if (m.exposureNs > 0) ex.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.6f", m.exposureNs / 1e9))
        if (m.iso > 0) ex.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, m.iso.toString())
        ex.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(m.focalMm * 1000).toInt()}/1000")
        ex.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, (m.eq35 * m.zoom).roundToInt().toString())
        ex.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date()))
        ex.setAttribute(ExifInterface.TAG_ORIENTATION, orientTag(m.rotation).toString())
        ex.setAttribute(ExifInterface.TAG_SOFTWARE, "Xpan-Mode")
        ex.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, w.toString())
        ex.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, h.toString())
        ex.saveAttributes()
    }

    fun saveFile(ctx: Context, file: File, name: String, mime: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, DIR)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Không tạo được file trong thư viện")
        val os = cr.openOutputStream(uri, "w")
            ?: cr.openFileDescriptor(uri, "w")?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }
        if (os == null) {
            cr.delete(uri, null, null)
            throw IOException("MediaStore không mở được luồng ghi cho $name")
        }
        try {
            os.use { o -> FileInputStream(file).use { it.copyTo(o) } }
        } catch (t: Throwable) {
            cr.delete(uri, null, null)
            throw t
        }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        cr.update(uri, values, null, null)
        return uri
    }

    /** Giải mã ảnh đã xoay đúng chiều theo EXIF, rộng tối đa maxW. */
    fun decodeUpright(ctx: Context, uri: Uri, maxW: Int): Bitmap? {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxW) sample *= 2
        val o = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) } ?: return null
        val ori = cr.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
        val deg = when (ori) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (deg != 0f) {
            val mat = Matrix().apply { postRotate(deg) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, mat, true)
        }
        if (bmp.width > maxW) {
            val nh = (bmp.height * maxW.toFloat() / bmp.width).roundToInt()
            bmp = Bitmap.createScaledBitmap(bmp, maxW, nh, true)
        }
        return bmp
    }

    fun readCaption(ctx: Context, uri: Uri, device: String): Caption {
        var ap = 0.0
        var exp = 0.0
        var iso = 0
        var fl = 0
        ctx.contentResolver.openInputStream(uri)?.use {
            val ex = ExifInterface(it)
            ap = ex.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
            exp = ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            iso = ex.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
            fl = ex.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0)
        }
        val sh = if (exp > 0 && exp < 1) "1/${(1.0 / exp).roundToInt()}" else String.format(Locale.US, "%.1fs", exp)
        val apS = if (ap > 0) String.format(Locale.US, "f/%.1f", ap) else "—"
        return Caption(device, fl, apS, sh, iso)
    }

    /** Ảnh có khung trắng + chữ HASSELBLAD + thông số, giống màn hình xem lại trong video mẫu. */
    /**
     * Ghép khung/dấu chìm ở ĐỘ PHÂN GIẢI GỐC của ảnh (không thu nhỏ). Trước đây ảnh bị ép về rộng tối đa 4096px: ảnh HQ 2× (~8192px)
     * bị thu nhỏ một nửa -> mất hết phần độ phân giải vừa ghép được. Thiếu bộ nhớ thì hạ dần 9216 -> 6144 -> 4096 (ảnh HQ 3× rộng ~12288px).
     */
    fun composeFull(ctx: Context, uri: Uri, device: String, style: Int = 0): Bitmap? {
        for (mw in intArrayOf(Int.MAX_VALUE, 9216, 6144, 4096)) {
            try { return compose(ctx, uri, mw, device, style) } catch (e: OutOfMemoryError) { System.gc() }
        }
        return null
    }

    fun compose(ctx: Context, uri: Uri, maxW: Int, device: String, style: Int = 0): Bitmap? {
        val photo = decodeUpright(ctx, uri, maxW) ?: return null
        val cap = readCaption(ctx, uri, device)
        return when (style) {
            1 -> composeGallery(ctx, photo, cap)
            2 -> composeStrip(photo, cap)
            3 -> composeInImage(ctx, photo, cap)
            4 -> composeLogoOnly(ctx, photo)
            5 -> composeAmbient(ctx, photo, cap)
            else -> composeClassic(photo, cap)
        }
    }

    /** Kiểu 1 "Gallery": viền trắng rộng, logo XPAN góc trên trái, tên máy dưới trái, HASSELBLAD dưới phải. */
    private fun composeGallery(ctx: Context, photo: Bitmap, cap: Caption): Bitmap {
        val pw = photo.width
        val ph = photo.height
        val m = (pw * 0.064f).toInt()
        val top = (pw * 0.125f).toInt()
        val bottom = (pw * 0.131f).toInt()
        val out = Bitmap.createBitmap(pw + 2 * m, ph + top + bottom, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        cv.drawColor(Color.WHITE)
        cv.drawBitmap(photo, m.toFloat(), top.toFloat(), null)
        photo.recycle()
        val tw = out.width.toFloat()
        val pad = tw * 0.027f
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val logo = try { BitmapFactory.decodeResource(ctx.resources, R.drawable.xpan_logo_dark) } catch (t: Throwable) { null }
        if (logo != null) {
            val lw = tw * 0.105f
            val lh = lw * logo.height / logo.width
            val cy = top * 0.34f
            cv.drawBitmap(logo, null, android.graphics.RectF(pad, cy - lh / 2f, pad + lw, cy + lh / 2f), p)
            logo.recycle()
        } else {
            p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
            p.textSize = tw * 0.03f
            p.color = 0xFF111111.toInt()
            cv.drawText(Body.name, pad, top * 0.5f, p)
        }

        val base = top + ph + bottom * 0.70f
        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        p.textSize = tw * 0.0195f
        p.color = 0xFF111111.toInt()
        p.textAlign = Paint.Align.LEFT
        cv.drawText(cap.device, pad, base, p)

        p.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
        p.textSize = tw * 0.0215f
        p.letterSpacing = 0.3f
        p.textAlign = Paint.Align.RIGHT
        cv.drawText("HASSELBLAD", tw - pad, base, p)
        return out
    }

    /** Thu nhỏ dần (mỗi lần giảm một nửa để trung bình đúng) rồi về lưới nhỏ: dùng làm màu nền mờ theo ảnh. */
    private fun ambientSeed(photo: Bitmap): Bitmap {
        var cur = photo
        while (cur.width > 256) {
            val next = Bitmap.createScaledBitmap(cur, (cur.width / 2).coerceAtLeast(1), (cur.height / 2).coerceAtLeast(1), true)
            if (cur !== photo) cur.recycle()
            cur = next
        }
        val small = Bitmap.createScaledBitmap(cur, 16, 6, true)
        if (cur !== photo) cur.recycle()
        return small
    }

    /**
     * Kiểu 5 "Nền màu ảnh": nền mờ lấy màu từ chính tấm ảnh (tối nhẹ, sáng hơn ở trên), ảnh gần tràn ngang;
     * logo HASSELBLAD giữa phía trên, tên máy đậm + dòng thông số giữa phía dưới.
     */
    private fun composeAmbient(ctx: Context, photo: Bitmap, cap: Caption): Bitmap {
        val pw = photo.width
        val ph = photo.height
        val m = (pw * 0.009f).toInt().coerceAtLeast(2)
        val top = (pw * 0.082f).toInt()
        val bottom = (pw * 0.088f).toInt()
        val ow = pw + 2 * m
        val oh = ph + top + bottom
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)

        // nền: lưới màu nhỏ phóng lên hai bậc bằng lọc song tuyến -> chuyển màu mượt như ánh sáng toả
        val seed = ambientSeed(photo)
        val mid = Bitmap.createScaledBitmap(seed, 64, 24, true)
        seed.recycle()
        val bgP = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val cm = android.graphics.ColorMatrix().apply { setSaturation(1.15f) }
        cm.postConcat(android.graphics.ColorMatrix(floatArrayOf(
            0.62f, 0f, 0f, 0f, 6f,
            0f, 0.62f, 0f, 0f, 6f,
            0f, 0f, 0.62f, 0f, 6f,
            0f, 0f, 0f, 1f, 0f)))
        bgP.colorFilter = android.graphics.ColorMatrixColorFilter(cm)
        cv.drawBitmap(mid, null, android.graphics.RectF(0f, 0f, ow.toFloat(), oh.toFloat()), bgP)
        mid.recycle()
        val ov = Paint()
        ov.shader = android.graphics.LinearGradient(0f, 0f, 0f, oh.toFloat(),
            intArrayOf(0x40FFFFFF, 0x00000000, 0x30000000), floatArrayOf(0f, 0.35f, 1f), android.graphics.Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, ow.toFloat(), oh.toFloat(), ov)

        cv.drawBitmap(photo, m.toFloat(), top.toFloat(), null)
        photo.recycle()

        val tw = ow.toFloat()
        val logo = loadLogo(ctx, R.drawable.hb_wordmark, (tw * 0.16f).toInt())
        if (logo != null) {
            drawLogoWithShadow(cv, logo, (tw - logo.width) / 2f, (top - logo.height) / 2f, tw * 0.004f)
            logo.recycle()
        }
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.textAlign = Paint.Align.CENTER
        p.color = Color.WHITE
        p.setShadowLayer(tw * 0.003f, 0f, tw * 0.0012f, 0x66000000)
        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        p.textSize = tw * 0.0135f
        val by = top + ph
        cv.drawText(cap.device, tw / 2f, by + bottom * 0.46f, p)
        val spec = "${cap.fl}mm  ${cap.aperture}  ${cap.shutter}${if (cap.shutter.endsWith("s")) "" else "s"}  ISO${cap.iso}"
        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        p.textSize = tw * 0.0082f
        p.color = 0xCCFFFFFF.toInt()
        cv.drawText(spec, tw / 2f, by + bottom * 0.72f, p)
        return out
    }

    /** Kiểu 2 "Dải thông số": ảnh tràn viền, dải trắng mỏng bên dưới: tên máy trái; HASSELBLAD + thông số phải. */
    private fun composeStrip(photo: Bitmap, cap: Caption): Bitmap {
        val pw = photo.width
        val ph = photo.height
        val strip = (pw * 0.068f).toInt()
        val out = Bitmap.createBitmap(pw, ph + strip, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        cv.drawColor(Color.WHITE)
        cv.drawBitmap(photo, 0f, 0f, null)
        photo.recycle()
        val w = pw.toFloat()
        val pad = w * 0.022f
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        p.textSize = w * 0.0155f
        p.color = 0xFF111111.toInt()
        p.textAlign = Paint.Align.LEFT
        cv.drawText(cap.device, pad, ph + strip / 2f + p.textSize * 0.35f, p)

        p.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
        p.textSize = w * 0.0105f
        p.letterSpacing = 0.25f
        p.textAlign = Paint.Align.RIGHT
        cv.drawText("HASSELBLAD", w - pad, ph + strip * 0.42f, p)

        val spec = "${cap.fl}mm  ${cap.aperture}  ${cap.shutter}${if (cap.shutter.endsWith("s")) "" else "s"}  ISO${cap.iso}"
        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        p.textSize = w * 0.0075f
        p.letterSpacing = 0f
        p.color = 0xFF444444.toInt()
        val by = ph + strip * 0.76f
        cv.drawText(spec, w - pad, by, p)
        val tx = w - pad - p.measureText(spec)
        p.color = 0xFFF47B20.toInt()
        cv.drawCircle(tx - w * 0.0085f, by - p.textSize * 0.36f, w * 0.0042f, p)
        return out
    }

    /** Nạp logo Hasselblad (trắng, nền trong suốt) rồi co về đúng chiều rộng [targetW] px. */
    private fun loadLogo(ctx: Context, resId: Int, targetW: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inScaled = false }
        val src = try { BitmapFactory.decodeResource(ctx.resources, resId, o) } catch (t: Throwable) { null } ?: return null
        val tw = targetW.coerceAtLeast(8)
        val th = (src.height * tw.toFloat() / src.width).roundToInt().coerceAtLeast(2)
        val out = Bitmap.createScaledBitmap(src, tw, th, true)
        if (out !== src) src.recycle()
        return out
    }

    /** Vẽ logo trắng kèm bóng mềm phía dưới để vẫn đọc được trên cả nền sáng lẫn tối. */
    private fun drawLogoWithShadow(cv: Canvas, logo: Bitmap, x: Float, y: Float, shadowR: Float) {
        val blur = Paint().apply { maskFilter = BlurMaskFilter(shadowR.coerceAtLeast(1f), BlurMaskFilter.Blur.NORMAL) }
        val off = IntArray(2)
        val sh = logo.extractAlpha(blur, off)
        val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB0000000.toInt() }
        cv.drawBitmap(sh, x + off[0], y + off[1] + shadowR * 0.35f, sp)
        sh.recycle()
        cv.drawBitmap(logo, x, y, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
    }

    /** Kiểu 3 "Logo + tên máy": không khung/dải nền; tên máy | logo HASSELBLAD (chữ logo thật) in ngay trong ảnh, căn giữa sát đáy. */
    private fun composeInImage(ctx: Context, photo: Bitmap, cap: Caption): Bitmap {
        val pw = photo.width
        val ph = photo.height
        val out = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        cv.drawBitmap(photo, 0f, 0f, null)
        photo.recycle()
        val w = pw.toFloat()
        val logo = loadLogo(ctx, R.drawable.hb_wordmark, (w * 0.17f).toInt())
        val tp = Paint(Paint.ANTI_ALIAS_FLAG)
        tp.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        tp.textSize = w * 0.0165f
        tp.letterSpacing = 0.1f
        tp.color = 0xF2FFFFFF.toInt()
        tp.textAlign = Paint.Align.LEFT
        tp.setShadowLayer(w * 0.004f, 0f, w * 0.0012f, 0xB0000000.toInt())
        val txt = cap.device
        val tW = tp.measureText(txt)
        val gap = w * 0.014f
        val divW = (w * 0.0016f).coerceAtLeast(2f)
        val lw = logo?.width?.toFloat() ?: 0f
        val total = tW + gap + divW + gap + lw
        val x0 = (w - total) / 2f
        val baseY = ph - w * 0.024f                 // đường đáy chữ
        val capH = tp.textSize * 0.72f              // chiều cao chữ hoa
        cv.drawText(txt, x0, baseY, tp)
        tp.clearShadowLayer()
        // vạch ngăn mảnh giữa tên máy và logo
        val dp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt(); setShadowLayer(w * 0.003f, 0f, w * 0.001f, 0xB0000000.toInt()) }
        val dx = x0 + tW + gap
        cv.drawRect(dx, baseY - capH * 1.12f, dx + divW, baseY + capH * 0.12f, dp)
        if (logo != null) {
            val ly = baseY + (capH * 0.0f) - logo.height
            drawLogoWithShadow(cv, logo, dx + divW + gap, ly, w * 0.0035f)
            logo.recycle()
        }
        return out
    }

    /** Kiểu 4 "Logo": chỉ có logo HASSELBLAD + dòng CREATE TO INSPIRE ngay trong ảnh, không mã máy, không nền. */
    private fun composeLogoOnly(ctx: Context, photo: Bitmap): Bitmap {
        val pw = photo.width
        val ph = photo.height
        val out = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        cv.drawBitmap(photo, 0f, 0f, null)
        photo.recycle()
        val w = pw.toFloat()
        val logo = loadLogo(ctx, R.drawable.hb_wordmark_tag, (w * 0.20f).toInt())
        if (logo != null) {
            val x = (w - logo.width) / 2f
            val y = ph - w * 0.022f - logo.height
            drawLogoWithShadow(cv, logo, x, y, w * 0.0038f)
            logo.recycle()
        }
        return out
    }

    /** Kiểu 0 cổ điển: HASSELBLAD giữa trên, tên máy + dòng thông số giữa dưới. */
    private fun composeClassic(photo: Bitmap, cap: Caption): Bitmap {
        val pw = photo.width
        val ph = photo.height
        val m = (pw * 0.012f).toInt()
        val top = (pw * 0.075f).toInt()
        val bottom = (pw * 0.115f).toInt()
        val out = Bitmap.createBitmap(pw + 2 * m, ph + top + bottom, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        cv.drawColor(Color.WHITE)
        cv.drawBitmap(photo, m.toFloat(), top.toFloat(), null)
        photo.recycle()
        val cx = out.width / 2f
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        p.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
        p.textSize = pw * 0.017f
        p.letterSpacing = 0.4f
        p.color = 0xFF111111.toInt()
        p.textAlign = Paint.Align.CENTER
        cv.drawText("HASSELBLAD", cx, top * 0.62f, p)

        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        p.letterSpacing = 0f
        p.textSize = pw * 0.0175f
        cv.drawText(cap.device, cx, top + ph + bottom * 0.38f, p)

        val items = listOf(
            "FL" to "${cap.fl}mm", "Aperture" to cap.aperture, "Shutter" to cap.shutter, "ISO" to cap.iso.toString()
        )
        val small = pw * 0.0095f
        p.textSize = small
        p.textAlign = Paint.Align.LEFT
        val gapIn = pw * 0.008f
        val gapOut = pw * 0.022f
        var total = 0f
        for ((a, b) in items) total += p.measureText(a) + gapIn + p.measureText(b)
        total += gapOut * (items.size - 1)
        var x = cx - total / 2f
        val y = top + ph + bottom * 0.64f
        for ((a, b) in items) {
            p.color = 0xFF8A8A8A.toInt()
            cv.drawText(a, x, y, p)
            x += p.measureText(a) + gapIn
            p.color = 0xFF222222.toInt()
            cv.drawText(b, x, y, p)
            x += p.measureText(b) + gapOut
        }
        return out
    }

    fun saveFramed(ctx: Context, uri: Uri, device: String, style: Int = 0): Uri? {
        val bmp = composeFull(ctx, uri, device, style) ?: return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val f = File(ctx.cacheDir, "frame_$stamp.jpg")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 98, it) }
        bmp.recycle()
        val res = saveFile(ctx, f, "XPAN_${stamp}_FRAME.jpg", "image/jpeg")
        f.delete()
        return res
    }
}
