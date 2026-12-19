package com.example.booxnotes

import android.graphics.PointF
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Toạ độ lưu dạng chuẩn hoá 0..1 theo kích thước trang. */
class Note(val id: Long, var x: Float, var y: Float, var text: String)

class PageData {
    val strokes = mutableListOf<List<PointF>>()
    val notes = mutableListOf<Note>()
}

/** Lưu nét viết + ghi chú vào file JSON riêng cho mỗi PDF (không sửa file PDF gốc). */
class Store(private val file: File) {
    private val pages = HashMap<Int, PageData>()

    fun page(i: Int): PageData = pages.getOrPut(i) { PageData() }

    fun save() = writeText(toJsonString())

    @Synchronized
    fun writeText(text: String) {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(file)
    }

    fun toJsonString(): String {
        val root = JSONObject()
        val pj = JSONObject()
        for ((idx, d) in pages) {
            val o = JSONObject()
            val sArr = JSONArray()
            for (s in d.strokes) {
                val flat = JSONArray()
                for (p in s) { flat.put(p.x.toDouble()); flat.put(p.y.toDouble()) }
                sArr.put(flat)
            }
            val nArr = JSONArray()
            for (n in d.notes) {
                nArr.put(JSONObject().put("id", n.id).put("x", n.x.toDouble())
                    .put("y", n.y.toDouble()).put("text", n.text))
            }
            o.put("strokes", sArr).put("notes", nArr)
            pj.put(idx.toString(), o)
        }
        root.put("pages", pj)
        return root.toString()
    }

    fun load() {
        pages.clear()
        if (!file.exists()) return
        try {
            val pj = JSONObject(file.readText()).getJSONObject("pages")
            for (key in pj.keys()) {
                val o = pj.getJSONObject(key)
                val d = page(key.toInt())
                val sArr = o.getJSONArray("strokes")
                for (i in 0 until sArr.length()) {
                    val flat = sArr.getJSONArray(i)
                    val pts = ArrayList<PointF>()
                    var j = 0
                    while (j + 1 < flat.length()) {
                        pts.add(PointF(flat.getDouble(j).toFloat(), flat.getDouble(j + 1).toFloat()))
                        j += 2
                    }
                    d.strokes.add(pts)
                }
                val nArr = o.getJSONArray("notes")
                for (i in 0 until nArr.length()) {
                    val n = nArr.getJSONObject(i)
                    d.notes.add(Note(n.getLong("id"), n.getDouble("x").toFloat(),
                        n.getDouble("y").toFloat(), n.getString("text")))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
