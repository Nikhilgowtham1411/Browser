package com.nikhil.browser

import android.net.Uri
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DownloadTask(
    val id: Int,
    val url: String,
    var fileName: String,
    val mime: String?,
    val userAgent: String?,
    val cookies: String?,
    val referer: String?
) {
    enum class State { STARTING, RUNNING, SAVING, DONE, FAILED, CANCELLED }

    @Volatile var state = State.STARTING
    @Volatile var total = -1L
    val downloaded = AtomicLong(0)
    @Volatile var speed = 0L
    @Volatile var connections = 1
    @Volatile var error: String? = null
    @Volatile var resultUri: Uri? = null
    @Volatile var cancelled = false
    @Volatile var hlsVideo: String? = null
    @Volatile var hlsAudio: String? = null
    val segTotal = AtomicInteger(0)
    val segDone = AtomicInteger(0)

    val percent: Int get() = when {
        segTotal.get() > 0 -> (segDone.get() * 100) / segTotal.get()
        total > 0 -> ((downloaded.get() * 100) / total).toInt()
        else -> -1
    }

    fun statusLine(): String = when (state) {
        State.STARTING -> "Connecting…"
        State.RUNNING -> buildString {
            append(fmtSpeed(speed))
            append(" • ")
            append(fmtSize(downloaded.get()))
            if (total > 0) append(" / ").append(fmtSize(total))
            if (percent >= 0) append(" (").append(percent).append("%)")
            append(" • ").append(connections).append("×")
        }
        State.SAVING -> if (hlsVideo != null) "Merging into MP4…" else "Saving to Downloads…"
        State.DONE -> "Done • ${fmtSize(if (total > 0) total else downloaded.get())} • tap to open"
        State.FAILED -> "Failed: ${error ?: "unknown"}"
        State.CANCELLED -> "Cancelled"
    }

    companion object {
        fun fmtSize(b: Long): String = when {
            b >= 1L shl 30 -> String.format("%.2f GB", b / (1024.0 * 1024 * 1024))
            b >= 1L shl 20 -> String.format("%.1f MB", b / (1024.0 * 1024))
            b >= 1L shl 10 -> String.format("%.0f KB", b / 1024.0)
            else -> "$b B"
        }
        fun fmtSpeed(b: Long) = fmtSize(b) + "/s"
    }
}

object Downloads {
    val tasks = CopyOnWriteArrayList<DownloadTask>()
    private val ids = AtomicInteger(1)
    fun nextId() = ids.getAndIncrement()
    fun find(id: Int) = tasks.firstOrNull { it.id == id }
}
