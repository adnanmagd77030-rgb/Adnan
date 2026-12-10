package com.aydaroos.vdup

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import com.aydaroos.vdup.core.FrameFetcher
import com.aydaroos.vdup.core.FrameSig
import com.aydaroos.vdup.core.Frames
import com.aydaroos.vdup.core.Sampling
import com.aydaroos.vdup.core.VideoSig
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MediaItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val folder: String,
    val size: Long,
    val dateModified: Long,
    val durationMs: Long,
    val path: String? = null,      // مسار الملف إن كان خارج مكتبة الوسائط (مجلدات مخفية)
) {
    val inLibrary: Boolean get() = id >= 0
}

class Scanner(private val ctx: Context) {

    val items = HashMap<Long, MediaItem>()
    private val cacheFile = File(ctx.filesDir, "sigcache_v7.bin")
    private val cache = ConcurrentHashMap<Long, Pair<Long, VideoSig>>() // id -> (stamp, sig)
    val cancelled = AtomicBoolean(false)

    /** أرقام تشخيص تظهر بعد الفحص */
    class Diag {
        val cached = AtomicInteger(); val fast = AtomicInteger(); val slow = AtomicInteger()
        val failed = AtomicInteger(); val fewFrames = AtomicInteger()
        @Volatile var fromLibrary = 0
        @Volatile var fromFolders = 0
        @Volatile var allFiles = false
        val fastChecked = AtomicInteger(); val fastMismatch = AtomicInteger()
        @Volatile var fastOff = false
        @Volatile var firstError: String? = null
        fun error(t: Throwable) { if (firstError == null) firstError = (t.javaClass.simpleName + ": " + (t.message ?: "")).take(120) }
    }
    var diag = Diag()

    companion object {
        const val CACHE_VERSION = 7
        const val G = Frames.G
        private val CORES = Runtime.getRuntime().availableProcessors()
        /** خيوط فك الفيديو (معالج الفيديو في الهاتف محدود العدد) */
        val THREADS = CORES.coerceIn(2, 6)
        /** خيوط المقارنة: كل أنوية المعالج */
        val MATCH_THREADS = CORES.coerceIn(2, 8)
        private const val VIDEO_TIME_LIMIT_MS = 20_000L
        private const val BMP = 192
        private val VIDEO_EXT = setOf("mp4", "m4v", "3gp", "3g2", "mkv", "webm", "mov", "avi", "ts", "mts", "m2ts", "wmv", "flv", "mpg", "mpeg", "vob")
    }

    fun queryVideos(): List<MediaItem> {
        diag = Diag()
        val out = ArrayList<MediaItem>()
        val proj = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.DATA,
        )
        val base = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        ctx.contentResolver.query(base, proj, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out.add(
                    MediaItem(
                        id,
                        ContentUris.withAppendedId(base, id),
                        c.getString(1) ?: "video",
                        c.getString(2) ?: "",
                        c.getLong(3),
                        c.getLong(4),
                        c.getLong(5),
                        c.getString(6),
                    )
                )
            }
        }
        diag.fromLibrary = out.size
        // مع إذن «كل الملفات»: نمرّ على المجلدات مباشرة، فنجد ما لا تفهرسه مكتبة الوسائط
        // (مرسلات واتساب، تيليجرام، المجلدات التي فيها .nomedia)
        diag.allFiles = android.os.Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()
        if (diag.allFiles) {
            val known = HashSet<String>()
            out.forEach { m -> m.path?.let { known.add(File(it).canonicalPathSafe()) } }
            var extra = 0
            val root = android.os.Environment.getExternalStorageDirectory()
            walk(root, 0) { f ->
                val cp = f.canonicalPathSafe()
                if (cp in known) return@walk
                known.add(cp)
                val len = f.length()
                if (len < 30_000) return@walk
                out.add(MediaItem(fileId(cp), android.net.Uri.fromFile(f), f.name, f.parentFile?.name ?: "", len, f.lastModified() / 1000, 0, cp))
                extra++
            }
            diag.fromFolders = extra
        }
        items.clear()
        out.forEach { items[it.id] = it }
        return out
    }

    private fun File.canonicalPathSafe(): String = try { canonicalPath } catch (_: Throwable) { absolutePath }

    /** معرّف ثابت سالب للملفات خارج المكتبة */
    private fun fileId(path: String): Long {
        var h = -0x340d631b7bdddcdbL
        for (ch in path) { h = h xor ch.code.toLong(); h *= 0x100000001b3L }
        return -((h and Long.MAX_VALUE) or 1L)
    }

    private fun walk(dir: File, depth: Int, onVideo: (File) -> Unit) {
        if (depth > 12 || cancelled.get()) return
        val list = try { dir.listFiles() } catch (_: Throwable) { null } ?: return
        for (f in list) {
            if (f.isDirectory) {
                val n = f.name
                // Android/data و obb غير متاحة؛ Android/media فيها وسائط واتساب
                if (depth == 1 && dir.name == "Android" && n != "media") continue
                if (n == ".thumbnails" || n == ".Trash" || n.startsWith(".trashed")) continue
                walk(f, depth + 1, onVideo)
            } else {
                val ext = f.name.substringAfterLast('.', "").lowercase()
                if (ext in VIDEO_EXT && !f.name.startsWith(".trashed")) onVideo(f)
            }
        }
    }

    private fun stamp(m: MediaItem) = m.size * 31 + m.dateModified

    /** يحسب بصمات كل المقاطع (مع الاستفادة من الحفظ السابق) */
    fun signatures(list: List<MediaItem>, progress: (done: Int, total: Int) -> Unit): List<VideoSig> {
        loadCache()
        val result = ConcurrentHashMap<Long, VideoSig>()
        val todo = ArrayList<MediaItem>()
        for (m in list) {
            val c = cache[m.id]
            if (c != null && c.first == stamp(m)) { result[m.id] = c.second; diag.cached.incrementAndGet() } else todo.add(m)
        }
        // الأقصر أولاً: ينجز أكثر المقاطع بسرعة
        todo.sortBy { it.durationMs }
        val done = AtomicInteger(result.size)
        progress(done.get(), list.size)
        val pool = Executors.newFixedThreadPool(THREADS)
        for (m in todo) pool.execute {
            if (cancelled.get()) return@execute
            val s = try { compute(m) } catch (t: Throwable) { diag.error(t); null }
            if (s == null) diag.failed.incrementAndGet()
            else if (s.informative.size < 3) diag.fewFrames.incrementAndGet()
            if (s != null) {
                result[m.id] = s
                cache[m.id] = stamp(m) to s
            }
            val d = done.incrementAndGet()
            progress(d, list.size)
            if (d % 200 == 0) saveCache()
        }
        pool.shutdown()
        pool.awaitTermination(7, TimeUnit.DAYS)
        saveCache()
        return list.mapNotNull { result[it.id] }
    }

    private class Meta(val dur: Long, val w: Int, val h: Int, val rot: Int)

    private fun meta(m: MediaItem): Meta? {
        val r = MediaMetadataRetriever()
        try {
            ctx.contentResolver.openFileDescriptor(m.uri, "r")?.use { pfd -> r.setDataSource(pfd.fileDescriptor) }
                ?: return null
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: m.durationMs
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            return Meta(dur, w, h, rot)
        } finally {
            try { r.release() } catch (_: Throwable) {}
        }
    }

    private fun compute(m: MediaItem): VideoSig? {
        val mt = meta(m) ?: return null
        if (mt.dur <= 0 || mt.w <= 0 || mt.h <= 0) return null
        val rotated = mt.rot == 90 || mt.rot == 270
        val dw = if (rotated) mt.h else mt.w
        val dh = if (rotated) mt.w else mt.h
        val targets = Sampling.targets(mt.dur)

        // الطريقة السريعة (فك الإطارات المفتاحية) مع فحص صحتها بمقارنة لقطة واحدة بالطريقة العامة
        var grids: List<Pair<Long, DoubleArray>>? = null
        if (!diag.fastOff) {
            grids = try { KeyframeGrabber(m.uri, mt.rot).grab(targets) } catch (t: Throwable) { diag.error(t); null }
            if (grids != null && grids.size < minOf(3, targets.size)) grids = null
            if (grids != null && !fastLooksRight(m.uri, grids, dw, dh)) grids = null
        }
        val got: List<Pair<Long, DoubleArray>> = grids?.also { diag.fast.incrementAndGet() }
            ?: grabWithRetriever(m.uri, targets, dw, dh).also { if (it.isNotEmpty()) diag.slow.incrementAndGet() }
        if (got.isEmpty() || cancelled.get()) return null

        val crop = Frames.detectCrop(got.map { it.second })
        val aspect = dw.toDouble() / dh
        val frames = got.map { (t, g) -> Frames.signature(t, g, aspect, crop) }
        return VideoSig(m.id, mt.dur, dw, dh, m.size, frames, crop)
    }

    /** يقارن لقطة من الطريقة السريعة بنفس اللقطة من الطريقة العامة؛ يوقف السريعة إن كثر الخطأ */
    private fun fastLooksRight(uri: Uri, grids: List<Pair<Long, DoubleArray>>, dw: Int, dh: Int): Boolean {
        val n = diag.fastChecked.get()
        // بعد أول 30 مقطعاً سليماً نكتفي بفحص مقطع من كل عشرة
        if (n >= 30 && diag.fastMismatch.get() == 0 && n % 10 != 0) { diag.fastChecked.incrementAndGet(); return true }
        val (t, g) = grids[grids.size / 2]
        val r = MediaMetadataRetriever()
        try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd -> r.setDataSource(pfd.fileDescriptor) } ?: return true
            val bmp = r.getScaledFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST, BMP, BMP) ?: return true
            val ref = bitmapGrid(bmp, dw, dh); bmp.recycle()
            val a = Frames.signature(t, g, 1.0); val b = Frames.signature(t, ref, 1.0)
            val ok = Frames.ham(a.phash, b.phash) <= 14 || Frames.thumbDist(a, b) <= 0.30
            val checked = diag.fastChecked.incrementAndGet()
            if (!ok) {
                val bad = diag.fastMismatch.incrementAndGet()
                if (checked >= 8 && bad * 3 >= checked) diag.fastOff = true
            }
            return ok
        } catch (t: Throwable) {
            return true
        } finally {
            try { r.release() } catch (_: Throwable) {}
        }
    }

    /** النسخ المتطابقة تماماً: نفس الحجم ونفس بصمة أول وآخر ميغابايت */
    fun exactTwins(list: List<MediaItem>): List<List<Long>> {
        val out = ArrayList<List<Long>>()
        for ((size, same) in list.filter { it.size > 0 }.groupBy { it.size }) {
            if (same.size < 2 || cancelled.get()) continue
            val byHash = HashMap<String, MutableList<Long>>()
            for (m in same) {
                val h = try { headTailHash(m.uri, size) } catch (t: Throwable) { null } ?: continue
                byHash.getOrPut(h) { ArrayList() }.add(m.id)
            }
            byHash.values.filter { it.size >= 2 }.forEach { out.add(it) }
        }
        return out
    }

    private fun headTailHash(uri: Uri, size: Long): String? {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                val chunk = 1L shl 20
                fun read(pos: Long, len: Long) {
                    val buf = java.nio.ByteBuffer.allocate(len.toInt())
                    var p = pos
                    while (buf.hasRemaining()) { val n = ch.read(buf, p); if (n <= 0) break; p += n }
                    buf.flip(); md.update(buf)
                }
                read(0, minOf(chunk, size))
                if (size > chunk) read(maxOf(chunk, size - chunk), minOf(chunk, size - chunk))
            }
        } ?: return null
        return md.digest().joinToString("") { "%02x".format(it) } + ":" + size
    }

    /**
     * يقرأ الإطارات المفتاحية القريبة من كل هدف بفك إطار واحد فقط لكل هدف،
     * ويأخذ السطوع مباشرة من بيانات الفك (أسرع بكثير من الطريقة العامة).
     */
    private inner class KeyframeGrabber(private val uri: Uri, private val rotation: Int) {
        fun grab(targets: List<Long>): List<Pair<Long, DoubleArray>>? {
            val ex = MediaExtractor()
            var codec: MediaCodec? = null
            val start = System.currentTimeMillis()
            try {
                ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    ex.setDataSource(pfd.fileDescriptor)
                } ?: return null
                var track = -1
                var fmt: MediaFormat? = null
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) { track = i; fmt = f; break }
                }
                if (track < 0 || fmt == null) return null
                ex.selectTrack(track)
                val mime = fmt.getString(MediaFormat.KEY_MIME)!!
                fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                val c = MediaCodec.createDecoderByType(mime)
                codec = c
                c.configure(fmt, null, null, 0)
                c.start()

                val out = ArrayList<Pair<Long, DoubleArray>>()
                val seen = HashSet<Long>()
                val info = MediaCodec.BufferInfo()
                var gotAny = false
                var inputEnded = false
                for (target in targets) {
                    if (cancelled.get()) return null
                    val elapsed = System.currentTimeMillis() - start
                    if (elapsed > VIDEO_TIME_LIMIT_MS) break
                    // الإطار المفتاحي إن كان قريباً من الهدف، وإلا نفك حتى الإطار الدقيق
                    // (ما لم يكن الإطار المفتاحي السابق بعيداً جداً أو ضاق الوقت)
                    ex.seekTo(target * 1000, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    var keyUs = ex.sampleTime
                    if (keyUs < 0) continue
                    var wantUs = keyUs
                    if (kotlin.math.abs(keyUs / 1000 - target) > Sampling.SNAP_MS && elapsed < VIDEO_TIME_LIMIT_MS / 2) {
                        val closest = keyUs
                        ex.seekTo(target * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        val prev = ex.sampleTime
                        if (prev >= 0 && target * 1000 - prev <= 3_000_000) {
                            keyUs = prev; wantUs = target * 1000
                        } else {
                            ex.seekTo(closest, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        }
                    }
                    if (gotAny || inputEnded) { c.flush(); inputEnded = false }

                    var grid: DoubleArray? = null
                    var gotUs = -1L
                    var fed = 0
                    var inputDone = false
                    val tStart = System.currentTimeMillis()
                    while (grid == null && System.currentTimeMillis() - tStart < 4000) {
                        if (!inputDone) {
                            val ii = c.dequeueInputBuffer(5_000)
                            if (ii >= 0) {
                                val buf = c.getInputBuffer(ii)!!
                                val n = ex.readSampleData(buf, 0)
                                if (n < 0 || fed > 400) {
                                    c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true; inputEnded = true
                                } else {
                                    c.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                                    ex.advance()
                                    fed++
                                }
                            }
                        }
                        val oi = c.dequeueOutputBuffer(info, 5_000)
                        if (oi >= 0) {
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            val pts = info.presentationTimeUs
                            // نأخذ أول إطار يبلغ الزمن المطلوب، أو آخر إطار قبل نهاية الملف
                            if (info.size > 0 && pts >= keyUs - 1000 && (pts >= wantUs - 17_000 || eos)) {
                                val img = c.getOutputImage(oi) ?: throw IllegalStateException("no image")
                                try { grid = lumaGrid(img) } finally { img.close() }
                                gotUs = pts
                            }
                            c.releaseOutputBuffer(oi, false)
                            if (eos) { inputEnded = true; break }
                        }
                    }
                    if (grid == null) {
                        if (!gotAny) return null   // المفكك لا يعمل مع هذا الملف
                        continue
                    }
                    val tMs = gotUs / 1000
                    if (!seen.add(tMs / 40)) continue
                    gotAny = true
                    out.add(tMs to rotate(grid, rotation))
                }
                return out
            } finally {
                try { codec?.stop() } catch (_: Throwable) {}
                try { codec?.release() } catch (_: Throwable) {}
                try { ex.release() } catch (_: Throwable) {}
            }
        }

        /** شبكة سطوع 128×128 من مستوى Y، بأخذ عينات داخل كل خانة */
        private fun lumaGrid(img: android.media.Image): DoubleArray {
            val crop = img.cropRect
            val plane = img.planes[0]
            val buf = plane.buffer
            val rs = plane.rowStride
            val ps = plane.pixelStride
            val cw = crop.width(); val ch = crop.height()
            val g = DoubleArray(G * G)
            val sub = 2
            // فيديو 10 بت (HDR): كل عينة بايتان والقيمة في البايت الأعلى
            val hi = if (ps >= 2 || img.format == 54 /* YCBCR_P010 */) 1 else 0
            for (gy in 0 until G) for (gx in 0 until G) {
                var s = 0; var n = 0
                for (sy in 0 until sub) {
                    val y = crop.top + ((gy * sub + sy) * 2 + 1) * ch / (G * sub * 2)
                    for (sx in 0 until sub) {
                        val x = crop.left + ((gx * sub + sx) * 2 + 1) * cw / (G * sub * 2)
                        s += buf.get(y * rs + x * ps + hi).toInt() and 0xFF
                        n++
                    }
                }
                g[gy * G + gx] = s.toDouble() / n
            }
            return g
        }
    }

    /** تدوير الشبكة لتطابق اتجاه العرض */
    private fun rotate(g: DoubleArray, rot: Int): DoubleArray {
        if (rot != 90 && rot != 180 && rot != 270) return g
        val o = DoubleArray(G * G)
        for (y in 0 until G) for (x in 0 until G) {
            val v = g[y * G + x]
            when (rot) {
                90 -> o[x * G + (G - 1 - y)] = v
                180 -> o[(G - 1 - y) * G + (G - 1 - x)] = v
                else -> o[(G - 1 - x) * G + y] = v
            }
        }
        return o
    }

    /** الطريقة العامة البطيئة (احتياط) */
    private fun grabWithRetriever(uri: Uri, targets: List<Long>, dw: Int, dh: Int): List<Pair<Long, DoubleArray>> {
        val r = MediaMetadataRetriever()
        val ex = MediaExtractor()
        val out = ArrayList<Pair<Long, DoubleArray>>()
        try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd -> r.setDataSource(pfd.fileDescriptor) }
                ?: return out
            // أزمنة الإطارات المفتاحية الحقيقية، حتى تُحفظ اللقطة بزمنها الصحيح
            val sync = try {
                ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    ex.setDataSource(pfd.fileDescriptor)
                    var track = -1
                    for (i in 0 until ex.trackCount) {
                        if ((ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) { track = i; break }
                    }
                    if (track < 0) null else {
                        ex.selectTrack(track)
                        targets.map { t ->
                            ex.seekTo(t * 1000, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                            val s = ex.sampleTime
                            if (s < 0 || kotlin.math.abs(s / 1000 - t) > Sampling.SNAP_MS) -t - 1 else s / 1000
                        }
                    }
                }
            } catch (_: Throwable) { null }
            val seen = HashSet<Long>()
            for (i in targets.indices) {
                if (cancelled.get()) break
                // قيمة سالبة = لا إطار مفتاحي قريب، فنأخذ الإطار الدقيق
                val raw = sync?.get(i) ?: (-targets[i] - 1)
                val t = if (raw < 0) -raw - 1 else raw
                if (!seen.add(t / 40)) continue
                val opt = if (raw >= 0) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST
                val bmp = r.getScaledFrameAtTime(t * 1000, opt, BMP, BMP) ?: continue
                out.add(t to bitmapGrid(bmp, dw, dh))
                bmp.recycle()
            }
        } catch (t: Throwable) {
            diag.error(t)
        } finally {
            try { r.release() } catch (_: Throwable) {}
            try { ex.release() } catch (_: Throwable) {}
        }
        return out
    }

    /** شبكة سطوع 128×128 من صورة، مع تصحيح الاتجاه إن لم تكن الصورة مُدارة */
    private fun bitmapGrid(bmp: Bitmap, dw: Int, dh: Int): DoubleArray {
        val bw = bmp.width; val bh = bmp.height
        val px = IntArray(bw * bh)
        bmp.getPixels(px, 0, bw, 0, 0, bw, bh)
        val out = DoubleArray(G * G)
        val cnt = IntArray(G * G)
        for (y in 0 until bh) {
            val ty = y * G / bh
            for (x in 0 until bw) {
                val tx = x * G / bw
                val c = px[y * bw + x]
                out[ty * G + tx] += 0.299 * ((c shr 16) and 0xFF) + 0.587 * ((c shr 8) and 0xFF) + 0.114 * (c and 0xFF)
                cnt[ty * G + tx]++
            }
        }
        for (i in out.indices) out[i] = if (cnt[i] > 0) out[i] / cnt[i] else 0.0
        val wantPortrait = dh > dw * 1.05
        val isPortrait = bh > bw * 1.05
        val wantLandscape = dw > dh * 1.05
        val isLandscape = bw > bh * 1.05
        return if ((wantPortrait && isLandscape) || (wantLandscape && isPortrait)) rotate(out, 90) else out
    }

    /** جلب لقطة دقيقة عند التحقق من المرشحين؛ آمن مع عدة خيوط */
    inner class Fetcher : FrameFetcher {
        private val all = ArrayList<MediaMetadataRetriever>()
        private val local = ThreadLocal.withInitial { LinkedHashMap<Long, MediaMetadataRetriever>() }
        private val memo = ConcurrentHashMap<String, Any>()
        private val none = Any()

        override fun frameAt(video: VideoSig, tMs: Long): FrameSig? {
            if (cancelled.get()) return null
            val key = "${video.id}:${tMs / 40}"
            memo[key]?.let { return if (it === none) null else it as FrameSig }
            val f = try {
                val r = retriever(video.id)
                val bmp = r?.getScaledFrameAtTime(tMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST, BMP, BMP)
                if (bmp == null) null else {
                    val g = bitmapGrid(bmp, video.width, video.height)
                    bmp.recycle()
                    Frames.signature(tMs, g, video.width.toDouble() / video.height, video.crop)
                }
            } catch (t: Throwable) { null }
            memo[key] = f ?: none
            return f
        }

        private fun retriever(id: Long): MediaMetadataRetriever? {
            val open = local.get()!!
            open[id]?.let { return it }
            val m = items[id] ?: return null
            val r = MediaMetadataRetriever()
            ctx.contentResolver.openFileDescriptor(m.uri, "r")?.use { pfd -> r.setDataSource(pfd.fileDescriptor) }
                ?: return null
            open[id] = r
            synchronized(all) { all.add(r) }
            if (open.size > 4) {
                val first = open.keys.first()
                val old = open.remove(first)
                synchronized(all) { all.remove(old) }
                try { old?.release() } catch (_: Throwable) {}
            }
            return r
        }

        fun close() {
            synchronized(all) {
                all.forEach { try { it.release() } catch (_: Throwable) {} }
                all.clear()
            }
            memo.clear()
        }
    }

    // ---------------- الحفظ ----------------

    @Synchronized
    private fun saveCache() {
        try {
            val tmp = File(cacheFile.path + ".tmp")
            DataOutputStream(tmp.outputStream().buffered()).use { o ->
                o.writeInt(CACHE_VERSION)
                val snap = cache.entries.toList()
                o.writeInt(snap.size)
                for ((id, p) in snap) {
                    val s = p.second
                    o.writeLong(id); o.writeLong(p.first); o.writeLong(s.durationMs)
                    o.writeInt(s.width); o.writeInt(s.height); o.writeLong(s.sizeBytes)
                    for (k in 0 until 4) o.writeByte(s.crop[k])
                    o.writeInt(s.frames.size)
                    for (f in s.frames) {
                        o.writeLong(f.tMs); o.writeLong(f.phash); o.writeBoolean(f.informative)
                        o.writeFloat(f.aspect); o.write(f.thumb)
                    }
                }
            }
            tmp.renameTo(cacheFile)
        } catch (_: Throwable) {}
    }

    /** فحص من البداية: ينسى كل البصمات المحفوظة */
    fun clearCache() {
        cache.clear()
        cacheFile.delete()
    }

    private fun loadCache() {
        for (old in listOf("sigcache_v4.bin", "sigcache_v5.bin", "sigcache_v6.bin")) File(ctx.filesDir, old).delete()
        if (cache.isNotEmpty() || !cacheFile.exists()) return
        try {
            DataInputStream(cacheFile.inputStream().buffered()).use { i ->
                if (i.readInt() != CACHE_VERSION) return
                val n = i.readInt()
                repeat(n) {
                    val id = i.readLong(); val st = i.readLong(); val d = i.readLong()
                    val w = i.readInt(); val h = i.readInt(); val sz = i.readLong()
                    val crop = IntArray(4) { i.readUnsignedByte() }
                    val fc = i.readInt()
                    val frames = ArrayList<FrameSig>(fc)
                    repeat(fc) {
                        val t = i.readLong(); val ph = i.readLong(); val inf = i.readBoolean()
                        val asp = i.readFloat()
                        val th = ByteArray(256); i.readFully(th)
                        frames.add(FrameSig(t, ph, th, inf, asp))
                    }
                    cache[id] = st to VideoSig(id, d, w, h, sz, frames, crop)
                }
            }
        } catch (_: Throwable) { cache.clear() }
    }

    fun forget(ids: Collection<Long>) {
        ids.forEach { cache.remove(it); items.remove(it) }
        saveCache()
    }
}
