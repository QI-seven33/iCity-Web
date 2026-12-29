package com.sevan.icity

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Local image preparation for the website's photo uploader.
 *
 * The site's composer (icty.js) rejects a picked file when `file.size > 5242880` and
 * otherwise uploads the original File untouched. Mobile camera shots routinely exceed that,
 * so the shell re-encodes just those files (and formats the site never accepts, e.g. HEIC/BMP)
 * into a temp file that stays within the site's limit:
 *
 *  - keeps the original resolution whenever possible, spending the 5 MB budget on JPEG quality;
 *  - only downscales when even a low quality at full resolution would still be too large;
 *  - PNG sources stay lossless when the user keeps PNG; otherwise they convert to JPEG;
 *  - EXIF orientation is applied to the pixels and the metadata (incl. GPS) is dropped.
 */
internal object ImageCompressor {
    /** Exact threshold from the site's JS: `file.size > 5242880` is rejected. */
    const val LIMIT_BYTES = 5L * 1024 * 1024

    /** Leave a few KB of headroom so the site's own check always passes. */
    const val TARGET_BYTES = 5_150_000L

    /** 12-16 MP photos decode at full size; 50+ MP originals are sampled down to this. */
    private const val MAX_DECODE_PIXELS = 16_000_000L

    private const val MIN_QUALITY = 68
    private const val MIN_EDGE_PX = 320

    enum class OutFormat(val ext: String, val mime: String, val label: String) {
        JPEG("jpg", "image/jpeg", "JPG"),
        PNG("png", "image/png", "PNG"),
    }

    data class Source(
        val uri: Uri,
        val name: String,
        val mime: String,
        val ext: String,
        val size: Long,
        val width: Int,
        val height: Int,
        val decodable: Boolean,
    ) {
        val overLimit: Boolean get() = size > LIMIT_BYTES
        val label: String get() = formatLabel(this)
    }

    data class Output(
        val file: File,
        val format: OutFormat,
        val bytes: Long,
        val width: Int,
        val height: Int,
        val quality: Int,
    )

    private data class Encoded(
        val bytes: ByteArray,
        val quality: Int,
        val width: Int,
        val height: Int,
    )

    // Formats the website / Rails uploader safely accepts as-is when they fit under the limit.
    private val WEB_SAFE_EXTS = setOf("jpg", "jpeg", "png", "webp")
    private val IMAGE_EXTS =
        setOf(
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "tif", "tiff", "avif",
        )

    fun formatBytes(bytes: Long): String =
        when {
            bytes < 0 -> "未知"
            bytes >= 1024 * 1024 ->
                String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024 -> "${(bytes + 512) / 1024} KB"
            else -> "$bytes B"
        }

    fun formatLabel(src: Source): String {
        val raw =
            when (src.ext) {
                "jpg", "jpeg" -> "JPG"
                "" -> src.mime.substringAfter('/', "").ifEmpty { "图片" }.uppercase(Locale.ROOT)
                else -> src.ext.uppercase(Locale.ROOT)
            }
        return raw
    }

    /** True when the picked image needs the converter sheet before the site can take it. */
    fun needsWork(src: Source): Boolean {
        if (!src.decodable) return false
        // never re-encode GIF: the site uploads it fine and we would kill the animation
        if (src.ext == "gif" || src.mime == "image/gif") return false
        return src.overLimit || src.ext !in WEB_SAFE_EXTS
    }

    fun suggestedFormat(src: Source): OutFormat =
        if (src.ext == "png" || src.mime == "image/png") OutFormat.PNG else OutFormat.JPEG

    /** Deletes converter temp files left from previous sessions (older than a day). */
    fun cleanupOld(context: Context) {
        runCatching {
            val dir = File(context.cacheDir, "uploads")
            val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
            dir.listFiles()?.forEach { f -> if (f.lastModified() < cutoff) f.delete() }
        }
    }

    fun inspect(context: Context, uri: Uri): Source? {
        val resolver = context.contentResolver
        var name = ""
        var size = -1L
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni) ?: ""
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        if (size < 0) {
            runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { if (it.length >= 0) size = it.length }
            }
        }
        if (name.isBlank()) name = uri.lastPathSegment?.substringAfterLast('/') ?: "image"
        val mime = (resolver.getType(uri) ?: "").lowercase(Locale.ROOT)
        var ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isEmpty() || ext == name.lowercase(Locale.ROOT)) {
            ext =
                when (mime) {
                    "image/jpeg" -> "jpg"
                    "image/png" -> "png"
                    "image/webp" -> "webp"
                    "image/gif" -> "gif"
                    "image/bmp", "image/x-ms-bmp" -> "bmp"
                    "image/heic" -> "heic"
                    "image/heif" -> "heif"
                    "image/avif" -> "avif"
                    "image/tiff" -> "tiff"
                    else -> ""
                }
        }
        val isImage = mime.startsWith("image/") || ext in IMAGE_EXTS
        if (!isImage) return Source(uri, name, mime, ext, size, 0, 0, false)

        val bounds = readBounds(context, uri)
        val decodable = bounds != null && bounds.first > 0 && bounds.second > 0
        var w = bounds?.first ?: 0
        var h = bounds?.second ?: 0
        if (decodable && (ext == "jpg" || ext == "jpeg" || mime == "image/jpeg")) {
            val orientation = readOrientation(context, uri)
            if (orientation in SWAP_ORIENTATIONS) {
                val t = w
                w = h
                h = t
            }
        }
        return Source(uri, name, mime, ext, size, w, h, decodable)
    }

    fun thumbnail(context: Context, uri: Uri, maxPx: Int = 256): Bitmap? =
        runCatching {
            if (Build.VERSION.SDK_INT >= 28) decodeModern(context, uri, maxPx) else decodeLegacy(context, uri, maxPx)
        }.getOrNull()

    /**
     * Re-encodes [src] into a cache file under [targetBytes].
     * [onProgress] is called from the worker thread with 0..100.
     */
    fun compress(
        context: Context,
        src: Source,
        format: OutFormat,
        targetBytes: Long = TARGET_BYTES,
        onProgress: (Int) -> Unit,
    ): Output {
        onProgress(4)
        val original = decode(context, src.uri) ?: throw IOException("decode failed")
        val initialW = original.width
        val initialH = original.height
        onProgress(14)
        var tick = 0
        val ping = {
            tick++
            onProgress((18 + tick * 9).coerceAtMost(93))
        }
        var work = original
        var flattened: Bitmap? = null
        try {
            // JPEG has no alpha: paint transparent PNG/WebP pixels onto white instead of black.
            if (format == OutFormat.JPEG && original.hasAlpha() && mightHaveAlpha(src)) {
                flattened = flattenOnWhite(original)
                if (flattened != null) work = flattened
            }
            val encoded =
                when (format) {
                    OutFormat.JPEG -> compressJpeg(work, targetBytes, ping)
                    OutFormat.PNG -> compressPng(work, targetBytes, ping)
                }
            onProgress(96)
            val dir = File(context.cacheDir, "uploads").apply { mkdirs() }
            val outFile = File.createTempFile("icity_", ".${format.ext}", dir)
            FileOutputStream(outFile).use { it.write(encoded.bytes) }
            onProgress(100)
            return Output(
                file = outFile,
                format = format,
                bytes = encoded.bytes.size.toLong(),
                width = encoded.width,
                height = encoded.height,
                quality = encoded.quality,
            )
        } finally {
            runCatching { flattened?.recycle() }
            runCatching { original.recycle() }
        }
    }

    private fun mightHaveAlpha(src: Source): Boolean =
        src.ext == "png" ||
            src.ext == "webp" ||
            src.mime == "image/png" ||
            src.mime == "image/webp"

    private fun flattenOnWhite(src: Bitmap): Bitmap? =
        runCatching {
                val dst = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(dst)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(src, 0f, 0f, null)
                dst
            }
            .getOrNull()

    // ---- encoding strategies -------------------------------------------------------------

    private fun compressJpeg(first: Bitmap, target: Long, ping: () -> Unit): Encoded {
        var current = first
        var attempts = 0
        try {
            while (true) {
                var fit: ByteArray? = null
                var fitQ = 0
                var failQ = 0
                var failBytes: ByteArray? = null

                // 1) anchor at a near-original quality, preserving full resolution
                val anchor = encodeJpeg(current, 92)
                ping()
                attempts++
                if (anchor.size <= target) {
                    var best = anchor
                    var q = 92
                    // plenty of headroom: spend it on more quality while still under the limit
                    for (nextQ in intArrayOf(96, 98)) {
                        if (best.size > target * 0.80) break
                        val hi = encodeJpeg(current, nextQ)
                        ping()
                        attempts++
                        if (hi.size <= target) {
                            best = hi
                            q = nextQ
                        } else {
                            break
                        }
                    }
                    return Encoded(best, q, current.width, current.height)
                }
                failQ = 92
                failBytes = anchor

                // 2) descend coarsely, then refine once or twice between fit and fail
                for (q in intArrayOf(86, 80, 74, MIN_QUALITY)) {
                    val e = encodeJpeg(current, q)
                    ping()
                    attempts++
                    if (e.size <= target) {
                        fit = e
                        fitQ = q
                        break
                    }
                    failQ = q
                    failBytes = e
                }
                if (fit != null) {
                    var lo = fitQ
                    var hi = failQ - 1
                    var best: ByteArray = fit
                    var bestQ = fitQ
                    repeat(2) {
                        if (lo < hi) {
                            val mid = (lo + hi + 1) / 2
                            val e = encodeJpeg(current, mid)
                            ping()
                            attempts++
                            if (e.size <= target) {
                                best = e
                                bestQ = mid
                                lo = mid
                            } else hi = mid - 1
                        }
                    }
                    return Encoded(best, bestQ, current.width, current.height)
                }

                // 3) full resolution no longer fits even at MIN_QUALITY: step the resolution down
                if (attempts > 16) throw IOException("jpeg attempt limit")
                val failed = failBytes ?: anchor
                val factor = (sqrt(target.toDouble() / failed.size) * 0.98).coerceIn(0.45, 0.92)
                val next = scaleBitmap(current, factor) ?: throw IOException("cannot scale jpeg")
                if (current !== first) current.recycle()
                current = next
                if (max(current.width, current.height) < MIN_EDGE_PX) throw IOException("too small")
            }
        } finally {
            if (current !== first) runCatching { current.recycle() }
        }
    }

    private fun compressPng(first: Bitmap, target: Long, ping: () -> Unit): Encoded {
        var current = first
        var attempts = 0
        try {
            while (true) {
                val e = encodePng(current)
                ping()
                attempts++
                if (e.size <= target) return Encoded(e, 0, current.width, current.height)
                if (attempts > 8) throw IOException("png attempt limit")
                // PNG has no quality knob: the only lever is resolution
                val factor = (sqrt(target.toDouble() / e.size) * 0.97).coerceIn(0.35, 0.92)
                val next = scaleBitmap(current, factor) ?: throw IOException("cannot scale png")
                if (current !== first) current.recycle()
                current = next
                if (max(current.width, current.height) < MIN_EDGE_PX) throw IOException("too small")
            }
        } finally {
            if (current !== first) runCatching { current.recycle() }
        }
    }

    private fun encodeJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream(1024 * 1024)
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)
        return out.toByteArray()
    }

    private fun encodePng(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream(1024 * 1024)
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun scaleBitmap(src: Bitmap, factor: Double): Bitmap? {
        val w = (src.width * factor).roundToInt().coerceAtLeast(1)
        val h = (src.height * factor).roundToInt().coerceAtLeast(1)
        if (w >= src.width && h >= src.height) return null
        return runCatching { Bitmap.createScaledBitmap(src, w, h, true) }.getOrNull()
    }

    // ---- decoding -------------------------------------------------------------------------

    private fun decode(context: Context, uri: Uri): Bitmap? =
        if (Build.VERSION.SDK_INT >= 28) decodeModern(context, uri, maxPx = null)
        else decodeLegacy(context, uri, maxPx = null)

    /** API 28+: ImageDecoder applies EXIF orientation itself and handles HEIF/WebP. */
    private fun decodeModern(context: Context, uri: Uri, maxPx: Int?): Bitmap? =
        runCatching {
                val source = ImageDecoder.createSource(context.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    if (w <= 0 || h <= 0) return@decodeBitmap
                    if (maxPx != null) {
                        val longest = max(w, h)
                        if (longest > maxPx) {
                            val k = maxPx.toFloat() / longest
                            decoder.setTargetSize(
                                (w * k).roundToInt().coerceAtLeast(1),
                                (h * k).roundToInt().coerceAtLeast(1),
                            )
                        }
                    } else {
                        val pixels = w.toLong() * h.toLong()
                        if (pixels > MAX_DECODE_PIXELS) {
                            val sample =
                                ceil(sqrt(pixels.toDouble() / MAX_DECODE_PIXELS)).toInt()
                                    .coerceAtLeast(2)
                            decoder.setTargetSampleSize(sample)
                        }
                    }
                }
            }
            .getOrNull()

    /** API 26-27: BitmapFactory + manual EXIF rotation and sampling. */
    private fun decodeLegacy(context: Context, uri: Uri, maxPx: Int?): Bitmap? {
        val bounds = readBounds(context, uri) ?: return null
        var sample = 1
        if (maxPx != null) {
            val longest = max(bounds.first, bounds.second)
            while (longest / (sample * 2) >= maxPx) sample *= 2
        } else {
            var pixels = bounds.first.toLong() * bounds.second
            while (pixels / (sample.toLong() * sample) > MAX_DECODE_PIXELS) sample *= 2
        }
        val opts =
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        var bmp =
            runCatching {
                    context.contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, opts)
                    }
                }
                .getOrNull() ?: return null
        val orientation = readOrientation(context, uri)
        val matrix =
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply { postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply { postRotate(180f) }
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply { postScale(1f, -1f) }
                ExifInterface.ORIENTATION_TRANSPOSE -> Matrix().apply { postRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply { postRotate(90f) }
                ExifInterface.ORIENTATION_TRANSVERSE -> Matrix().apply { postRotate(270f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply { postRotate(270f) }
                else -> null
            }
        if (matrix != null) {
            val rotated =
                runCatching {
                        Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
                    }
                    .getOrNull()
            if (rotated != null && rotated !== bmp) {
                bmp.recycle()
                bmp = rotated
            }
        }
        return bmp
    }

    private fun readBounds(context: Context, uri: Uri): Pair<Int, Int>? =
        runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeStream(input, null, opts)
                    if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight
                    else null
                }
            }
            .getOrNull()

    private fun readOrientation(context: Context, uri: Uri): Int =
        runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    ExifInterface(input).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL,
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL
            }
            .getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private val SWAP_ORIENTATIONS =
        setOf(
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_ROTATE_270,
            ExifInterface.ORIENTATION_TRANSPOSE,
            ExifInterface.ORIENTATION_TRANSVERSE,
        )
}
