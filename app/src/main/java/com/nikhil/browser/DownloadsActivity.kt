package com.nikhil.browser

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*

class DownloadsActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var adapter: BaseAdapter
    private lateinit var empty: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E1116.toInt())
        }
        root.addView(TextView(this).apply {
            text = "⚡ Downloads"
            textSize = 20f
            setTextColor(0xFFE6EDF3.toInt())
            setBackgroundColor(0xFF161B22.toInt())
            setPadding((18 * d).toInt(), (16 * d).toInt(), (18 * d).toInt(), (16 * d).toInt())
        })
        empty = TextView(this).apply {
            text = "No downloads yet.\nTap any download link in the browser — it will use up to 8 parallel connections."
            setTextColor(0xFF8B949E.toInt()); gravity = Gravity.CENTER
            setPadding((24 * d).toInt(), (60 * d).toInt(), (24 * d).toInt(), 0)
        }
        root.addView(empty)
        val list = ListView(this).apply { divider = null }
        adapter = object : BaseAdapter() {
            override fun getCount() = Downloads.tasks.size
            override fun getItem(p: Int) = Downloads.tasks[p]
            override fun getItemId(p: Int) = Downloads.tasks[p].id.toLong()
            override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
                val t = Downloads.tasks[p]
                val box = (cv as? LinearLayout) ?: LinearLayout(this@DownloadsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((18 * d).toInt(), (12 * d).toInt(), (18 * d).toInt(), (12 * d).toInt())
                    addView(TextView(context).apply { setTextColor(0xFFE6EDF3.toInt()); textSize = 15f; maxLines = 2 })
                    addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100; progressTintList = android.content.res.ColorStateList.valueOf(0xFF3DDC97.toInt())
                    })
                    addView(TextView(context).apply { setTextColor(0xFF8B949E.toInt()); textSize = 12.5f })
                }
                (box.getChildAt(0) as TextView).text = t.fileName
                val pb = box.getChildAt(1) as ProgressBar
                val running = t.state == DownloadTask.State.RUNNING || t.state == DownloadTask.State.STARTING
                pb.visibility = if (running) View.VISIBLE else View.GONE
                pb.isIndeterminate = t.percent < 0
                if (t.percent >= 0) pb.progress = t.percent
                (box.getChildAt(2) as TextView).text = t.statusLine()
                return box
            }
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, p, _ ->
            val t = Downloads.tasks[p]
            if (t.state == DownloadTask.State.DONE) {
                try { startActivity(DownloadService.openIntent(this, t)) }
                catch (_: Exception) { Toast.makeText(this, "No app to open this file (saved in Downloads/Stealth)", Toast.LENGTH_LONG).show() }
            }
        }
        list.setOnItemLongClickListener { _, _, p, _ ->
            val t = Downloads.tasks[p]
            if (t.state == DownloadTask.State.RUNNING || t.state == DownloadTask.State.STARTING) {
                t.cancelled = true
                Toast.makeText(this, "Cancelling…", Toast.LENGTH_SHORT).show()
            } else Downloads.tasks.remove(t)
            true
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private val tick = object : Runnable {
        override fun run() {
            empty.visibility = if (Downloads.tasks.isEmpty()) View.VISIBLE else View.GONE
            adapter.notifyDataSetChanged()
            handler.postDelayed(this, 700)
        }
    }

    override fun onResume() { super.onResume(); handler.post(tick) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }
}
