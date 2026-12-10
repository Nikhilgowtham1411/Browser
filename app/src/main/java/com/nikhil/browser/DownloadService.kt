package com.nikhil.browser

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.FileProvider
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger

class DownloadService : Service() {

    companion object {
        const val CH = "downloads"
        const val CH_DONE = "downloads_done"
        const val FG_ID = 1
        const val ACTION_CANCEL = "cancel"

        fun start(ctx: Context, task: DownloadTask) {
            Downloads.tasks.add(0, task)
            val i = Intent(ctx, DownloadService::class.java).putExtra("id", task.id)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun mimeFor(name: String, given: String?): String {
            if (!given.isNullOrBlank() && given != "application/octet-stream") return given
            val ext = name.substringAfterLast('.', "").lowercase()
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: given?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        }

        fun openIntent(ctx: Context, t: DownloadTask): Intent? {
            val uri = t.resultUri ?: return null
            return Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mimeFor(t.fileName, t.mime))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private val active = AtomicInteger(0)
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH, "Active downloads", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CH_DONE, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg()
        if (intent?.action == ACTION_CANCEL) {
            Downloads.find(intent.getIntExtra("id", -1))?.cancelled = true
            return START_NOT_STICKY
        }
        val task = Downloads.find(intent?.getIntExtra("id", -1) ?: -1)
        Log.i("Stealth", "service start task=${task?.fileName}")
        if (task == null) { maybeStop(); return START_NOT_STICKY }
        acquireLocks()
        active.incrementAndGet()
        Thread({
            try { runTask(task) } finally {
                active.decrementAndGet()
                maybeStop()
            }
        }, "dl-${task.id}").start()
        return START_NOT_STICKY
    }

    private fun startFg() {
        val n = buildProgressNotification()
        ServiceCompat.startForeground(
            this, FG_ID, n,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wake == null) {
            wake = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "stealth:dl").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        }
        if (wifi == null) {
            wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "stealth:wifi").apply { setReferenceCounted(false); acquire() }
        }
    }

    @Synchronized
    private fun maybeStop() {
        if (active.get() > 0) return
        try { wake?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        wake = null; wifi = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------------- download engine ----------------

    private fun runTask(t: DownloadTask) {
        val dir = getExternalFilesDir("tmp") ?: File(filesDir, "tmp")
        dir.mkdirs()
        val tmp = File(dir, "dl_${t.id}.part")
        tmp.delete()
        if (t.hlsVideo != null) { runHls(t, dir); return }
        try {
            var finalUrl = t.url
            var rangeOk = false
            var total = -1L

            Net.client.newCall(req(t, t.url).header("Range", "bytes=0-0").build()).execute().use { r ->
                if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                finalUrl = r.request.url.toString()
                if (r.code == 206) {
                    total = r.header("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull() ?: -1
                    rangeOk = total > 0
                } else {
                    total = r.body?.contentLength() ?: -1
                }
            }
            t.total = total
            Log.i("Stealth", "download start ${t.fileName} total=$total range=$rangeOk url=${finalUrl.take(120)}")
            t.state = DownloadTask.State.RUNNING

            val maxConn = getSharedPreferences("settings", MODE_PRIVATE).getInt("conn", 16)
            val failed = AtomicInteger(0)
            val threads: List<Thread>
            if (rangeOk && total >= 512L * 1024) {
                RandomAccessFile(tmp, "rw").use { it.setLength(total) }
                // Many small chunks shared by a pool of connections ("work stealing"):
                // fast connections grab more chunks, slow ones never hold up the end.
                val conn = when {
                    total < 4L shl 20 -> minOf(4, maxConn)
                    total < 32L shl 20 -> minOf(8, maxConn)
                    else -> maxConn
                }
                val chunk = (total / (conn * 4)).coerceIn(512L * 1024, 8L shl 20)
                val queue = java.util.concurrent.ConcurrentLinkedDeque<LongArray>()
                var p = 0L
                while (p < total) { val e = minOf(p + chunk, total) - 1; queue.add(longArrayOf(p, e)); p = e + 1 }
                val alive = AtomicInteger(conn)
                t.connections = conn
                threads = (0 until conn).map { n ->
                    Thread {
                        try { chunkWorker(t, finalUrl, tmp, queue, alive, n) } finally {
                            t.connections = alive.decrementAndGet().coerceAtLeast(1)
                        }
                    }.apply { start() }
                }
                monitor(t, threads)
                if (!t.cancelled && queue.isNotEmpty()) failed.incrementAndGet()
            } else {
                t.connections = 1
                val end = if (total > 0) total - 1 else -1
                threads = listOf(Thread {
                    if (!segment(t, finalUrl, tmp, 0, end, rangeOk && total > 0)) failed.incrementAndGet()
                }.apply { start() })
                monitor(t, threads)
            }

            if (t.cancelled) {
                t.state = DownloadTask.State.CANCELLED
                tmp.delete(); notifyProgress(); return
            }
            if (failed.get() > 0) throw IOException(t.error ?: "connection lost, try again")

            t.speed = 0
            t.state = DownloadTask.State.SAVING
            notifyProgress()
            publish(t, tmp)
            t.state = DownloadTask.State.DONE
            Log.i("Stealth", "download done ${t.fileName} -> ${t.resultUri}")
            notifyDone(t)
        } catch (e: Exception) {
            Log.e("Stealth", "download failed ${t.fileName}", e)
            t.error = e.message ?: e.javaClass.simpleName
            t.state = if (t.cancelled) DownloadTask.State.CANCELLED else DownloadTask.State.FAILED
            tmp.delete()
            notifyDone(t)
        }
    }

    private fun req(t: DownloadTask, url: String): Request.Builder {
        val b = Request.Builder().url(url)
            .header("Accept", "*/*")
            .header("Accept-Encoding", "identity")
            .header("DNT", "1")
            .header("Sec-GPC", "1")
        t.userAgent?.let { b.header("User-Agent", it) }
        val ck = try { android.webkit.CookieManager.getInstance().getCookie(url) } catch (_: Throwable) { null } ?: t.cookies
        ck?.takeIf { it.isNotBlank() }?.let { b.header("Cookie", it) }
        t.referer?.takeIf { it.startsWith("http") }?.let { b.header("Referer", it) }
        return b
    }

    private class Throttled : IOException("server busy")

    private fun chunkWorker(
        t: DownloadTask, url: String, tmp: File,
        queue: java.util.concurrent.ConcurrentLinkedDeque<LongArray>, alive: AtomicInteger, n: Int
    ) {
        if (n > 0) try { Thread.sleep(40L * n) } catch (_: InterruptedException) {}
        val buf = ByteArray(512 * 1024)
        RandomAccessFile(tmp, "rw").use { raf ->
            while (!t.cancelled) {
                val c = queue.pollFirst() ?: return
                var pos = c[0]
                val end = c[1]
                var tries = 0
                while (pos <= end && !t.cancelled) {
                    var resp: okhttp3.Response? = null
                    try {
                        resp = Net.client.newCall(req(t, url).header("Range", "bytes=$pos-$end").build()).execute()
                        val code = resp.code
                        if (code == 429 || code == 503 || code == 509) throw Throttled()
                        if (code != 206) throw IOException("HTTP $code")
                        val input = resp.body!!.byteStream()
                        var fill = 0
                        while (!t.cancelled) {
                            val k = input.read(buf, fill, buf.size - fill)
                            if (k < 0) break
                            fill += k
                            if (fill == buf.size) {
                                raf.seek(pos); raf.write(buf, 0, fill)
                                pos += fill; t.downloaded.addAndGet(fill.toLong()); fill = 0
                            }
                        }
                        if (fill > 0) {
                            raf.seek(pos); raf.write(buf, 0, fill)
                            pos += fill; t.downloaded.addAndGet(fill.toLong())
                        }
                        if (pos <= end) throw IOException("stream ended early")
                    } catch (e: Throttled) {
                        // server limits connections: hand chunk back; this connection retires
                        queue.addFirst(longArrayOf(pos, end))
                        if (alive.get() > 1) return
                        try { Thread.sleep(2000) } catch (_: InterruptedException) {}
                        break
                    } catch (e: Exception) {
                        t.error = e.message
                        if (++tries > 8) { queue.addFirst(longArrayOf(pos, end)); return }
                        try { Thread.sleep(500L * tries) } catch (_: InterruptedException) {}
                    } finally {
                        resp?.close()
                    }
                }
            }
        }
    }

    // Downloads byte range start-end into tmp; resumes on network errors.
    private fun segment(t: DownloadTask, url: String, tmp: File, start: Long, end: Long, useRange: Boolean): Boolean {
        var pos = start
        val buf = ByteArray(256 * 1024)
        for (attempt in 0 until 8) {
            if (t.cancelled) return true
            try {
                val b = req(t, url)
                if (useRange) b.header("Range", "bytes=$pos-$end")
                Net.client.newCall(b.build()).execute().use { r ->
                    if (useRange && r.code != 206) throw IOException("HTTP ${r.code}")
                    if (!useRange) {
                        if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                        t.downloaded.addAndGet(-(pos - start)); pos = start
                    }
                    RandomAccessFile(tmp, "rw").use { raf ->
                        raf.seek(pos)
                        val input = r.body!!.byteStream()
                        while (true) {
                            if (t.cancelled) return true
                            val k = input.read(buf)
                            if (k < 0) break
                            raf.write(buf, 0, k)
                            pos += k
                            t.downloaded.addAndGet(k.toLong())
                        }
                    }
                }
                if (end < 0 || pos > end) return true
            } catch (e: Exception) {
                t.error = e.message
            }
            if (end >= 0 && pos > end) return true
            try { Thread.sleep(700L * (attempt + 1)) } catch (_: InterruptedException) {}
        }
        return false
    }

    // ---------------- HLS (m3u8) engine ----------------

    private fun fetchText(t: DownloadTask, url: String): String =
        Net.client.newCall(req(t, url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body!!.string()
        }

    private fun fetchBytes(t: DownloadTask, url: String, range: Pair<Long, Long>?): ByteArray {
        var last: Exception? = null
        for (attempt in 0 until 6) {
            if (t.cancelled) throw IOException("cancelled")
            try {
                val b = req(t, url)
                if (range != null) b.header("Range", "bytes=${range.first}-${range.second}")
                Net.client.newCall(b.build()).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                    return r.body!!.bytes()
                }
            } catch (e: Exception) { last = e }
            try { Thread.sleep(600L * (attempt + 1)) } catch (_: InterruptedException) {}
        }
        throw last ?: IOException("failed")
    }

    private fun loadMedia(t: DownloadTask, url: String): Hls.Media {
        var u = url
        var text = fetchText(t, u)
        if (Hls.isMaster(text)) {
            val best = Hls.parseMaster(u, text).firstOrNull() ?: throw IOException("empty playlist")
            if (t.hlsAudio == null) t.hlsAudio = best.audioUrl
            u = best.url; text = fetchText(t, u)
        }
        val m = Hls.parseMedia(u, text)
        if (m.drm) throw IOException("this video is DRM-protected, can't be saved")
        if (m.segments.isEmpty()) throw IOException("no video segments found")
        return m
    }

    /** Downloads all segments (8 at a time), decrypts, joins into [out]. */
    private fun downloadStream(t: DownloadTask, m: Hls.Media, work: File, out: File) {
        work.mkdirs()
        val keys = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        val next = AtomicInteger(0)
        val failed = AtomicInteger(0)
        var err: String? = null
        val hlsConn = getSharedPreferences("settings", MODE_PRIVATE).getInt("conn", 16).coerceIn(4, 16)
        val workers = (0 until hlsConn).map {
            Thread {
                while (!t.cancelled && failed.get() == 0) {
                    val i = next.getAndIncrement()
                    if (i >= m.segments.size) break
                    val s = m.segments[i]
                    try {
                        var data = fetchBytes(t, s.url, s.range)
                        t.downloaded.addAndGet(data.size.toLong())
                        if (s.keyUrl != null) {
                            val key = keys.getOrPut(s.keyUrl) { fetchBytes(t, s.keyUrl, null) }
                            val c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
                            c.init(javax.crypto.Cipher.DECRYPT_MODE,
                                javax.crypto.spec.SecretKeySpec(key, "AES"),
                                javax.crypto.spec.IvParameterSpec(s.iv ?: Hls.seqIv(s.seq)))
                            data = c.doFinal(data)
                        }
                        File(work, "s$i").writeBytes(data)
                        t.segDone.incrementAndGet()
                    } catch (e: Exception) { err = e.message; failed.incrementAndGet() }
                }
            }.apply { start() }
        }
        monitor(t, workers)
        if (t.cancelled) throw IOException("cancelled")
        if (failed.get() > 0) throw IOException(err ?: "segment failed")
        out.outputStream().buffered(1 shl 20).use { o ->
            m.mapUrl?.let { o.write(fetchBytes(t, it, m.mapRange)) }
            for (i in m.segments.indices) {
                val f = File(work, "s$i")
                f.inputStream().use { it.copyTo(o, 1 shl 20) }
                f.delete()
            }
        }
        work.delete()
    }

    private fun monitor(t: DownloadTask, threads: List<Thread>) {
        var lastBytes = t.downloaded.get()
        var lastTime = System.currentTimeMillis()
        var smooth = 0.0
        while (threads.any { it.isAlive }) {
            threads.firstOrNull { it.isAlive }?.join(700)
            val now = System.currentTimeMillis()
            val b = t.downloaded.get()
            val inst = (b - lastBytes) * 1000.0 / (now - lastTime).coerceAtLeast(1)
            smooth = if (smooth == 0.0) inst else smooth * 0.6 + inst * 0.4
            t.speed = smooth.toLong()
            lastBytes = b; lastTime = now
            if (now / 3000 != (now - 700) / 3000) Log.i("Stealth", "speed ${t.fileName}: ${DownloadTask.fmtSpeed(t.speed)} ${DownloadTask.fmtSize(b)} conn=${t.connections}")
            notifyProgress()
        }
        threads.forEach { it.join() }
    }

    private fun runHls(t: DownloadTask, dir: File) {
        val work = File(dir, "hls_${t.id}")
        val vOut = File(dir, "v_${t.id}.bin")
        val aOut = File(dir, "a_${t.id}.bin")
        val mp4 = File(dir, "o_${t.id}.mp4")
        try {
            val video = loadMedia(t, t.hlsVideo!!)
            val audio = t.hlsAudio?.let { try { loadMedia(t, it) } catch (_: Exception) { null } }
            t.segTotal.set(video.segments.size + (audio?.segments?.size ?: 0))
            t.connections = getSharedPreferences("settings", MODE_PRIVATE).getInt("conn", 16).coerceIn(4, 16)
            t.state = DownloadTask.State.RUNNING
            downloadStream(t, video, File(work, "v"), vOut)
            if (audio != null) downloadStream(t, audio, File(work, "a"), aOut)

            t.speed = 0
            t.state = DownloadTask.State.SAVING
            notifyProgress()
            val inputs = if (audio != null) listOf(vOut, aOut) else listOf(vOut)
            if (Hls.remux(inputs, mp4)) {
                t.fileName = t.fileName.substringBeforeLast('.') + ".mp4"
                publish(t, mp4)
            } else {
                // fallback: raw stream (plays in VLC / MX Player)
                val fmp4 = video.mapUrl != null
                t.fileName = t.fileName.substringBeforeLast('.') + if (fmp4) ".mp4" else ".ts"
                publish(t, vOut)
            }
            t.state = DownloadTask.State.DONE
            notifyDone(t)
        } catch (e: Exception) {
            Log.e("Stealth", "hls failed ${t.fileName}", e)
            t.error = e.message ?: e.javaClass.simpleName
            t.state = if (t.cancelled) DownloadTask.State.CANCELLED else DownloadTask.State.FAILED
            notifyDone(t)
        } finally {
            work.deleteRecursively(); vOut.delete(); aOut.delete(); mp4.delete()
        }
    }

    private fun publish(t: DownloadTask, tmp: File) {
        val mime = mimeFor(t.fileName, t.mime)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, t.fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Stealth")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("cannot create file")
            contentResolver.openOutputStream(uri)!!.use { o -> tmp.inputStream().use { it.copyTo(o, 1 shl 20) } }
            values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            t.resultUri = uri
            tmp.delete()
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Stealth")
            dir.mkdirs()
            var out = File(dir, t.fileName)
            val base = t.fileName.substringBeforeLast('.')
            val ext = t.fileName.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            var n = 1
            while (out.exists()) out = File(dir, "$base ($n)$ext").also { n++ }
            if (!tmp.renameTo(out)) { tmp.inputStream().use { i -> out.outputStream().use { i.copyTo(it, 1 shl 20) } }; tmp.delete() }
            t.fileName = out.name
            MediaScannerConnection.scanFile(this, arrayOf(out.absolutePath), arrayOf(mime), null)
            t.resultUri = FileProvider.getUriForFile(this, "$packageName.files", out)
        }
    }

    // ---------------- notifications ----------------

    private fun buildProgressNotification(): android.app.Notification {
        val running = Downloads.tasks.filter {
            it.state == DownloadTask.State.RUNNING || it.state == DownloadTask.State.STARTING || it.state == DownloadTask.State.SAVING
        }
        val speed = running.sumOf { it.speed }
        val total = running.sumOf { if (it.total > 0) it.total else 0L }
        val done = running.sumOf { it.downloaded.get() }
        val title = if (running.size <= 1) running.firstOrNull()?.fileName ?: "Preparing download…"
                    else "${running.size} downloads"
        val text = if (running.size == 1) running[0].statusLine()
                   else "${DownloadTask.fmtSpeed(speed)} • ${DownloadTask.fmtSize(done)}"
        val open = PendingIntent.getActivity(this, 0, Intent(this, DownloadsActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        val pct = if (running.size == 1) running[0].percent else if (total > 0) ((done * 100) / total).toInt() else -1
        if (pct >= 0) b.setProgress(100, pct, false) else b.setProgress(0, 0, true)
        running.firstOrNull()?.let { t ->
            val cancel = PendingIntent.getService(this, t.id,
                Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL).putExtra("id", t.id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            if (running.size == 1) b.addAction(0, "Cancel", cancel)
        }
        return b.build()
    }

    private fun notifyProgress() {
        try { NotificationManagerCompat.from(this).notify(FG_ID, buildProgressNotification()) } catch (_: SecurityException) {}
    }

    private fun notifyDone(t: DownloadTask) {
        val ok = t.state == DownloadTask.State.DONE
        val b = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(t.fileName)
            .setContentText(t.statusLine())
            .setAutoCancel(true)
        val intent = openIntent(this, t) ?: Intent(this, DownloadsActivity::class.java)
        b.setContentIntent(PendingIntent.getActivity(this, 5000 + t.id, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        try { NotificationManagerCompat.from(this).notify(2000 + t.id, b.build()) } catch (_: SecurityException) {}
        notifyProgress()
    }
}
