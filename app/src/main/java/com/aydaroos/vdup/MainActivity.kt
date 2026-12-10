package com.aydaroos.vdup

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.RecoverableSecurityException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.media.ThumbnailUtils
import java.io.File
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.aydaroos.vdup.core.DupGroup
import com.aydaroos.vdup.core.MatchResult
import com.aydaroos.vdup.core.Matcher
import com.aydaroos.vdup.core.VideoSig
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var scanner: Scanner
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var scanBtn: Button
    private lateinit var deleteBtn: Button
    private lateinit var freshBtn: Button
    private lateinit var filesBtn: Button
    private lateinit var list: ListView
    private val ui = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private val thumbPool = Executors.newFixedThreadPool(2)
    private val thumbs = LruCache<Long, Bitmap>(200)
    private var scanning = false

    private sealed class Row {
        class Header(val index: Int, val group: DupGroup) : Row()
        class Item(val v: VideoSig, val group: DupGroup, val match: MatchResult?) : Row()
    }

    private val rows = ArrayList<Row>()
    private val checked = HashSet<Long>()
    private var pendingDelete: List<Long> = emptyList()

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(p: Int) = rows[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(p: Int) = if (rows[p] is Row.Header) 0 else 1
        override fun getView(p: Int, convert: View?, parent: ViewGroup): View =
            when (val r = rows[p]) {
                is Row.Header -> headerView(r, convert)
                is Row.Item -> itemView(r, convert)
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scanner = Scanner(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(12), dp(12), dp(12), dp(8))
        }
        root.addView(TextView(this).apply {
            text = "كاشف الفيديو المكرر"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        })
        status = TextView(this).apply {
            setTextIsSelectable(true)
            text = "اضغط «بحث» لفحص مقاطع الفيديو في الهاتف."
            textSize = 15f
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(status)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
        }
        root.addView(progress)
        scanBtn = Button(this).apply {
            text = "بحث عن المكرر"
            setOnClickListener { if (scanning) cancelScan() else startScan() }
        }
        root.addView(scanBtn)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        freshBtn = Button(this).apply {
            text = "فحص من البداية"
            setOnClickListener {
                if (scanning) return@setOnClickListener
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("سيُعاد تحليل كل المقاطع من جديد. يأخذ هذا وقتاً أطول من الفحص العادي، ولا يحذف أي مقطع.")
                    .setPositiveButton("ابدأ") { _, _ -> fresh = true; startScan() }
                    .setNegativeButton("إلغاء", null).show()
            }
        }
        filesBtn = Button(this).apply {
            text = "السماح بالوصول لكل الملفات"
            setOnClickListener { askAllFiles() }
        }
        row2.addView(freshBtn, LinearLayout.LayoutParams(0, -2, 1f))
        row2.addView(filesBtn, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row2)
        list = ListView(this).apply { adapter = this@MainActivity.adapter }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        deleteBtn = Button(this).apply {
            text = "حذف المحدد"
            isEnabled = false
            setOnClickListener { confirmDelete() }
        }
        root.addView(deleteBtn)
        setContentView(root)
        updateFilesButton()
    }

    override fun onResume() {
        super.onResume()
        if (::filesBtn.isInitialized) updateFilesButton()
    }

    private fun allFilesGranted() = Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()

    private fun updateFilesButton() {
        filesBtn.visibility = if (Build.VERSION.SDK_INT >= 30 && !allFilesGranted()) View.VISIBLE else View.GONE
    }

    /** إذن «كل الملفات» يكشف المقاطع التي لا تظهر في المعرض (مثل مرسلات واتساب) */
    private fun askAllFiles() {
        if (Build.VERSION.SDK_INT < 30) return
        AlertDialog.Builder(this)
            .setMessage("بعض المقاطع لا تظهر في معرض الهاتف، مثل ما أرسلته في واتساب. ليجدها التطبيق، فعّل «السماح بإدارة كل الملفات» في الصفحة التالية، ثم ارجع واضغط «فحص من البداية».")
            .setPositiveButton("فتح الإعدادات") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                } catch (t: Throwable) {
                    try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Throwable) {}
                }
            }
            .setNegativeButton("إلغاء", null).show()
    }

    private var fresh = false

    // ---------------- الأذونات ----------------

    private fun readPermission() =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasPermission(): Boolean {
        if (checkSelfPermission(readPermission()) != PackageManager.PERMISSION_GRANTED) return false
        if (Build.VERSION.SDK_INT == 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) return false
        return true
    }

    private fun askPermission() {
        val perms = if (Build.VERSION.SDK_INT == 29)
            arrayOf(readPermission(), Manifest.permission.WRITE_EXTERNAL_STORAGE)
        else arrayOf(readPermission())
        requestPermissions(perms, 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (hasPermission()) startScan()
        else status.text = "يحتاج التطبيق إذن الوصول إلى مقاطع الفيديو ليعمل."
    }

    // ---------------- الفحص ----------------

    private fun startScan() {
        if (!hasPermission()) { askPermission(); return }
        scanning = true
        scanner.cancelled.set(false)
        val startFresh = fresh
        fresh = false
        scanBtn.text = "إيقاف"
        deleteBtn.isEnabled = false
        progress.visibility = View.VISIBLE
        progress.progress = 0
        rows.clear(); checked.clear(); adapter.notifyDataSetChanged()
        status.text = "جارٍ قراءة قائمة المقاطع…"

        bg.execute {
          try {
            if (startFresh) scanner.clearCache()
            val items = scanner.queryVideos()
            if (items.isEmpty()) {
                ui.post { finishScan("لم يجد التطبيق أي مقطع فيديو في الهاتف.\nتأكد من السماح للتطبيق بالوصول إلى مقاطع الفيديو من إعدادات التطبيق.") }
                return@execute
            }
            ui.post { status.text = "البحث عن النسخ المتطابقة تماماً…" }
            val twins = scanner.exactTwins(items)
            var lastUi = 0L
            var t0 = 0L
            var d0 = -1
            val sigs = scanner.signatures(items) { done, total ->
                val now = System.currentTimeMillis()
                if (d0 < 0) { d0 = done; t0 = now }
                if (now - lastUi > 400 || done == total) {
                    lastUi = now
                    val fresh = done - d0
                    val eta = if (fresh >= 10) ((now - t0) / fresh * (total - done) / 60000).toInt() else -1
                    val etaText = when {
                        eta < 0 -> ""
                        eta < 1 -> "\nالمتبقي أقل من دقيقة"
                        else -> "\nالمتبقي نحو $eta دقيقة"
                    }
                    ui.post {
                        progress.progress = if (total == 0) 100 else done * 100 / total
                        status.text = "تحليل المقاطع: $done من $total$etaText\n(ما يُحلَّل يُحفظ، فيكون الفحص التالي سريعاً)"
                    }
                }
            }
            if (scanner.cancelled.get()) {
                ui.post { finishScan("توقف الفحص. ما حُلِّل محفوظ، وتكمل الفحص من حيث توقفت."); }
                return@execute
            }
            ui.post { status.text = "مقارنة المقاطع والتحقق من التطابق…"; progress.progress = 0 }
            // مقاطع النسخ المتطابقة التي تعذّر تحليلها تُضاف ببيانات الملف فقط
            val all = ArrayList(sigs)
            val index = HashMap<Long, Int>()
            all.forEachIndexed { i, v -> index[v.id] = i }
            val exactPairs = ArrayList<Pair<Int, Int>>()
            for (ids in twins) {
                val idx = ids.map { id ->
                    index.getOrPut(id) {
                        val m = scanner.items[id]!!
                        all.add(VideoSig(id, m.durationMs, 0, 0, m.size, emptyList())); all.size - 1
                    }
                }
                for (k in 1 until idx.size) exactPairs.add(idx[0] to idx[k])
            }
            val fetcher = scanner.Fetcher()
            val matcher = Matcher(fetcher)
            val groups = try {
                matcher.group(all, Scanner.MATCH_THREADS, exactPairs) { i, n ->
                    if (i % 20 == 0 || i == n) ui.post {
                        progress.progress = if (n == 0) 100 else i * 100 / n
                        status.text = "التحقق من المقاطع المتشابهة: $i من $n"
                    }
                }
            } finally { fetcher.close() }
            val d = scanner.diag
            val diagText = buildString {
                append("تشخيص: مقاطع ${items.size} (من المعرض ${d.fromLibrary}، من المجلدات ${d.fromFolders}")
                append(if (d.allFiles) "، الوصول لكل الملفات مفعّل)" else "، الوصول لكل الملفات غير مفعّل)")
                append("، حُللت ${sigs.size}")
                append(" (محفوظة ${d.cached.get()}، سريعة ${d.fast.get()}، عادية ${d.slow.get()})")
                append("، تعذّرت قراءتها ${d.failed.get()}، لقطاتها قليلة ${d.fewFrames.get()}")
                append("، أزواج متشابهة فُحصت ${matcher.lastCandidates}، تأكد تطابقها ${matcher.lastVerified}")
                append("، نسخ متطابقة تماماً ${twins.sumOf { it.size - 1 }}")
                if (d.fastOff) append("، الطريقة السريعة أُوقفت لعدم دقتها")
                d.firstError?.let { append("\nأول خطأ: $it") }
            }
            ui.post { showGroups(groups, items.size, diagText) }
          } catch (t: Throwable) {
            val msg = (t.javaClass.simpleName + ": " + (t.message ?: "")).take(200)
            ui.post { finishScan("توقف الفحص بسبب خطأ، أرسل لي هذه الرسالة:\n$msg") }
          }
        }
    }

    private fun cancelScan() {
        scanner.cancelled.set(true)
        status.text = "جارٍ الإيقاف…"
    }

    private fun finishScan(msg: String) {
        scanning = false
        scanBtn.text = "بحث عن المكرر"
        progress.visibility = View.GONE
        updateFilesButton()
        status.text = msg
    }

    private var lastDiag = ""

    private fun showGroups(groups: List<DupGroup>, total: Int, diag: String = lastDiag) {
        lastDiag = diag
        rows.clear(); checked.clear()
        groups.forEachIndexed { i, g ->
            rows.add(Row.Header(i + 1, g))
            rows.add(Row.Item(g.keep, g, null))
            for ((v, r) in g.others) {
                rows.add(Row.Item(v, g, r))
                if (g.suggestDelete(v, r)) checked.add(v.id)
            }
        }
        adapter.notifyDataSetChanged()
        val dupCount = groups.sumOf { it.others.size }
        finishScan(
            (if (groups.isEmpty()) "فُحص $total مقطعاً، ولم يُعثر على مقاطع مكررة."
            else "فُحص $total مقطعاً: ${groups.size} مجموعة فيها $dupCount نسخة مكررة.\nحُدِّدت النسخ الأضعف تلقائياً؛ راجعها قبل الحذف، واضغط على الصورة لتشغيل المقطع.") +
                (if (diag.isNotEmpty()) "\n\n$diag" else "")
        )
        updateDeleteButton()
    }

    // ---------------- العرض ----------------

    private fun headerView(r: Row.Header, convert: View?): TextView {
        val tv = (convert as? TextView) ?: TextView(this).apply {
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(14), dp(8), dp(6))
            setBackgroundColor(Color.rgb(232, 236, 242))
        }
        tv.text = "المجموعة ${r.index} — ${r.group.others.size + 1} نسخ"
        return tv
    }

    private class ItemHolder(
        val root: LinearLayout, val check: CheckBox, val img: ImageView,
        val title: TextView, val info: TextView, val note: TextView,
    ) { var id = -1L }

    private fun itemView(r: Row.Item, convert: View?): View {
        val h = (convert?.tag as? ItemHolder) ?: run {
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(4), dp(6))
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            val check = CheckBox(this)
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.DKGRAY)
            }
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), 0, dp(8), 0) }
            val title = TextView(this).apply { textSize = 14f; setTypeface(typeface, Typeface.BOLD); maxLines = 2 }
            val info = TextView(this).apply { textSize = 13f }
            val note = TextView(this).apply { textSize = 13f }
            texts.addView(title); texts.addView(info); texts.addView(note)
            root.addView(check)
            root.addView(img, LinearLayout.LayoutParams(dp(110), dp(80)))
            root.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            ItemHolder(root, check, img, title, info, note).also { root.tag = it }
        }
        val v = r.v
        val m = scanner.items[v.id]
        h.id = v.id
        h.title.text = m?.name ?: "مقطع"
        h.info.text = String.format(
            Locale.US, "%s • %s • %s • %s",
            if (v.width > 0) "${v.width}×${v.height}" else "نسخة مطابقة تماماً",
            sizeText(v.sizeBytes), durText(v.durationMs), rateText(v.bitrate)
        )
        val match = r.match
        if (match == null) {
            h.note.text = "✓ الأفضل جودة في المجموعة — يُحتفظ به"
            h.note.setTextColor(Color.rgb(20, 120, 40))
        } else {
            val parts = ArrayList<String>()
            parts.add("تطابق ${match.similarity}%")
            if (match.lowConfidence) parts.add("الصورة شبه ثابتة: تأكد بالاستماع قبل الحذف")
            if (match.partial && match.b === v) parts.add(
                "مقطع مقتطع من مقطع أطول: مدته ${durText(v.durationMs)} من أصل ${durText(match.a.durationMs)}، يبدأ عند ${durText(match.offsetMs)}")
            if (match.partial && match.a === v) parts.add(
                "مقطع أطول (${durText(v.durationMs)}) يحوي المقطع القصير (${durText(match.b.durationMs)}) عند ${durText(match.offsetMs)}")
            if (m != null && !m.inLibrary) parts.add("خارج المعرض")
            if (!r.group.suggestDelete(v, match) && !match.lowConfidence) parts.add("لم تُحدَّد تلقائياً")
            h.note.text = parts.joinToString(" • ")
            h.note.setTextColor(if (match.lowConfidence) Color.rgb(180, 90, 0) else Color.DKGRAY)
        }
        h.check.setOnCheckedChangeListener(null)
        h.check.isChecked = v.id in checked
        h.check.setOnCheckedChangeListener { _, c ->
            if (c) checked.add(v.id) else checked.remove(v.id)
            updateDeleteButton()
        }
        h.img.setOnClickListener { m?.let { play(it) } }
        loadThumb(h, v.id)
        return h.root
    }

    private fun loadThumb(h: ItemHolder, id: Long) {
        val cached = thumbs.get(id)
        if (cached != null) { h.img.setImageBitmap(cached); return }
        h.img.setImageDrawable(null)
        val m = scanner.items[id] ?: return
        thumbPool.execute {
            val b = try {
                if (m.inLibrary) contentResolver.loadThumbnail(m.uri, Size(240, 180), null)
                else ThumbnailUtils.createVideoThumbnail(File(m.path!!), Size(240, 180), null)
            } catch (t: Throwable) { null }
            if (b != null) {
                thumbs.put(id, b)
                ui.post { if (h.id == id) h.img.setImageBitmap(b) }
            }
        }
    }

    private fun play(m: MediaItem) {
        // الملفات خارج المعرض تُفتح عبر موفّر خاص بالتطبيق
        val uri = if (m.inLibrary) m.uri else FileShareProvider.uriFor(this, m.path!!)
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (t: Throwable) {
            Toast.makeText(this, "لا يوجد تطبيق لتشغيل المقطع", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateDeleteButton() {
        val size = rows.filterIsInstance<Row.Item>().filter { it.v.id in checked }.distinctBy { it.v.id }.sumOf { it.v.sizeBytes }
        deleteBtn.text = if (checked.isEmpty()) "حذف المحدد" else "حذف المحدد (${checked.size} مقطع، ${sizeText(size)})"
        deleteBtn.isEnabled = checked.isNotEmpty() && !scanning
    }

    // ---------------- الحذف ----------------

    private fun confirmDelete() {
        val ids = checked.toList()
        if (ids.isEmpty()) return
        // لا نسمح بحذف كل نسخ مجموعة واحدة
        for (row in rows.filterIsInstance<Row.Header>()) {
            val all = listOf(row.group.keep.id) + row.group.others.map { it.first.id }
            if (all.all { it in checked }) {
                AlertDialog.Builder(this).setMessage("حدّدت كل النسخ في المجموعة ${row.index}. اترك نسخة واحدة على الأقل.")
                    .setPositiveButton("حسناً", null).show()
                return
            }
        }
        val outside = ids.count { scanner.items[it]?.inLibrary == false }
        val inside = ids.size - outside
        val msg = buildString {
            if (inside > 0) append(
                if (Build.VERSION.SDK_INT >= 30) "$inside مقطع من المعرض ستُنقل إلى سلة المحذوفات في النظام، وسيطلب منك أندرويد التأكيد."
                else "$inside مقطع من المعرض ستُحذف نهائياً من الهاتف."
            )
            if (outside > 0) {
                if (isNotEmpty()) append("\n\n")
                append("تنبيه: $outside مقطع خارج المعرض ستُحذف نهائياً ولا تذهب إلى سلة المحذوفات، ولا يمكن استرجاعها.")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("حذف ${ids.size} مقطع؟")
            .setMessage(msg)
            .setPositiveButton("متابعة") { _, _ -> doDelete(ids) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun doDelete(all: List<Long>) {
        // الملفات خارج المعرض: حذف مباشر نهائي (حذّرنا المستخدم قبلها)
        val outside = all.filter { scanner.items[it]?.inLibrary == false }
        if (outside.isNotEmpty()) {
            val gone = outside.filter { id -> try { File(scanner.items[id]!!.path!!).delete() } catch (_: Throwable) { false } }
            if (gone.size < outside.size) Toast.makeText(this, "تعذّر حذف ${outside.size - gone.size} مقطع", Toast.LENGTH_LONG).show()
            removeDeleted(gone)
        }
        val ids = all.filter { scanner.items[it]?.inLibrary == true }
        if (ids.isEmpty()) return
        val uris = ids.mapNotNull { scanner.items[it]?.uri }
        pendingDelete = ids
        if (Build.VERSION.SDK_INT >= 30) {
            val pi = MediaStore.createTrashRequest(contentResolver, uris, true)
            startIntentSenderForResult(pi.intentSender, 42, null, 0, 0, 0)
        } else {
            val done = ArrayList<Long>()
            for (id in ids) {
                val u = scanner.items[id]?.uri ?: continue
                try {
                    contentResolver.delete(u, null, null); done.add(id)
                } catch (e: RecoverableSecurityException) {
                    pendingDelete = listOf(id)
                    startIntentSenderForResult(e.userAction.actionIntent.intentSender, 43, null, 0, 0, 0)
                    break
                } catch (t: Throwable) { }
            }
            removeDeleted(done)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        if (requestCode == 42) removeDeleted(pendingDelete)
        if (requestCode == 43) doDelete(pendingDelete)
    }

    private fun removeDeleted(ids: List<Long>) {
        if (ids.isEmpty()) return
        val gone = ids.toSet()
        scanner.forget(gone)
        checked.removeAll(gone)
        // إعادة بناء المجموعات بدون المحذوف
        val newRows = ArrayList<Row>()
        var idx = 0
        val groups = rows.filterIsInstance<Row.Header>().map { it.group }
        for (g in groups) {
            val remaining = (listOf(g.keep) + g.others.map { it.first }).filter { it.id !in gone }
            if (remaining.size < 2) continue
            idx++
            val ng = DupGroup(if (g.keep.id in gone) remaining.first() else g.keep, g.others.filter { it.first.id !in gone })
            newRows.add(Row.Header(idx, ng))
            newRows.add(Row.Item(ng.keep, ng, null))
            ng.others.forEach { (v, r) -> if (v.id != ng.keep.id) newRows.add(Row.Item(v, ng, r)) }
        }
        rows.clear(); rows.addAll(newRows)
        adapter.notifyDataSetChanged()
        updateDeleteButton()
        status.text = "حُذف ${ids.size} مقطع. بقيت $idx مجموعة."
    }

    // ---------------- أدوات ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun sizeText(b: Long): String =
        if (b >= 1L shl 30) String.format(Locale.US, "%.2f جيجا", b / 1073741824.0)
        else String.format(Locale.US, "%.1f ميجا", b / 1048576.0)

    private fun durText(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    private fun rateText(bps: Long): String = String.format(Locale.US, "%.1f م.ب/ث", bps / 1_000_000.0)
}
