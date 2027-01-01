package kav.kavapp.examples.songs

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

// What Spotify's and YouTube Music's servers are spoken to with: an HTTPS request, and the little of Google's protobuf format
// Spotify's messages need. No Android in it.

/** cookies: the Set-Cookie headers. date: the server's clock, 0 when it didn't say. */
class Reply(val status: Int, val body: ByteArray, val retryAfter: Long, val cookies: List<String> = emptyList(), val date: Long = 0) {
    val ok get() = status in 200..299
    val text get() = String(body)
}

fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray? = null): Reply {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.requestMethod = method
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        val end = System.currentTimeMillis() + 25_000
        c.instanceFollowRedirects = false
        for ((k, v) in headers) c.setRequestProperty(k, v)
        if (body != null) { c.doOutput = true; c.setFixedLengthStreamingMode(body.size); c.outputStream.use { it.write(body) } }
        val status = c.responseCode
        val bytes = (if (status < 400) c.inputStream else c.errorStream)?.use { all(it, end) } ?: ByteArray(0)
        return Reply(status, bytes, c.getHeaderField("Retry-After")?.trim()?.toLongOrNull() ?: 0,
            c.headerFields.entries.filter { it.key.equals("Set-Cookie", true) }.flatMap { it.value }, c.date)
    } finally { c.disconnect() }
}

// All of an answer. One that only trickles in is given up on.
private fun all(s: java.io.InputStream, end: Long): ByteArray {
    val out = ByteArrayOutputStream(); val b = ByteArray(16 * 1024)
    while (true) { val n = s.read(b); if (n < 0) return out.toByteArray(); out.write(b, 0, n); if (System.currentTimeMillis() > end) throw java.net.SocketTimeoutException("too slow") }
}

/** A protobuf message being written: each field by its number. */
class Msg {
    private val out = ByteArrayOutputStream()
    val bytes: ByteArray get() = out.toByteArray()
    private fun varint(n: Long) { var v = n; while (v and 0x7F.inv().toLong() != 0L) { out.write((v and 0x7F or 0x80).toInt()); v = v ushr 7 }; out.write(v.toInt()) }
    fun num(field: Int, v: Long) = apply { varint(field.toLong() shl 3); varint(v) }
    fun bytes(field: Int, v: ByteArray) = apply { varint((field.toLong() shl 3) or 2); varint(v.size.toLong()); out.write(v) }
    fun text(field: Int, v: String) = bytes(field, v.toByteArray())
    fun msg(field: Int, m: Msg) = bytes(field, m.bytes)
}

/** A protobuf message read: its numbers and its byte fields, by field number. */
class Read(b: ByteArray) {
    private val nums = HashMap<Int, Long>()
    private val parts = HashMap<Int, MutableList<ByteArray>>()

    init {
        var i = 0
        fun varint(): Long { var r = 0L; var s = 0; while (i < b.size) { val x = b[i++].toInt(); r = r or ((x and 0x7F).toLong() shl s); s += 7; if (x >= 0) break }; return r }
        while (i < b.size) {
            val tag = varint()
            val f = (tag ushr 3).toInt()
            when ((tag and 7).toInt()) {
                0 -> nums[f] = varint()
                1 -> i += 8
                2 -> { val n = varint().toInt(); if (n < 0 || i + n > b.size) break; parts.getOrPut(f) { ArrayList() } += b.copyOfRange(i, i + n); i += n }
                5 -> i += 4
                else -> break
            }
        }
    }

    fun num(field: Int) = nums[field] ?: 0L
    fun signed(field: Int) = num(field).let { (it ushr 1) xor -(it and 1) }
    fun bytes(field: Int) = parts[field]?.last()
    fun text(field: Int) = bytes(field)?.let { String(it) }.orEmpty()
    fun msg(field: Int) = bytes(field)?.let { Read(it) }
    fun all(field: Int) = parts[field].orEmpty().map { Read(it) }
}
