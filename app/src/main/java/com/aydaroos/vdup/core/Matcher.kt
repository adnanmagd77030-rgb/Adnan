package com.aydaroos.vdup.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * منطق المطابقة كله هنا، بلا أي اعتماد على أندرويد، حتى يُختبر على الحاسوب.
 *
 * النسخة 5:
 *  - تُقصّ الحواف السوداء أو الموحّدة من كل لقطة قبل حساب البصمة (مقاطع واتساب ذات الأشرطة).
 *  - تُقارن نسبة أبعاد المحتوى الفعلي لا أبعاد الملف.
 *  - كل لقطة من المقطع الأقصر تُقارن بأقرب لقطات المقطع الأطول في نافذة زمنية، فلا يضرها
 *    اختلاف مواضع الإطارات المفتاحية بين النسختين.
 *  - المقاطع شبه الثابتة الصورة لا تُجمع إلا إذا تساوت مدتها تقريباً.
 */

class FrameSig(
    val tMs: Long,
    val phash: Long,
    val thumb: ByteArray,     // 16×16 رمادي للمحتوى بعد القص
    val informative: Boolean,
    val aspect: Float,        // عرض/ارتفاع المحتوى بعد القص (0 = غير معروف)
) {
    /** الصورة المصغرة بعد توحيد السطوع والتباين، تُحسب مرة واحدة */
    val norm: FloatArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        var m = 0.0
        for (b in thumb) m += (b.toInt() and 0xFF)
        m /= 256
        var v = 0.0
        for (b in thumb) { val d = (b.toInt() and 0xFF) - m; v += d * d }
        val sd = sqrt(v / 256).coerceAtLeast(4.0)
        FloatArray(256) { (((thumb[it].toInt() and 0xFF) - m) / sd).toFloat() }
    }
}

class VideoSig(
    val id: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
    val frames: List<FrameSig>,
    val crop: IntArray = Frames.FULL,
) {
    val informative: List<FrameSig> = frames.filter { it.informative }
    val pixels: Long get() = width.toLong() * height
    val bitrate: Long get() = if (durationMs > 0) sizeBytes * 8000 / durationMs else 0

    /** نسبة أبعاد المحتوى (الوسيط) */
    val contentAspect: Double = informative.map { it.aspect.toDouble() }.filter { it > 0 }.sorted()
        .let { if (it.isEmpty()) 0.0 else it[it.size / 2] }

    /** عدد المشاهد المختلفة داخل المقطع نفسه (1 = صورة ثابتة تقريباً) */
    val sceneCount: Int = run {
        val scenes = ArrayList<FrameSig>()
        // لقطات شبه متطابقة تماماً = صورة ثابتة؛ اللقطة المستمرة المتحركة لا تُعدّ ثابتة
        for (f in informative) if (scenes.none { Frames.similar(it, f, 6, 0.15) }) scenes.add(f)
        scenes.size
    }
}

fun interface FrameFetcher {
    fun frameAt(video: VideoSig, tMs: Long): FrameSig?
}

class MatchResult(
    val a: VideoSig,
    val b: VideoSig,
    val similarity: Int,
    val offsetMs: Long,
    val lowConfidence: Boolean,
    val partial: Boolean,
)

object Params {
    var MAX_HAM = 10          // حد اختلاف البصمة للقطة الواحدة
    var MAX_THUMB = 0.32      // حد اختلاف الصورة المصغرة للقطة الواحدة
    var MIN_FRAC = 0.75       // أقل نسبة لقطات متطابقة
    var MAX_MED_HAM = 7
    var LOOSE_HAM = 20        // يُقبل مع صورة مصغرة شبه مطابقة
    var TIGHT_THUMB = 0.12
    var MAX_MED_THUMB = 0.22
    var MIN_COMPARED = 5
    var WINDOW_MS = 2500L     // نافذة البحث عن اللقطة المقابلة
    var CLOSE_MS = 400L       // لقطتان بهذا القرب في الزمن يجب أن تتشابها
    var STATIC_RATIO = 0.985  // أقل نسبة مدة لجمع المقاطع ثابتة الصورة
    var STRONG_HAM = 8        // لقطة واحدة بهذا القرب تكفي لترشيح الزوج للتحقق
    var STRONG_THUMB = 0.22
    @JvmField var TRACE = false
    var BUDGET = 16           // أقصى عدد لقطات دقيقة تُجلب للتحقق من زوج واحد
}

object Frames {
    const val N = 32
    const val G = 128
    private val dct: Array<DoubleArray> = Array(8) { u ->
        DoubleArray(N) { x -> cos((2 * x + 1) * u * Math.PI / (2 * N)) }
    }

    val FULL = intArrayOf(0, G, 0, G)

    /**
     * حدود المحتوى الفعلي للمقطع كله (أعلى، أسفل، يسار، يمين على شبكة G×G).
     * الشريط يُعدّ حافة فقط إذا كان موحّد اللون وثابتاً في كل اللقطات، كأشرطة واتساب السوداء،
     * فلا تُقص حواف المشهد نفسه إذا كانت داكنة في لقطة واحدة.
     */
    fun detectCrop(grids: List<DoubleArray>): IntArray {
        if (grids.isEmpty()) return FULL
        fun lineFlat(get: (DoubleArray, Int) -> Double, n: Int): Boolean {
            var first = -1.0
            for (g in grids) {
                var mn = 255.0; var mx = 0.0; var s = 0.0
                for (i in 0 until n) { val v = get(g, i); s += v; if (v < mn) mn = v; if (v > mx) mx = v }
                if (mx - mn >= 18) return false
                val mean = s / n
                if (grids.size < 2 && mean > 40) return false   // لقطة واحدة: نقص الأسود فقط
                if (first < 0) first = mean else if (abs(mean - first) > 12) return false
            }
            return true
        }
        var top = 0; var bottom = G; var left = 0; var right = G
        repeat(2) {
            val l = left; val r = right; val t = top; val bo = bottom
            val minC = G / 4
            while (top < bottom - minC && lineFlat({ g, i -> g[top * G + l + i] }, r - l)) top++
            while (bottom - 1 > top + minC && lineFlat({ g, i -> g[(bottom - 1) * G + l + i] }, r - l)) bottom--
            while (left < right - minC && lineFlat({ g, i -> g[(t + i) * G + left] }, bo - t)) left++
            while (right - 1 > left + minC && lineFlat({ g, i -> g[(t + i) * G + right - 1] }, bo - t)) right--
        }
        // السطر الملاصق للشريط يخلط الأسود بالمحتوى، فنتركه
        val edge = G / 64
        val minE = G * 18 / 64
        if (top > 0 && bottom - top > minE) top = minOf(top + edge, bottom - 1)
        if (bottom < G && bottom - top > minE) bottom = maxOf(bottom - edge, top + 1)
        if (left > 0 && right - left > minE) left = minOf(left + edge, right - 1)
        if (right < G && right - left > minE) right = maxOf(right - edge, left + 1)
        return intArrayOf(top, bottom, left, right)
    }

    /**
     * grid: شبكة سطوع 64×64 تغطي الإطار كاملاً (بعد تطبيق الدوران)،
     * frameAspect: عرض/ارتفاع الإطار الحقيقي، crop: حدود المحتوى من detectCrop.
     */
    fun signature(tMs: Long, grid: DoubleArray, frameAspect: Double, crop: IntArray = FULL): FrameSig {
        require(grid.size == G * G)
        val top = crop[0]; val bottom = crop[1]; val left = crop[2]; val right = crop[3]
        val cw = right - left; val ch = bottom - top
        val areaFrac = cw * ch / (G * G).toDouble()

        // ---- تصغير منطقة المحتوى إلى 32×32 ----
        val gray = DoubleArray(N * N)
        for (y in 0 until N) for (x in 0 until N) {
            val sx0 = left + x * cw / N; val sx1 = max(sx0 + 1, left + (x + 1) * cw / N)
            val sy0 = top + y * ch / N; val sy1 = max(sy0 + 1, top + (y + 1) * ch / N)
            var s = 0.0; var c = 0
            for (yy in sy0 until sy1) for (xx in sx0 until sx1) { s += grid[yy * G + xx]; c++ }
            gray[y * N + x] = s / c
        }

        var mean = 0.0
        for (v in gray) mean += v
        mean /= gray.size
        var varSum = 0.0
        for (v in gray) varSum += (v - mean) * (v - mean)
        val std = sqrt(varSum / gray.size)
        var flat = 0
        for (v in gray) if (abs(v - mean) < 6) flat++
        val informative = areaFrac >= 0.15 && std >= 10 && mean in 8.0..247.0 && flat < gray.size * 0.85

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
        for (i in 1 until 64) if (coef[i] > median) h = h or (1L shl i)

        val thumb = ByteArray(256)
        for (y in 0 until 16) for (x in 0 until 16) {
            val s = gray[(2 * y) * N + 2 * x] + gray[(2 * y) * N + 2 * x + 1] +
                gray[(2 * y + 1) * N + 2 * x] + gray[(2 * y + 1) * N + 2 * x + 1]
            thumb[y * 16 + x] = (s / 4).toInt().coerceIn(0, 255).toByte()
        }
        val aspect = if (frameAspect > 0) (frameAspect * cw / ch).toFloat() else 0f
        return FrameSig(tMs, h, thumb, informative, aspect)
    }

    fun ham(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun thumbDist(a: FrameSig, b: FrameSig): Double {
        val x = a.norm; val y = b.norm
        var s = 0.0
        for (i in 0 until 256) s += abs(x[i] - y[i])
        return s / 256
    }

    fun similar(a: FrameSig, b: FrameSig, maxHam: Int, maxThumb: Double): Boolean =
        ham(a.phash, b.phash) <= maxHam && thumbDist(a, b) <= maxThumb

    /** لقطتان متطابقتان: بصمة قريبة وصورة قريبة، أو صورة شبه مطابقة تماماً (البصمة تتأثر بالضغط) */
    fun sameDist(ham: Int, thumb: Double): Boolean =
        (ham <= Params.MAX_HAM && thumb <= Params.MAX_THUMB) || (ham <= Params.LOOSE_HAM && thumb <= Params.TIGHT_THUMB)

    fun same(a: FrameSig, b: FrameSig): Boolean = sameDist(ham(a.phash, b.phash), thumbDist(a, b))
}

/** أزمنة العيّنة على شبكة زمنية مطلقة، حتى تتقابل لقطات النسخة المقصوصة مع الأصل */
object Sampling {
    const val MAX_SAMPLES = 48
    /** يؤخذ الإطار المفتاحي إن كان بهذا القرب من الهدف، وإلا يُفك الإطار الدقيق */
    const val SNAP_MS = 400L
    /** مضاعفات ثابتة للخطوة (1، 2، 4، 8… ثوانٍ)، فشبكة المقطع القصير تحتوي شبكة الطويل */
    fun targets(durationMs: Long): List<Long> {
        if (durationMs <= 0) return listOf(0L)
        var step = 1000L
        while (durationMs / step > MAX_SAMPLES) step *= 2
        val out = ArrayList<Long>()
        var t = step
        while (t < durationMs - 300) { out.add(t); t += step }
        if (out.size < 3) {
            out.clear()
            for (k in 1..5) out.add(durationMs * k / 6)
        }
        return out
    }
}

class Matcher(private val fetcher: FrameFetcher?) {
    private class Budget(var left: Int)

    /** أرقام التشخيص لآخر مقارنة */
    var lastCandidates = 0; private set
    var lastVerified = 0; private set


    private fun aspectOk(a: VideoSig, b: VideoSig): Boolean {
        val ra = a.contentAspect; val rb = b.contentAspect
        if (ra <= 0 || rb <= 0) return true
        return max(ra, rb) / min(ra, rb) <= 1.15
    }

    fun candidates(videos: List<VideoSig>): Set<Pair<Int, Int>> {
        val frames = ArrayList<Pair<Int, FrameSig>>()
        videos.forEachIndexed { vi, v -> v.informative.forEach { frames.add(vi to it) } }

        val buckets = Array(8) { HashMap<Int, MutableList<Int>>() }
        frames.forEachIndexed { fi, (_, f) ->
            for (band in 0 until 8) {
                val key = ((f.phash ushr (band * 8)) and 0xFF).toInt()
                buckets[band].getOrPut(key) { ArrayList() }.add(fi)
            }
        }
        val matchesPerFrame = Array(frames.size) { HashSet<Int>() }
        val strong = HashSet<Long>()
        for (band in 0 until 8) for (list in buckets[band].values) {
            if (list.size < 2) continue
            for (i in list.indices) {
                val (va, fa) = frames[list[i]]
                for (j in i + 1 until list.size) {
                    val (vb, fb) = frames[list[j]]
                    if (va == vb) continue
                    val h = Frames.ham(fa.phash, fb.phash)
                    if (h > Params.LOOSE_HAM) continue
                    val td = Frames.thumbDist(fa, fb)
                    if (!Frames.sameDist(h, td)) continue
                    matchesPerFrame[list[i]].add(vb)
                    matchesPerFrame[list[j]].add(va)
                    if (h <= Params.STRONG_HAM && td <= Params.STRONG_THUMB) {
                        val k = if (va < vb) va.toLong() shl 32 or vb.toLong() else vb.toLong() shl 32 or va.toLong()
                        synchronized(strong) { strong.add(k) }
                    }
                }
            }
        }
        val counts = HashMap<Long, Int>()
        frames.forEachIndexed { fi, (va, _) ->
            for (vb in matchesPerFrame[fi]) if (va < vb) {
                val k = va.toLong() shl 32 or vb.toLong()
                counts[k] = (counts[k] ?: 0) + 1
            }
        }
        val out = HashSet<Pair<Int, Int>>()
        for ((k, c) in counts) {
            val a = (k ushr 32).toInt(); val b = (k and 0xFFFFFFFFL).toInt()
            val few = min(videos[a].informative.size, videos[b].informative.size) <= 6
            // لقطة واحدة قوية التطابق تكفي: المقطع القصير المقتطع قد لا يقابله إلا لقطة واحدة من الطويل
            if (c < 2 && !few && k !in strong) continue
            if (aspectOk(videos[a], videos[b])) out.add(a to b)
        }
        return out
    }

    /**
     * التحقق الدقيق من زوج مرشح، مهما اختلفت مدتاهما.
     * نمرّ على لقطات المقطع الأقل لقطات (P) ونبحث عن مقابلها في الآخر (Q) بإزاحة زمنية ثابتة،
     * فالمقطع المقصوص أو الأقصر يُطابَق على الجزء المقابل له من الأطول.
     */
    fun verify(x: VideoSig, y: VideoSig): MatchResult? {
        if (!aspectOk(x, y)) return null
        val longer = if (x.durationMs >= y.durationMs) x else y
        val shorter = if (longer === x) y else x
        val ratio = shorter.durationMs.toDouble() / longer.durationMs.coerceAtLeast(1)
        val static = x.sceneCount < 2 || y.sceneCount < 2
        if (static && ratio < Params.STATIC_RATIO) return null

        // P: الأقل لقطات مفيدة (غالباً الأقصر أو ذات الإطارات المفتاحية المتباعدة)
        // P: الأقصر مدة، فيجب أن يقع كله داخل الأطول
        val p = if (x.durationMs < y.durationMs ||
            (x.durationMs == y.durationMs && x.informative.size <= y.informative.size)) x else y
        val q = if (p === x) y else x
        val pInfo = p.informative
        if (pInfo.size < 3) return null

        // فرضيات الإزاحة (زمن Q = زمن P + الإزاحة) من اللقطات المتطابقة، مجمّعة
        class Vote(val off: Long, val pi: Int, val score: Double)
        val votes = ArrayList<Vote>()
        pInfo.forEachIndexed { i, fp ->
            for (fq in q.informative) {
                val h = Frames.ham(fp.phash, fq.phash); val t = Frames.thumbDist(fp, fq)
                if (Frames.sameDist(h, t)) votes.add(Vote(fq.tMs - fp.tMs, i, h + t * 20))
            }
        }
        val hyps = ArrayList<Long>()
        if (ratio >= 0.97) { hyps.add(0L); hyps.add(q.durationMs - p.durationMs) }
        val sorted = votes.sortedBy { it.off }
        val clusters = ArrayList<Triple<List<Long>, Int, Double>>()
        var i = 0
        while (i < sorted.size) {
            var j = i
            while (j + 1 < sorted.size && sorted[j + 1].off - sorted[i].off <= 2000) j++
            val members = sorted.subList(i, j + 1)
            val support = members.map { it.pi }.toSet().size
            // أدق إزاحة: من أقرب زوج لقطات تطابقاً
            val bestVote = members.minByOrNull { it.score }!!
            if (support >= 2 || bestVote.score <= Params.STRONG_HAM + Params.STRONG_THUMB * 20) {
                // أفضل الإزاحات داخل المجموعة: الإطارات المفتاحية تجعل كل إزاحة تقريبية بمئات الأجزاء من الثانية
                val offs = members.sortedBy { it.score }.map { it.off }
                    .fold(ArrayList<Long>()) { acc, o -> if (acc.none { abs(it - o) < 120 }) acc.add(o); acc }.take(3)
                clusters.add(Triple(offs, support, bestVote.score))
            }
            i = j + 1
        }
        clusters.sortedWith(compareByDescending<Triple<List<Long>, Int, Double>> { it.second }.thenBy { it.third })
            .take(3).forEach { hyps.addAll(it.first) }

        var best: MatchResult? = null
        val total = Budget(Params.BUDGET * 2)
        val tried = ArrayList<Long>()
        for (o in hyps) {
            if (tried.any { abs(it - o) < 100 }) continue
            tried.add(o)
            if (total.left <= 0 && fetcher != null) break
            val budget = Budget(min(Params.BUDGET, total.left))
            val r = tryOffset(p, q, pInfo, o, static, ratio, longer, shorter, budget)
            if (Params.TRACE) println("hyp o=$o -> ${r?.similarity}")
            total.left -= min(Params.BUDGET, total.left) - budget.left
            if (r != null && (best == null || r.similarity > best.similarity)) best = r
        }
        return best
    }

    private fun tryOffset(
        p: VideoSig, q: VideoSig, pInfo: List<FrameSig>, o: Long,
        static: Boolean, ratio: Double, longer: VideoSig, shorter: VideoSig, budget: Budget,
    ): MatchResult? {
        var compared = 0
        var matched = 0
        var misses = 0
        val hams = ArrayList<Int>()
        val thumbs = ArrayList<Double>()
        val allowedMisses = max(1, (pInfo.size * (1 - Params.MIN_FRAC)).toInt())
        for (fp in pInfo) {
            val target = fp.tMs + o
            if (target < -800 || target > q.durationMs + 800) {
                // لقطة من المقطع الأقصر لا يقابلها شيء في الأطول: ليس مقتطعاً منه
                misses++
                if (misses > allowedMisses) return null
                continue
            }
            var bestH = 99; var bestT = 9.0
            var nearest = Long.MAX_VALUE
            for (fq in q.frames) {
                val dt = abs(fq.tMs - target)
                if (dt > Params.WINDOW_MS) continue
                if (dt < nearest) nearest = dt
                val h = Frames.ham(fq.phash, fp.phash)
                val t = Frames.thumbDist(fq, fp)
                if (h + t * 20 < bestH + bestT * 20) { bestH = h; bestT = t }
            }
            var verdict: Boolean? = if (nearest != Long.MAX_VALUE && Frames.sameDist(bestH, bestT)) true else null
            // لا يُحكم بالاختلاف إلا على لقطة في الزمن المقابل تماماً: نجلبها إن لم تكن عندنا
            if (verdict == null && fetcher != null && budget.left > 0 && nearest > 60) {
                // لقطة دقيقة من Q في الزمن المقابل تماماً
                budget.left--
                val fq = fetcher.frameAt(q, target.coerceIn(0, max(0, q.durationMs - 1)))
                if (fq != null) {
                    val h = Frames.ham(fq.phash, fp.phash)
                    val t = Frames.thumbDist(fq, fp)
                    if (nearest == Long.MAX_VALUE || h + t * 20 < bestH + bestT * 20) { bestH = h; bestT = t }
                    verdict = Frames.sameDist(bestH, bestT)
                }
            }
            // لقطة قريبة جداً في الزمن ومختلفة: دليل على الاختلاف.
            // لقطة بعيدة بثانيتين في مشهد متحرك لا تُعدّ دليلاً لا هنا ولا هناك.
            if (verdict == null && nearest <= Params.CLOSE_MS) verdict = false
            if (Params.TRACE) println("  p=${fp.tMs} target=$target nearest=$nearest h=$bestH t=${"%.2f".format(bestT)} v=$verdict")
            if (verdict == null) continue
            compared++
            hams.add(bestH); thumbs.add(bestT)
            if (verdict) matched++ else misses++
            if (misses > allowedMisses) return null
        }
        val need = min(Params.MIN_COMPARED, pInfo.size)
        if (compared < max(3, need)) return null
        val frac = matched.toDouble() / compared
        hams.sort(); thumbs.sort()
        val medHam = hams[hams.size / 2]
        val medThumb = thumbs[thumbs.size / 2]
        if (frac < Params.MIN_FRAC || medThumb > Params.MAX_MED_THUMB) return null
        if (medHam > Params.MAX_MED_HAM && medThumb > Params.TIGHT_THUMB) return null
        // أدلة قليلة: نشترط تطابقاً كاملاً وقوياً
        if (compared < Params.MIN_COMPARED && (frac < 1.0 || (medHam > 5 && medThumb > Params.TIGHT_THUMB) || medThumb > 0.16)) return null

        val sim = (100 * (frac * 0.6 + (1 - medHam / 32.0) * 0.2 + (1 - medThumb) * 0.2)).toInt().coerceIn(0, 100)
        val offInLonger = if (q === longer) o else -o
        return MatchResult(longer, shorter, sim, offInLonger, lowConfidence = static, partial = ratio < 0.90)
    }

    fun group(
        videos: List<VideoSig>,
        threads: Int = 1,
        exact: List<Pair<Int, Int>> = emptyList(),
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<DupGroup> {
        val exactSet = exact.map { (a, b) -> if (a < b) a to b else b to a }.toHashSet()
        val cands = candidates(videos).filter { it !in exactSet }
        lastCandidates = cands.size
        val results = arrayOfNulls<MatchResult>(cands.size)
        val done = java.util.concurrent.atomic.AtomicInteger()
        val next = java.util.concurrent.atomic.AtomicInteger()
        val work = Runnable {
            while (true) {
                val i = next.getAndIncrement()
                if (i >= cands.size || Thread.currentThread().isInterrupted) break
                val (p, q) = cands[i]
                results[i] = try { verify(videos[p], videos[q]) } catch (e: Exception) { null }
                onProgress(done.incrementAndGet(), cands.size)
            }
        }
        if (threads <= 1 || cands.size < 8) work.run() else {
            val ts = (0 until threads).map { Thread(work).apply { start() } }
            try { ts.forEach { it.join() } } catch (e: InterruptedException) {
                ts.forEach { it.interrupt() }; throw e
            }
        }
        val edges = HashMap<Int, MutableMap<Int, MatchResult>>()
        for ((p, q) in exactSet) {
            val a = videos[p]; val b = videos[q]
            val r = MatchResult(a, b, 100, 0, lowConfidence = false, partial = false)
            edges.getOrPut(p) { HashMap() }[q] = r
            edges.getOrPut(q) { HashMap() }[p] = r
        }
        lastVerified = results.count { it != null }
        cands.forEachIndexed { i, (p, q) ->
            val r = results[i] ?: return@forEachIndexed
            edges.getOrPut(p) { HashMap() }[q] = r
            edges.getOrPut(q) { HashMap() }[p] = r
        }
        return buildGroups(videos, edges)
    }

    companion object {
        fun buildGroups(videos: List<VideoSig>, edges: Map<Int, Map<Int, MatchResult>>): List<DupGroup> {
            val used = HashSet<Int>()
            val groups = ArrayList<DupGroup>()
            val order = edges.keys.sortedWith(compareByDescending<Int> { Quality.score(videos[it]) })
            for (root in order) {
                if (root in used) continue
                val members = edges[root]!!.filterKeys { it !in used }
                if (members.isEmpty()) continue
                used.add(root); used.addAll(members.keys)
                groups.add(DupGroup(videos[root], members.map { (k, r) -> videos[k] to r }))
            }
            return groups.sortedByDescending { g -> g.others.minOf { it.second.similarity } }
        }
    }
}

class DupGroup(val keep: VideoSig, val others: List<Pair<VideoSig, MatchResult>>) {
    fun suggestDelete(v: VideoSig, r: MatchResult): Boolean {
        if (r.lowConfidence) return false
        if (r.similarity < 90) return false
        if (r.partial) return false   // المقتطع يُراجع ويُحدد يدوياً
        if (v.durationMs > keep.durationMs * 1.03 + 1000) return false
        return Quality.score(v) <= Quality.score(keep)
    }
}

object Quality {
    fun score(v: VideoSig): Double = v.pixels.toDouble() * 1_000 + v.bitrate / 1000.0
}
