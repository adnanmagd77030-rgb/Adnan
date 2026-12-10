package com.aydaroos.vdup

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import com.aydaroos.vdup.core.FrameFetcher
import com.aydaroos.vdup.core.FrameSig
import com.aydaroos.vdup.core.Frames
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
)

class Scanner(private val ctx: Context) {

    val items = HashMap<Long, MediaItem>()
    private val cacheFile = File(ctx.filesDir, "sigcache_v4.bin")
    private val cache = ConcurrentHashMap<Long, Pair<Long, VideoSig>>() // id -> (stamp, sig)
    val cancelled = AtomicBoolean(false)

    companion object {
        const val SAMPLES = 12
    }

    fun queryVideos(): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        val proj = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.DURATION,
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
                    )
                )
            }
        }
        items.clear()
        out.forEach { items[it.id] = it }
        return out
    }

    private fun stamp(m: MediaItem) = m.size * 31 + m.dateModified

    /** يحسب بصمات كل المقاطع (مع الاستفادة من الحفظ السابق) */
    fun signatures(list: List<MediaItem>, progress: (done: Int, total: Int) -> Unit): List<VideoSig> {
        loadCache()
        val result = ConcurrentHashMap<Long, VideoSig>()
        val todo = ArrayList<MediaItem>()
        for (m in list) {
            val c = cache[m.id]
            if (c != null && c.first == stamp(m)) result[m.id] = c.second else todo.add(m)
        }
        val done = AtomicInteger(result.size)
        progress(done.get(), list.size)
        val pool = Executors.newFixedThreadPool(3)
        for (m in todo) pool.execute {
            if (cancelled.get()) return@execute
            val s = try { compute(m) } catch (t: Throwable) { null }
            if (s != null) {
                result[m.id] = s
                cache[m.id] = stamp(m) to s
            }
            val d = done.incrementAndGet()
            progress(d, list.size)
            if (d % 100 == 0) saveCache()
        }
        pool.shutdown()
        pool.awaitTermination(7, TimeUnit.DAYS)
        saveCache()
        return list.mapNotNull { result[it.id] }
    }

    private fun compute(m: MediaItem): VideoSig? {
        val r = MediaMetadataRetriever()
        try {
            ctx.contentResolver.openFileDescriptor(m.uri, "r")?.use { pfd ->
                r.setDataSource(pfd.fileDescriptor)
            } ?: return null
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: m.durationMs
            if (dur <= 0) return null
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }

            // أزمنة الإطارات المفتاحية القريبة من نقاط العيّنة (أسرع بكثير من فك إطار دقيق)
            val nominal = (0 until SAMPLES).map { ((it + 0.5) / SAMPLES * dur).toLong() }
            val syncTimes = syncTimesFor(m.uri, nominal)
            val useSync = syncTimes != null && syncTimes.toSet().size >= SAMPLES * 2 / 3
            val frames = ArrayList<FrameSig>()
            val seen = HashSet<Long>()
            for (i in nominal.indices) {
                if (cancelled.get()) return null
                val tMs = if (useSync) syncTimes!![i] else nominal[i]
                if (!seen.add(tMs / 50)) continue
                val opt = if (useSync) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST
                val bmp = r.getScaledFrameAtTime(tMs * 1000, opt, 64, 64) ?: continue
                frames.add(Frames.signature(tMs, toGray32(bmp)))
                bmp.recycle()
            }
            if (frames.isEmpty()) return null
            return VideoSig(m.id, dur, w, h, m.size, frames)
        } finally {
            try { r.release() } catch (_: Throwable) {}
        }
    }

    private fun syncTimesFor(uri: Uri, nominal: List<Long>): List<Long>? {
        val ex = MediaExtractor()
        try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                ex.setDataSource(pfd.fileDescriptor)
                var track = -1
                for (i in 0 until ex.trackCount) {
                    val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("video/")) { track = i; break }
                }
                if (track < 0) return null
                ex.selectTrack(track)
                return nominal.map { t ->
                    ex.seekTo(t * 1000, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    val s = ex.sampleTime
                    if (s < 0) t else s / 1000
                }
            }
            return null
        } catch (t: Throwable) {
            return null
        } finally {
            try { ex.release() } catch (_: Throwable) {}
        }
    }

    /** تصغير اللقطة إلى 32×32 رمادي بمتوسط المساحة */
    private fun toGray32(bmp: Bitmap): DoubleArray {
        val bw = bmp.width; val bh = bmp.height
        val px = IntArray(bw * bh)
        bmp.getPixels(px, 0, bw, 0, 0, bw, bh)
        val out = DoubleArray(32 * 32)
        val cnt = IntArray(32 * 32)
        for (y in 0 until bh) {
            val ty = y * 32 / bh
            for (x in 0 until bw) {
                val tx = x * 32 / bw
                val c = px[y * bw + x]
                val lum = 0.299 * ((c shr 16) and 0xFF) + 0.587 * ((c shr 8) and 0xFF) + 0.114 * (c and 0xFF)
                out[ty * 32 + tx] += lum
                cnt[ty * 32 + tx]++
            }
        }
        for (i in out.indices) out[i] = if (cnt[i] > 0) out[i] / cnt[i] else 0.0
        return out
    }

    /** جلب لقطة دقيقة عند التحقق من المرشحين، مع حفظ الأداة مفتوحة لكل مقطع */
    inner class Fetcher : FrameFetcher {
        private val open = LinkedHashMap<Long, MediaMetadataRetriever>()
        private val memo = HashMap<String, FrameSig?>()

        override fun frameAt(video: VideoSig, tMs: Long): FrameSig? {
            val key = "${video.id}:${tMs / 40}"
            if (memo.containsKey(key)) return memo[key]
            val f = try {
                val r = retriever(video.id)
                val bmp = r?.getScaledFrameAtTime(tMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST, 64, 64)
                if (bmp == null) null else Frames.signature(tMs, toGray32(bmp)).also { bmp.recycle() }
            } catch (t: Throwable) { null }
            memo[key] = f
            return f
        }

        private fun retriever(id: Long): MediaMetadataRetriever? {
            open[id]?.let { return it }
            val m = items[id] ?: return null
            val r = MediaMetadataRetriever()
            ctx.contentResolver.openFileDescriptor(m.uri, "r")?.use { pfd -> r.setDataSource(pfd.fileDescriptor) }
                ?: return null
            open[id] = r
            if (open.size > 6) {
                val first = open.keys.first()
                try { open.remove(first)?.release() } catch (_: Throwable) {}
            }
            return r
        }

        fun close() {
            open.values.forEach { try { it.release() } catch (_: Throwable) {} }
            open.clear(); memo.clear()
        }
    }

    // ---------------- الحفظ ----------------

    @Synchronized
    private fun saveCache() {
        try {
            val tmp = File(cacheFile.path + ".tmp")
            DataOutputStream(tmp.outputStream().buffered()).use { o ->
                o.writeInt(4)
                val snap = cache.entries.toList()
                o.writeInt(snap.size)
                for ((id, p) in snap) {
                    val s = p.second
                    o.writeLong(id); o.writeLong(p.first); o.writeLong(s.durationMs)
                    o.writeInt(s.width); o.writeInt(s.height); o.writeLong(s.sizeBytes)
                    o.writeInt(s.frames.size)
                    for (f in s.frames) {
                        o.writeLong(f.tMs); o.writeLong(f.phash); o.writeBoolean(f.informative); o.write(f.thumb)
                    }
                }
            }
            tmp.renameTo(cacheFile)
        } catch (_: Throwable) {}
    }

    private fun loadCache() {
        if (cache.isNotEmpty() || !cacheFile.exists()) return
        try {
            DataInputStream(cacheFile.inputStream().buffered()).use { i ->
                if (i.readInt() != 4) return
                val n = i.readInt()
                repeat(n) {
                    val id = i.readLong(); val st = i.readLong(); val d = i.readLong()
                    val w = i.readInt(); val h = i.readInt(); val sz = i.readLong()
                    val fc = i.readInt()
                    val frames = ArrayList<FrameSig>(fc)
                    repeat(fc) {
                        val t = i.readLong(); val ph = i.readLong(); val inf = i.readBoolean()
                        val th = ByteArray(256); i.readFully(th)
                        frames.add(FrameSig(t, ph, th, inf))
                    }
                    cache[id] = st to VideoSig(id, d, w, h, sz, frames)
                }
            }
        } catch (_: Throwable) { cache.clear() }
    }

    fun forget(ids: Collection<Long>) {
        ids.forEach { cache.remove(it); items.remove(it) }
        saveCache()
    }
}
