package com.example.booxnotes

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity() {

    private lateinit var mainLayout: LinearLayout
    private lateinit var editorPanel: LinearLayout
    private lateinit var editText: EditText
    private lateinit var surface: SurfaceView
    private lateinit var pageLabel: TextView
    private lateinit var btnAddNote: Button
    private lateinit var btnToggleNotes: Button
    private lateinit var btnMode: Button

    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var store: Store? = null
    private var pageIndex = 0

    private var pageBitmap: Bitmap? = null
    private val pageRect = RectF()

    // Bản vẽ gộp (trang + nét + ghi chú) giữ trong bộ nhớ để cập nhật từng vùng nhỏ lên màn hình
    private var composite: Bitmap? = null
    private var compCanvas: Canvas? = null

    private var touchHelper: TouchHelper? = null
    private var addNoteMode = false
    private var notesVisible = true
    private var eraserMode = false

    private var editingNote: Note? = null
    private var editingPage = 0

    private var downX = 0f
    private var downY = 0f

    private val handler = Handler(Looper.getMainLooper())
    private val density get() = resources.displayMetrics.density
    private val noteSize get() = 40f * density

    private val strokePaint = Paint().apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 3f
        isAntiAlias = true; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val noteFill = Paint().apply { color = Color.rgb(225, 225, 225); style = Paint.Style.FILL }
    private val noteBorder = Paint().apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 3f
    }

    // ---------------------------------------------------------------- UI

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()

        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                if (editingNote != null) return
                initPen()
                setViewMode("GU")
                if (renderer != null) showPage(pageIndex) else redraw()
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {}
        })

        surface.setOnTouchListener { _, e ->
            // Ngón tay: chạm = mở/đặt ghi chú, vuốt ngang = lật trang. Bút do Onyx SDK xử lý.
            if (e.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y }
                    MotionEvent.ACTION_UP -> {
                        val dx = e.x - downX
                        val dy = e.y - downY
                        if (abs(dx) > 200 && abs(dy) < 150) goPage(if (dx < 0) 1 else -1)
                        else if (abs(dx) < 30 && abs(dy) < 30) onTap(e.x, e.y)
                    }
                }
            }
            true
        }

        val prefs = getSharedPreferences("p", MODE_PRIVATE)
        prefs.getString("uri", null)?.let {
            try { openPdf(Uri.parse(it), prefs.getInt("page", 0)) } catch (e: Exception) { }
        }
    }

    private fun buildUi() {
        val frame = FrameLayout(this)
        mainLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun btn(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text; isAllCaps = false; textSize = 14f
            setOnClickListener { onClick() }
            bar.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        btn("Mở PDF") { pickPdf() }
        btn("◀") { goPage(-1) }
        pageLabel = TextView(this).apply { gravity = Gravity.CENTER; text = "-/-" }
        bar.addView(pageLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btn("▶") { goPage(1) }
        btnMode = btn("Bút") { toggleMode() }
        btn("Hoàn tác") { undo() }
        btnAddNote = btn("＋Ghi chú") { toggleAddNote() }
        btnToggleNotes = btn("Ẩn ghi chú") { toggleNotes() }
        btn("Làm mới") { fullRefresh() }

        surface = SurfaceView(this)
        mainLayout.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        mainLayout.addView(surface, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        frame.addView(mainLayout, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        buildEditor()
        frame.addView(editorPanel, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(frame)
    }

    /** Trình soạn ghi chú toàn màn hình (thay cho hộp thoại nhỏ). */
    private fun buildEditor() {
        editorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
            isClickable = true
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Ghi chú"; textSize = 20f
            setPadding((16 * density).toInt(), 0, 0, 0)
        }
        top.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun eb(t: String, f: () -> Unit) {
            val b = Button(this).apply {
                text = t; isAllCaps = false; textSize = 18f
                setOnClickListener { f() }
            }
            top.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        eb("Lưu") { closeEditor(save = true, delete = false) }
        eb("Xoá") { closeEditor(save = false, delete = true) }
        eb("Huỷ") { closeEditor(save = false, delete = false) }

        editText = EditText(this).apply {
            gravity = Gravity.TOP or Gravity.START
            textSize = 22f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setBackgroundColor(Color.WHITE)
            val pad = (20 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        editorPanel.addView(top, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        editorPanel.addView(editText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun toggleMode() {
        eraserMode = !eraserMode
        btnMode.text = if (eraserMode) "Tẩy" else "Bút"
    }

    private fun toggleAddNote() {
        if (store == null) { toast("Hãy mở một file PDF trước"); return }
        addNoteMode = !addNoteMode
        btnAddNote.text = if (addNoteMode) "Chạm vào trang…" else "＋Ghi chú"
    }

    private fun toggleNotes() {
        notesVisible = !notesVisible
        btnToggleNotes.text = if (notesVisible) "Ẩn ghi chú" else "Hiện ghi chú"
        redraw()
    }

    private fun undo() {
        val d = store?.page(pageIndex) ?: return
        if (d.strokes.isNotEmpty()) {
            val st = d.strokes.removeAt(d.strokes.size - 1)
            rebuildComposite()
            pushToScreen(boundsOf(st))
            scheduleSave()
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- E-ink (an toàn nếu máy không hỗ trợ)

    private fun updateMode(name: String): Any? = try {
        Class.forName("com.onyx.android.sdk.api.device.epd.UpdateMode")
            .enumConstants?.firstOrNull { (it as Enum<*>).name == name }
    } catch (e: Throwable) { null }

    private fun setViewMode(name: String) {
        try {
            val epd = Class.forName("com.onyx.android.sdk.api.device.epd.EpdController")
            val um = Class.forName("com.onyx.android.sdk.api.device.epd.UpdateMode")
            val mode = updateMode(name) ?: return
            epd.getMethod("setViewDefaultUpdateMode", View::class.java, um).invoke(null, surface, mode)
        } catch (e: Throwable) { }
    }

    /** Làm mới toàn màn hình để xoá bóng mờ. */
    private fun fullRefresh() {
        try {
            val epd = Class.forName("com.onyx.android.sdk.api.device.epd.EpdController")
            val um = Class.forName("com.onyx.android.sdk.api.device.epd.UpdateMode")
            val mode = updateMode("GC") ?: return
            epd.getMethod("refreshScreen", View::class.java, um).invoke(null, surface, mode)
        } catch (e: Throwable) { }
    }

    // ---------------------------------------------------------------- Bút BOOX

    private val callback = object : RawInputCallback() {
        override fun onBeginRawDrawing(b: Boolean, p: TouchPoint) {}
        override fun onEndRawDrawing(b: Boolean, p: TouchPoint) {}
        override fun onRawDrawingTouchPointMoveReceived(p: TouchPoint) {}
        override fun onRawDrawingTouchPointListReceived(list: TouchPointList) {
            runOnUiThread { if (eraserMode) eraseWith(list) else addStroke(list) }
        }
        override fun onBeginRawErasing(b: Boolean, p: TouchPoint) {}
        override fun onEndRawErasing(b: Boolean, p: TouchPoint) {}
        override fun onRawErasingTouchPointMoveReceived(p: TouchPoint) {}
        override fun onRawErasingTouchPointListReceived(list: TouchPointList) {
            runOnUiThread { eraseWith(list) }
        }
    }

    private fun initPen() {
        val limit = Rect()
        surface.getLocalVisibleRect(limit)
        if (touchHelper == null) touchHelper = TouchHelper.create(surface, callback)
        touchHelper!!
            .setStrokeWidth(3f)
            .setLimitRect(limit, ArrayList<Rect>())
            .openRawDrawing()
        touchHelper!!.setRawDrawingEnabled(true)
    }

    private fun addStroke(list: TouchPointList) {
        val s = store ?: return
        val w = pageRect.width()
        val h = pageRect.height()
        if (w <= 0f || h <= 0f) return
        val pts = list.points.map { PointF((it.x - pageRect.left) / w, (it.y - pageRect.top) / h) }
        if (pts.size < 2) return
        s.page(pageIndex).strokes.add(pts)
        // Chỉ vẽ nét mới vào bản gộp và đẩy đúng vùng nhỏ đó lên màn hình
        compCanvas?.let { drawStrokeOn(it, pts) }
        pushToScreen(boundsOf(pts))
        scheduleSave()
    }

    /** Tẩy: xoá nét nào có điểm nằm gần đường tẩy. */
    private fun eraseWith(list: TouchPointList) {
        val s = store ?: return
        val d = s.page(pageIndex)
        val er = list.points
        if (er.isEmpty()) return
        val r = 20f * density
        var dirty = Rect(Int.MAX_VALUE, Int.MAX_VALUE, Int.MIN_VALUE, Int.MIN_VALUE)
        var removedAny = false
        val it = d.strokes.iterator()
        while (it.hasNext()) {
            val st = it.next()
            if (strokeHit(st, er, r)) {
                it.remove(); removedAny = true
                dirty.union(boundsOf(st))
            }
        }
        // vùng mực thô do SDK vẽ trong lúc tẩy cũng cần được vẽ đè lại
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (e in er) { minX = min(minX, e.x); minY = min(minY, e.y); maxX = max(maxX, e.x); maxY = max(maxY, e.y) }
        val pad = (12 * density).toInt()
        dirty.union(Rect(minX.toInt() - pad, minY.toInt() - pad, maxX.toInt() + pad, maxY.toInt() + pad))
        if (removedAny) { rebuildComposite(); scheduleSave() }
        pushToScreen(dirty)
    }

    private fun strokeHit(stroke: List<PointF>, er: List<TouchPoint>, r: Float): Boolean {
        val w = pageRect.width()
        val h = pageRect.height()
        for (p in stroke) {
            val sx = pageRect.left + p.x * w
            val sy = pageRect.top + p.y * h
            for (e in er) if (abs(e.x - sx) < r && abs(e.y - sy) < r) return true
        }
        return false
    }

    private fun boundsOf(stroke: List<PointF>): Rect {
        val w = pageRect.width()
        val h = pageRect.height()
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (p in stroke) {
            val x = pageRect.left + p.x * w
            val y = pageRect.top + p.y * h
            minX = min(minX, x); minY = min(minY, y); maxX = max(maxX, x); maxY = max(maxY, y)
        }
        val pad = (8 * density).toInt()
        return Rect(minX.toInt() - pad, minY.toInt() - pad, maxX.toInt() + pad, maxY.toInt() + pad)
    }

    // ---------------------------------------------------------------- Lưu (nền, gộp nhiều lần)

    private val saveRunnable = Runnable {
        val s = store ?: return@Runnable
        val json = s.toJsonString()
        thread { s.writeText(json) }
    }

    private fun scheduleSave() {
        handler.removeCallbacks(saveRunnable)
        handler.postDelayed(saveRunnable, 1000)
    }

    private fun saveNow() {
        handler.removeCallbacks(saveRunnable)
        store?.save()
    }

    // ---------------------------------------------------------------- PDF

    private fun pickPdf() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/pdf"
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(i, 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { }
            openPdf(uri, 0)
        }
    }

    private fun openPdf(uri: Uri, startPage: Int) {
        try {
            saveNow()
            renderer?.close(); pfd?.close()
            val d = contentResolver.openFileDescriptor(uri, "r") ?: return
            pfd = d
            renderer = PdfRenderer(d)
            store = Store(File(filesDir, "ann_" + uri.toString().hashCode() + ".json")).also { it.load() }
            getSharedPreferences("p", MODE_PRIVATE).edit().putString("uri", uri.toString()).apply()
            showPage(startPage)
        } catch (e: Exception) {
            toast("Không mở được PDF: " + e.message)
        }
    }

    private fun goPage(delta: Int) {
        val r = renderer ?: return
        val n = pageIndex + delta
        if (n < 0 || n >= r.pageCount) return
        showPage(n)
    }

    private fun showPage(i: Int) {
        val r = renderer ?: return
        val vw = surface.width
        val vh = surface.height
        if (vw == 0 || vh == 0) return
        pageIndex = i.coerceIn(0, r.pageCount - 1)
        r.openPage(pageIndex).use { page ->
            val scale = min(vw.toFloat() / page.width, vh.toFloat() / page.height)
            val bw = (page.width * scale).toInt()
            val bh = (page.height * scale).toInt()
            val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            pageBitmap?.recycle()
            pageBitmap = bmp
            val left = (vw - bw) / 2f
            val top = (vh - bh) / 2f
            pageRect.set(left, top, left + bw, top + bh)
        }
        pageLabel.text = "${pageIndex + 1}/${r.pageCount}"
        getSharedPreferences("p", MODE_PRIVATE).edit().putInt("page", pageIndex).apply()
        redraw()
        fullRefresh()
    }

    // ---------------------------------------------------------------- Vẽ

    private fun ensureComposite(): Boolean {
        val w = surface.width
        val h = surface.height
        if (w == 0 || h == 0) return false
        val c = composite
        if (c == null || c.width != w || c.height != h) {
            c?.recycle()
            val nb = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            composite = nb
            compCanvas = Canvas(nb)
        }
        return true
    }

    private fun rebuildComposite() {
        if (!ensureComposite()) return
        val c = compCanvas ?: return
        c.drawColor(Color.WHITE)
        pageBitmap?.let { c.drawBitmap(it, null, pageRect, null) }
        val d = store?.page(pageIndex) ?: return
        for (s in d.strokes) drawStrokeOn(c, s)
        if (notesVisible) for (n in d.notes) drawNoteOn(c, n)
    }

    private fun drawStrokeOn(c: Canvas, s: List<PointF>) {
        if (s.isEmpty()) return
        val w = pageRect.width()
        val h = pageRect.height()
        val path = Path()
        var px = 0f
        var py = 0f
        s.forEachIndexed { i, p ->
            val x = pageRect.left + p.x * w
            val y = pageRect.top + p.y * h
            if (i == 0) path.moveTo(x, y)
            else path.quadTo(px, py, (x + px) / 2f, (y + py) / 2f)   // làm mượt nét
            px = x; py = y
        }
        path.lineTo(px, py)
        c.drawPath(path, strokePaint)
    }

    private fun drawNoteOn(c: Canvas, n: Note) {
        val x = pageRect.left + n.x * pageRect.width()
        val y = pageRect.top + n.y * pageRect.height()
        val rr = RectF(x, y, x + noteSize, y + noteSize)
        c.drawRect(rr, noteFill)
        c.drawRect(rr, noteBorder)
        for (k in 1..3) {
            val ly = y + noteSize * k / 4f
            c.drawLine(x + 8f, ly, x + noteSize - 8f, ly, noteBorder)
        }
    }

    /** Đẩy bản gộp lên màn hình; truyền vùng nhỏ để cập nhật nhanh. */
    private fun pushToScreen(dirty: Rect? = null) {
        if (!surface.holder.surface.isValid) return
        val comp = composite ?: return
        var region: Rect? = null
        if (dirty != null) {
            region = Rect(dirty)
            if (!region.intersect(Rect(0, 0, surface.width, surface.height))) return
        }
        val c = (if (region == null) surface.holder.lockCanvas() else surface.holder.lockCanvas(region)) ?: return
        try {
            c.drawBitmap(comp, 0f, 0f, null)
        } finally {
            surface.holder.unlockCanvasAndPost(c)
        }
    }

    private fun redraw() {
        rebuildComposite()
        pushToScreen(null)
    }

    // ---------------------------------------------------------------- Sticky note

    private fun onTap(x: Float, y: Float) {
        val s = store ?: return
        val d = s.page(pageIndex)
        if (addNoteMode) {
            addNoteMode = false
            btnAddNote.text = "＋Ghi chú"
            if (!pageRect.contains(x, y)) return
            val n = Note(
                System.currentTimeMillis(),
                ((x - pageRect.left) / pageRect.width()).coerceIn(0f, 1f),
                ((y - pageRect.top) / pageRect.height()).coerceIn(0f, 1f),
                ""
            )
            d.notes.add(n)
            notesVisible = true
            btnToggleNotes.text = "Ẩn ghi chú"
            showEditor(n)
            return
        }
        if (!notesVisible) return
        val hit = d.notes.lastOrNull {
            val nx = pageRect.left + it.x * pageRect.width()
            val ny = pageRect.top + it.y * pageRect.height()
            x >= nx - 10f && x <= nx + noteSize + 10f && y >= ny - 10f && y <= ny + noteSize + 10f
        }
        if (hit != null) showEditor(hit)
    }

    private fun showEditor(n: Note) {
        editingNote = n
        editingPage = pageIndex
        // Tắt hẳn lớp vẽ của bút để không chặn cảm ứng của giao diện
        touchHelper?.setRawDrawingEnabled(false)
        touchHelper?.closeRawDrawing()
        editText.setText(n.text)
        editText.setSelection(editText.text.length)
        mainLayout.visibility = View.GONE
        editorPanel.visibility = View.VISIBLE
    }

    private fun closeEditor(save: Boolean, delete: Boolean) {
        val n = editingNote ?: return
        val d = store?.page(editingPage)
        if (d != null) {
            if (delete) d.notes.remove(n)
            else if (save) n.text = editText.text.toString()
            if (n.text.isBlank()) d.notes.remove(n)
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(editText.windowToken, 0)
        editingNote = null
        editorPanel.visibility = View.GONE
        mainLayout.visibility = View.VISIBLE   // SurfaceView tạo lại -> surfaceChanged sẽ bật lại bút
        saveNow()
        surface.post {
            if (editingNote == null) { initPen(); redraw() }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (editingNote != null) closeEditor(save = true, delete = false)
        else super.onBackPressed()
    }

    // ---------------------------------------------------------------- Vòng đời

    override fun onPause() {
        super.onPause()
        saveNow()
        touchHelper?.setRawDrawingEnabled(false)
    }

    override fun onResume() {
        super.onResume()
        if (editingNote == null) {
            touchHelper?.setRawDrawingEnabled(true)
            redraw()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        touchHelper?.closeRawDrawing()
        renderer?.close()
        pfd?.close()
    }
}
