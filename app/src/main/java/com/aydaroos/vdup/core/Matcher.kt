package com.aydaroos.vdup.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * منطق المطابقة كله هنا، بلا أي اعتماد على أندرويد، حتى يُختبر على الحاسوب.
 *
 * الفكرة:
 *  1) لكل مقطع نأخذ 12 لقطة موزعة على مدته، ولكل لقطة: بصمة pHash (64 بت)
 *     وصورة رمادية مصغّرة 16×16 للتحقق الدقيق.
 *  2) اللقطات المظلمة أو ذات اللون الواحد تُهمَل (كانت سبب التطابق الكاذب).
 *  3) اللقطات الشائعة في مقاطع كثيرة (شعار قناة، مقدمة ثابتة) لا تُعدّ دليلاً.
 *  4) لا يُعدّ المقطعان مكررين إلا إذا تطابقت أغلب لقطاتهما بالترتيب الزمني نفسه
 *     (مع إزاحة ثابتة واحدة تسمح بالمقاطع المقصوصة)، وعلى مستويين: البصمة والصورة.
 */

class FrameSig(
    val tMs: Long,          // الزمن الفعلي للقطة داخل المقطع
    val phash: Long,
    val thumb: ByteArray,   // 16×16 رمادي
    val informative: Boolean,
)

class VideoSig(
    val id: Long,
    val durationMs: Long,
    val width: Int,         // بعد تطبيق الدوران
    val height: Int,
    val sizeBytes: Long,
    val frames: List<FrameSig>,
) {
    val informative: List<FrameSig> get() = frames.filter { it.informative }
    val pixels: Long get() = width.toLong() * height
    val bitrate: Long get() = if (durationMs > 0) sizeBytes * 8000 / durationMs else 0
}

/** يجلب لقطة دقيقة من مقطع عند زمن معين (يُستعمل فقط عند التحقق من المرشحين). */
fun interface FrameFetcher {
    fun frameAt(video: VideoSig, tMs: Long): FrameSig?
}

class MatchResult(
    val a: VideoSig,          // الأطول
    val b: VideoSig,          // الأقصر أو المساوي
    val similarity: Int,      // نسبة مئوية
    val offsetMs: Long,       // بداية b داخل a
    val lowConfidence: Boolean, // صورة شبه ثابتة: تحقّق بالاستماع
    val partial: Boolean,     // b جزء من a (مدة أقصر بوضوح)
)

object Frames {
    const val N = 32
    private val dct: Array<DoubleArray> = Array(8) { u ->
        DoubleArray(N) { x -> cos((2 * x + 1) * u * Math.PI / (2 * N)) }
    }

    /** gray: مصفوفة 32×32 بقيم 0..255 */
    fun signature(tMs: Long, gray: DoubleArray): FrameSig {
        require(gray.size == N * N)
        var mean = 0.0
        for (v in gray) mean += v
        mean /= gray.size
        var varSum = 0.0
        for (v in gray) varSum += (v - mean) * (v - mean)
        val std = sqrt(varSum / gray.size)

        // نسبة البكسلات القريبة من المتوسط: إن كانت الصورة شبه موحدة (شاشة سوداء، خلفية) نهملها
        var flat = 0
        for (v in gray) if (abs(v - mean) < 8) flat++
        val informative = std >= 14 && mean in 14.0..242.0 && flat < gray.size * 0.80

        // DCT ثنائي الأبعاد للترددات المنخفضة 8×8
        val rows = Array(N) { DoubleArray(8) }
        for (y in 0 until N) for (u in 0 until 8) {
            var s = 0.0
            val c = dct[u]
            for (x in 0 until N) s += gray[y * N + x] * c[x]
            rows[y][u] = s
        }
        val coef = DoubleArray(64)
        for (v in 0 until 8) for (u in 0 until 8) {
            var s = 0.0
            val c = dct[v]
            for (y in 0 until N) s += rows[y][u] * c[y]
            coef[v * 8 + u] = s
        }
        val ac = coef.copyOfRange(1, 64).sorted()
        val median = (ac[30] + ac[31]) / 2
        var h = 0L
        for (i in 0 until 64) if (i != 0 && coef[i] > median) h = h or (1L shl i)

        val thumb = ByteArray(256)
        for (y in 0 until 16) for (x in 0 until 16) {
            val s = gray[(2 * y) * N + 2 * x] + gray[(2 * y) * N + 2 * x + 1] +
                gray[(2 * y + 1) * N + 2 * x] + gray[(2 * y + 1) * N + 2 * x + 1]
            thumb[y * 16 + x] = (s / 4).toInt().coerceIn(0, 255).toByte()
        }
        return FrameSig(tMs, h, thumb, informative)
    }

    fun ham(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    /** فرق الصورتين بعد توحيد السطوع والتباين (بوحدة الانحراف المعياري) */
    fun thumbDist(a: ByteArray, b: ByteArray): Double {
        fun norm(t: ByteArray): DoubleArray {
            val d = DoubleArray(256) { (t[it].toInt() and 0xFF).toDouble() }
            val m = d.average()
            val sd = sqrt(d.sumOf { (it - m) * (it - m) } / 256).coerceAtLeast(4.0)
            return DoubleArray(256) { (d[it] - m) / sd }
        }
        val x = norm(a); val y = norm(b)
        var s = 0.0
        for (i in 0 until 256) s += abs(x[i] - y[i])
        return s / 256
    }

    /** هل اللقطتان المرئيتان نفس الصورة؟ (شرطان معاً) */
    fun same(a: FrameSig, b: FrameSig): Boolean =
        ham(a.phash, b.phash) <= MAX_HAM && thumbDist(a.thumb, b.thumb) <= MAX_THUMB

    const val MAX_HAM = 10
    const val MAX_THUMB = 0.30
}

class Matcher(private val fetcher: FrameFetcher) {

    private fun orientationOk(a: VideoSig, b: VideoSig): Boolean {
        if (a.width <= 0 || a.height <= 0 || b.width <= 0 || b.height <= 0) return true
        val ra = a.width.toDouble() / a.height
        val rb = b.width.toDouble() / b.height
        return max(ra, rb) / min(ra, rb) <= 1.12
    }

    /** يبني أزواج المرشحين بفهرسة البصمات (8 أشرطة × 8 بت) */
    fun candidates(videos: List<VideoSig>): Set<Pair<Int, Int>> {
        // كل لقطة مفيدة: (رقم المقطع، رقم اللقطة)
        val frames = ArrayList<Pair<Int, FrameSig>>()
        videos.forEachIndexed { vi, v -> v.informative.forEach { frames.add(vi to it) } }

        val buckets = Array(8) { HashMap<Int, MutableList<Int>>() }
        frames.forEachIndexed { fi, (_, f) ->
            for (band in 0 until 8) {
                val key = ((f.phash ushr (band * 8)) and 0xFF).toInt()
                buckets[band].getOrPut(key) { ArrayList() }.add(fi)
            }
        }
        // لكل لقطة: المقاطع الأخرى التي تحوي لقطة مطابقة لها
        val matchesPerFrame = Array(frames.size) { HashSet<Int>() }
        for (band in 0 until 8) for (list in buckets[band].values) {
            if (list.size < 2) continue
            for (i in list.indices) {
                val (va, fa) = frames[list[i]]
                for (j in i + 1 until list.size) {
                    val (vb, fb) = frames[list[j]]
                    if (va == vb) continue
                    if (Frames.ham(fa.phash, fb.phash) > Frames.MAX_HAM) continue
                    matchesPerFrame[list[i]].add(vb)
                    matchesPerFrame[list[j]].add(va)
                }
            }
        }
        // عدد اللقطات المتطابقة بين كل زوج، مع إهمال اللقطات الشائعة جداً
        val counts = HashMap<Long, Int>()
        frames.forEachIndexed { fi, (va, _) ->
            val m = matchesPerFrame[fi]
            if (m.size > COMMON_LIMIT) return@forEachIndexed
            for (vb in m) if (va < vb) {
                val k = va.toLong() shl 32 or vb.toLong()
                counts[k] = (counts[k] ?: 0) + 1
            }
        }
        val out = HashSet<Pair<Int, Int>>()
        for ((k, c) in counts) {
            if (c < 2) continue
            val a = (k ushr 32).toInt(); val b = (k and 0xFFFFFFFFL).toInt()
            if (orientationOk(videos[a], videos[b])) out.add(a to b)
        }
        return out
    }

    /** التحقق الدقيق من زوج مرشح */
    fun verify(x: VideoSig, y: VideoSig): MatchResult? {
        if (!orientationOk(x, y)) return null
        val a = if (x.durationMs >= y.durationMs) x else y   // الأطول
        val b = if (a === x) y else x
        val bInfo = b.informative
        if (bInfo.size < 4) return null

        // فرضيات الإزاحة: البداية، النهاية، ومن اللقطات المتطابقة
        val offsets = ArrayList<Long>()
        offsets.add(0L)
        offsets.add(a.durationMs - b.durationMs)
        for (fb in bInfo) for (fa in a.informative) {
            if (Frames.same(fa, fb)) offsets.add(fa.tMs - fb.tMs)
        }
        val tol = max(1500L, a.durationMs / 40)
        val distinct = ArrayList<Long>()
        for (o in offsets) {
            if (o < -tol || o > a.durationMs - b.durationMs + tol) continue
            if (distinct.none { abs(it - o) < 300 }) distinct.add(o)
        }

        var best: MatchResult? = null
        for (o in distinct.take(8)) {
            val r = tryOffset(a, b, bInfo, o.coerceIn(0, max(0, a.durationMs - b.durationMs)))
            if (r != null && (best == null || r.similarity > best.similarity)) best = r
        }
        return best
    }

    private fun tryOffset(a: VideoSig, b: VideoSig, bInfo: List<FrameSig>, o: Long): MatchResult? {
        var compared = 0
        var matched = 0
        var misses = 0
        val hams = ArrayList<Int>()
        val thumbs = ArrayList<Double>()
        val matchedB = ArrayList<FrameSig>()
        for (fb in bInfo) {
            val target = o + fb.tMs
            if (target < 0 || target > a.durationMs) continue
            val near = a.frames.minByOrNull { abs(it.tMs - target) }
            val fa = if (near != null && abs(near.tMs - target) <= 120) near else fetcher.frameAt(a, target)
            if (fa == null) continue
            compared++
            val h = Frames.ham(fa.phash, fb.phash)
            val t = Frames.thumbDist(fa.thumb, fb.thumb)
            hams.add(h); thumbs.add(t)
            if (h <= Frames.MAX_HAM && t <= Frames.MAX_THUMB) { matched++; matchedB.add(fb) } else misses++
            // خروج مبكر: إن فشل أكثر من الحد المسموح فلا داعي لجلب لقطات أخرى
            if (misses > max(1, bInfo.size / 5)) return null
        }
        if (compared < 4) return null
        val frac = matched.toDouble() / compared
        hams.sort(); thumbs.sort()
        val medHam = hams[hams.size / 2]
        val medThumb = thumbs[thumbs.size / 2]
        if (frac < 0.80 || medHam > 6 || medThumb > 0.20) return null

        // تنوّع المشاهد: إن كانت اللقطات كلها صورة واحدة تقريباً فالمقطع ثابت الصورة
        val scenes = ArrayList<FrameSig>()
        for (f in matchedB) if (scenes.none { Frames.ham(it.phash, f.phash) <= 14 && Frames.thumbDist(it.thumb, f.thumb) <= 0.45 }) scenes.add(f)
        val ratio = b.durationMs.toDouble() / a.durationMs.coerceAtLeast(1)
        val static = scenes.size < 3
        if (static && ratio < 0.97) return null   // صورة ثابتة ومدة مختلفة: لا نجازف

        val sim = (100 * (frac * 0.6 + (1 - medHam / 32.0) * 0.2 + (1 - medThumb) * 0.2)).toInt().coerceIn(0, 100)
        return MatchResult(a, b, sim, o, lowConfidence = static, partial = ratio < 0.90)
    }

    /** يجمع الأزواج المؤكدة في مجموعات، كل مجموعة حول أفضل نسخة، بلا تسلسل خادع */
    fun group(videos: List<VideoSig>, onProgress: (Int, Int) -> Unit = { _, _ -> }): List<DupGroup> {
        val cands = candidates(videos).toList()
        val edges = HashMap<Int, MutableMap<Int, MatchResult>>()
        cands.forEachIndexed { i, (p, q) ->
            onProgress(i, cands.size)
            val r = verify(videos[p], videos[q]) ?: return@forEachIndexed
            edges.getOrPut(p) { HashMap() }[q] = r
            edges.getOrPut(q) { HashMap() }[p] = r
        }
        val used = HashSet<Int>()
        val groups = ArrayList<DupGroup>()
        // ترتيب حسب الجودة: الأفضل يصبح رأس مجموعة
        val order = edges.keys.sortedWith(compareByDescending<Int> { Quality.score(videos[it]) })
        for (root in order) {
            if (root in used) continue
            val members = edges[root]!!.filterKeys { it !in used }
            if (members.isEmpty()) continue
            used.add(root); used.addAll(members.keys)
            groups.add(DupGroup(videos[root], members.map { (k, r) -> videos[k] to r }))
        }
        return groups
    }

    companion object { const val COMMON_LIMIT = 15 }
}

class DupGroup(val keep: VideoSig, val others: List<Pair<VideoSig, MatchResult>>) {
    /** هل يجوز اقتراح حذف هذه النسخة تلقائياً؟ */
    fun suggestDelete(v: VideoSig, r: MatchResult): Boolean {
        if (r.lowConfidence) return false
        // لا نقترح حذف نسخة أطول من المحتفَظ بها (قد تحتوي مقاطع زائدة)
        if (v.durationMs > keep.durationMs * 1.03 + 1000) return false
        return Quality.score(v) <= Quality.score(keep)
    }
}

object Quality {
    fun score(v: VideoSig): Double = v.pixels.toDouble() * 1_000 + v.bitrate / 1000.0
}
