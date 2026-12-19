package com.example.booxnotes

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import java.io.File
import kotlin.math.abs
import kotlin.math.min

class MainActivity : Activity() {

    private lateinit var surface: SurfaceView
    private lateinit var pageLabel: TextView
    private lateinit var btnAddNote: Button
    private lateinit var btnToggleNotes: Button

    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var store: Store? = null
    private var currentUri: Uri? = null
    private var pageIndex = 0

    private var pageBitmap: Bitmap? = null
    private val pageRect = RectF()

    private var touchHelper: TouchHelper? = null
    private var addNoteMode = false
    private var notesVisible = true

    private var downX = 0f
    private var downY = 0f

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
                initPen()
                if (renderer != null) showPage(pageIndex) else redraw()
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {}
        })

        surface.setOnTouchListener { _, e ->
            // Ngón tay: chạm = mở/đặt ghi chú, vuốt ngang = lật trang. Bút xử lý bởi Onyx SDK.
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

        // Mở lại file đọc gần nhất
        val prefs = getSharedPreferences("p", MODE_PRIVATE)
        prefs.getString("uri", null)?.let {
            try { openPdf(Uri.parse(it), prefs.getInt("page", 0)) } catch (e: Exception) { }
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun btn(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text; isAllCaps = false; setOnClickListener { onClick() }
            bar.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        btn("Mở PDF") { pickPdf() }
        btn("◀") { goPage(-1) }
        pageLabel = TextView(this).apply { gravity = Gravity.CENTER; text = "-/-" }
        bar.addView(pageLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btn("▶") { goPage(1) }
        btnAddNote = btn("＋Ghi chú") { toggleAddNote() }
        btnToggleNotes = btn("Ẩn ghi chú") { toggleNotes() }
        btn("Hoàn tác") { undo() }

        surface = SurfaceView(this)
        root.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(surface, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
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
            d.strokes.removeAt(d.strokes.size - 1)
            store?.save(); redraw()
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- Bút BOOX

    private val callback = object : RawInputCallback() {
        override fun onBeginRawDrawing(b: Boolean, p: TouchPoint) {}
        override fun onEndRawDrawing(b: Boolean, p: TouchPoint) {}
        override fun onRawDrawingTouchPointMoveReceived(p: TouchPoint) {}
        override fun onRawDrawingTouchPointListReceived(list: TouchPointList) {
            runOnUiThread { addStroke(list) }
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
        s.save()
        redraw()
    }

    /** Tẩy bằng đầu tẩy của bút: xoá nét nào có điểm nằm gần đường tẩy. */
    private fun eraseWith(list: TouchPointList) {
        val s = store ?: return
        val d = s.page(pageIndex)
        val w = pageRect.width()
        val h = pageRect.height()
        val r = 20f * density
        val er = list.points
        val removed = d.strokes.removeAll { stroke ->
            stroke.any { p ->
                val sx = pageRect.left + p.x * w
                val sy = pageRect.top + p.y * h
                er.any { e -> abs(e.x - sx) < r && abs(e.y - sy) < r }
            }
        }
        if (removed) { s.save(); redraw() }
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
            renderer?.close(); pfd?.close()
            val d = contentResolver.openFileDescriptor(uri, "r") ?: return
            pfd = d
            renderer = PdfRenderer(d)
            currentUri = uri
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
    }

    private fun redraw() {
        if (!surface.holder.surface.isValid) return
        val c = surface.holder.lockCanvas() ?: return
        try {
            c.drawColor(Color.WHITE)
            pageBitmap?.let { c.drawBitmap(it, null, pageRect, null) }
            val d = store?.page(pageIndex) ?: return
            val w = pageRect.width()
            val h = pageRect.height()
            for (s in d.strokes) {
                val path = Path()
                s.forEachIndexed { idx, p ->
                    val x = pageRect.left + p.x * w
                    val y = pageRect.top + p.y * h
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                c.drawPath(path, strokePaint)
            }
            if (notesVisible) {
                for (n in d.notes) {
                    val x = pageRect.left + n.x * w
                    val y = pageRect.top + n.y * h
                    val rr = RectF(x, y, x + noteSize, y + noteSize)
                    c.drawRect(rr, noteFill)
                    c.drawRect(rr, noteBorder)
                    // vài gạch ngang giống tờ giấy ghi chú
                    for (k in 1..3) {
                        val ly = y + noteSize * k / 4f
                        c.drawLine(x + 8f, ly, x + noteSize - 8f, ly, noteBorder)
                    }
                }
            }
        } finally {
            surface.holder.unlockCanvasAndPost(c)
        }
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
            redraw()
            editNote(n)
            return
        }
        if (!notesVisible) return
        val hit = d.notes.lastOrNull {
            val nx = pageRect.left + it.x * pageRect.width()
            val ny = pageRect.top + it.y * pageRect.height()
            x >= nx - 10f && x <= nx + noteSize + 10f && y >= ny - 10f && y <= ny + noteSize + 10f
        }
        if (hit != null) editNote(hit)
    }

    private fun editNote(n: Note) {
        val s = store ?: return
        touchHelper?.setRawDrawingEnabled(false)   // nhường bút cho hộp thoại
        val et = EditText(this).apply {
            setText(n.text)
            gravity = Gravity.TOP or Gravity.START
            minLines = 10
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            val pad = (12 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val sv = ScrollView(this).apply { addView(et) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Ghi chú")
            .setView(sv)
            .setPositiveButton("Lưu") { _, _ -> n.text = et.text.toString() }
            .setNeutralButton("Xoá") { _, _ -> n.text = "" }
            .setNegativeButton("Đóng", null)
            .setOnDismissListener {
                if (n.text.isBlank()) s.page(pageIndex).notes.remove(n)
                s.save()
                touchHelper?.setRawDrawingEnabled(true)
                redraw()
            }
            .create()
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dlg.show()
    }

    // ---------------------------------------------------------------- Vòng đời

    override fun onPause() {
        super.onPause()
        store?.save()
        touchHelper?.setRawDrawingEnabled(false)
    }

    override fun onResume() {
        super.onResume()
        touchHelper?.setRawDrawingEnabled(true)
        redraw()
    }

    override fun onDestroy() {
        super.onDestroy()
        touchHelper?.closeRawDrawing()
        renderer?.close()
        pfd?.close()
    }
}
