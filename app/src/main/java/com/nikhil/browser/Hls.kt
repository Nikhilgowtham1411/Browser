package com.nikhil.browser

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.net.URI
import java.nio.ByteBuffer

object Hls {
    data class Variant(val url: String, val bandwidth: Long, val height: Int, val audioUrl: String?)
    data class Seg(val url: String, val keyUrl: String?, val iv: ByteArray?, val seq: Long, val range: Pair<Long, Long>?)
    data class Media(val segments: List<Seg>, val mapUrl: String?, val mapRange: Pair<Long, Long>?, val encrypted: Boolean, val drm: Boolean)

    private val attrRe = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")

    fun attrs(s: String): Map<String, String> =
        attrRe.findAll(s.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim('"') }

    fun resolve(base: String, ref: String): String = try { URI(base).resolve(ref.trim()).toString() } catch (_: Exception) { ref }

    fun isMaster(text: String) = text.contains("#EXT-X-STREAM-INF")

    fun parseMaster(base: String, text: String): List<Variant> {
        val audio = HashMap<String, String>()
        text.lines().filter { it.startsWith("#EXT-X-MEDIA:") }.forEach { l ->
            val a = attrs(l)
            if (a["TYPE"] == "AUDIO" && a["URI"] != null) {
                val g = a["GROUP-ID"] ?: ""
                if (!audio.containsKey(g) || a["DEFAULT"] == "YES") audio[g] = resolve(base, a["URI"]!!)
            }
        }
        val out = ArrayList<Variant>()
        val lines = text.lines()
        for (i in lines.indices) {
            if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue
            val a = attrs(lines[i])
            val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: continue
            val h = a["RESOLUTION"]?.substringAfter('x')?.toIntOrNull() ?: 0
            out += Variant(resolve(base, uri), a["BANDWIDTH"]?.toLongOrNull() ?: 0, h, a["AUDIO"]?.let { audio[it] })
        }
        return out.distinctBy { it.url }.sortedWith(compareByDescending<Variant> { it.height }.thenByDescending { it.bandwidth })
    }

    private fun byteRange(v: String, lastEnd: Long): Pair<Long, Long> {
        val len = v.substringBefore('@').trim().toLong()
        val off = if (v.contains('@')) v.substringAfter('@').trim().toLong() else lastEnd
        return off to (off + len - 1)
    }

    fun parseMedia(base: String, text: String): Media {
        val segs = ArrayList<Seg>()
        var seq = 0L
        var keyUrl: String? = null
        var iv: ByteArray? = null
        var mapUrl: String? = null
        var mapRange: Pair<Long, Long>? = null
        var range: Pair<Long, Long>? = null
        var lastEnd = 0L
        var encrypted = false
        var drm = false
        for (raw in text.lines()) {
            val l = raw.trim()
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> seq = l.substringAfter(':').trim().toLongOrNull() ?: 0
                l.startsWith("#EXT-X-KEY:") -> {
                    val a = attrs(l)
                    when (a["METHOD"]) {
                        "NONE" -> { keyUrl = null; iv = null }
                        "AES-128" -> {
                            keyUrl = a["URI"]?.let { resolve(base, it) }; encrypted = true
                            iv = a["IV"]?.let { hex(it) }
                        }
                        else -> drm = true
                    }
                }
                l.startsWith("#EXT-X-MAP:") -> {
                    val a = attrs(l)
                    mapUrl = a["URI"]?.let { resolve(base, it) }
                    mapRange = a["BYTERANGE"]?.let { byteRange(it, 0) }
                }
                l.startsWith("#EXT-X-BYTERANGE:") -> range = byteRange(l.substringAfter(':'), lastEnd)
                l.isNotEmpty() && !l.startsWith("#") -> {
                    segs += Seg(resolve(base, l), keyUrl, iv, seq, range)
                    if (range != null) lastEnd = range.second + 1
                    range = null
                    seq++
                }
            }
        }
        return Media(segs, mapUrl, mapRange, encrypted, drm)
    }

    private fun hex(s: String): ByteArray {
        val h = s.removePrefix("0x").removePrefix("0X").padStart(32, '0')
        return ByteArray(16) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    fun seqIv(seq: Long): ByteArray {
        val b = ByteArray(16)
        var v = seq
        for (i in 15 downTo 8) { b[i] = (v and 0xFF).toByte(); v = v shr 8 }
        return b
    }

    /** Remux TS / fMP4 file(s) into a normal MP4 without re-encoding. */
    fun remux(inputs: List<File>, out: File): Boolean {
        var muxer: MediaMuxer? = null
        val exs = ArrayList<Pair<MediaExtractor, Map<Int, Int>>>()
        try {
            muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var hasVideo = false
            var hasAudio = false
            for (f in inputs) {
                val ex = MediaExtractor()
                ex.setDataSource(f.path)
                val map = HashMap<Int, Int>()
                for (i in 0 until ex.trackCount) {
                    val fmt = ex.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") && !hasVideo) { map[i] = muxer.addTrack(fmt); ex.selectTrack(i); hasVideo = true }
                    else if (mime.startsWith("audio/") && !hasAudio) { map[i] = muxer.addTrack(fmt); ex.selectTrack(i); hasAudio = true }
                }
                exs += ex to map
            }
            if (!hasVideo && !hasAudio) return false
            val base = exs.filter { it.second.isNotEmpty() }.minOf { it.first.sampleTime.coerceAtLeast(0) }
            muxer.start()
            val buf = ByteBuffer.allocateDirect(8 shl 20)
            val info = MediaCodec.BufferInfo()
            for ((ex, map) in exs) {
                if (map.isEmpty()) continue
                while (true) {
                    val size = ex.readSampleData(buf, 0)
                    if (size < 0) break
                    val track = map[ex.sampleTrackIndex]
                    if (track != null) {
                        val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        info.set(0, size, (ex.sampleTime - base).coerceAtLeast(0), flags)
                        muxer.writeSampleData(track, buf, info)
                    }
                    ex.advance()
                }
            }
            muxer.stop()
            return out.length() > 0
        } catch (_: Throwable) {
            return false
        } finally {
            try { muxer?.release() } catch (_: Throwable) {}
            exs.forEach { try { it.first.release() } catch (_: Throwable) {} }
        }
    }
}
