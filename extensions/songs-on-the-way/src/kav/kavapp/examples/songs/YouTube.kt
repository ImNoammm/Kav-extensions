package kav.kavapp.examples.songs

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

// The rider's YouTube Music, asked as its website asks: Google keeps the queue of the account, and the app on the phone
// keeps it up to date as it plays. The sign-in is the website's cookies, sent to music.youtube.com alone. No Android in it.

private const val MUSIC = "https://music.youtube.com"

/** A sign-in to the website. user: which of the accounts signed in there. page: the channel it's used as, "" for the account's own. */
class Session(val cookies: Map<String, String>, val user: String, val page: String, val version: String) {
    fun json() = JSONObject().put("cookies", JSONObject(cookies)).put("user", user).put("page", page).put("version", version).toString()

    fun with(cookies: Map<String, String>) = Session(cookies, user, page, version)

    // Never a cookie in a log.
    override fun toString() = "Session"

    companion object {
        fun of(text: String): Session? = runCatching {
            val o = JSONObject(text)
            val c = o.getJSONObject("cookies")
            Session(c.keys().asSequence().associateWith(c::getString), o.optString("user", "0"), o.optString("page"), o.getString("version"))
        }.getOrNull()?.takeIf { signs(it.cookies) }

        /** Cookies as a browser sends them. */
        fun cookies(header: String) = header.split(';').map { it.trim() }.filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

        /** Whether these cookies are a sign-in. */
        fun signs(c: Map<String, String>) = key(c) != null && ("SID" in c || "__Secure-3PSID" in c || "__Secure-1PSID" in c)

        private fun key(c: Map<String, String>) = c["SAPISID"] ?: c["__Secure-3PAPISID"]

        /** The website's proof, on each request, that it's the page that has the cookies. now in seconds. */
        fun proof(c: Map<String, String>, now: Long): String {
            fun one(name: String, key: String) = "$name ${now}_" + MessageDigest.getInstance("SHA-1").digest("$now $key $MUSIC".toByteArray()).joinToString("") { "%02x".format(it) }
            return listOfNotNull(key(c)?.let { one("SAPISIDHASH", it) }, c["__Secure-1PAPISID"]?.let { one("SAPISID1PHASH", it) },
                c["__Secure-3PAPISID"]?.let { one("SAPISID3PHASH", it) }).joinToString(" ")
        }

        /** Cookies after an answer that changed some. One it takes away stays: only a refused request ends a sign-in. */
        fun after(c: Map<String, String>, set: List<String>): Map<String, String> = c + set.mapNotNull { h ->
            val parts = h.split(';').map { it.trim() }
            val name = parts[0].substringBefore('='); val value = parts[0].substringAfter('=', "")
            val domain = parts.firstOrNull { it.startsWith("domain=", true) }?.substringAfter('=')?.trimStart('.')?.lowercase()
            val over = parts.any { p -> p.startsWith("max-age=", true) && (p.substringAfter('=').toLongOrNull() ?: 1) <= 0 }
            if (name.isEmpty() || value.isEmpty() || over || domain != null && domain != "youtube.com" && domain != "music.youtube.com") null else name to value
        }
    }
}

/** What plays now, without the songs around it. */
class Now(val id: String, val place: Int?, val began: Long)

/** What the account plays. at: which song is on. place: how far into it the player last said it was, in seconds, null before it did. began: when it began, 0 when not told. */
class Queue(val songs: List<Song>, val at: Int, val place: Int?, val began: Long)

/** signedIn and signOut never wait, so Kav's main thread may call them. */
open class YouTube(private val vault: Vault) {
    private val session = AtomicReference(vault.load()?.let(Session::of))

    val signedIn get() = session.get() != null

    fun signIn(s: Session) { session.set(s); keep() }
    fun signOut() { session.set(null); Thread(::keep).start() }
    private fun keep() = synchronized(vault) { vault.save(session.get()?.json()) }

    /** The account's queue as YouTube Music tells it: all of it, or only the fields in mask. null: signed out. */
    open fun queue(mask: String?): Reply? {
        val s = session.get() ?: return null
        val r = ask("next", JSONObject().put("watchNextType", "WATCH_NEXT_TYPE_GET_QUEUE").put("queueContextParams", ""), s.version, mask,
            mapOf("Cookie" to s.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }, "Authorization" to Session.proof(s.cookies, System.currentTimeMillis() / 1000),
                "X-Goog-AuthUser" to s.user) + if (s.page.isEmpty()) emptyMap() else mapOf("X-Goog-PageId" to s.page))
        val next = Session.after(s.cookies, r.cookies)
        // Signed out meanwhile: it stays so.
        if (next != s.cookies && session.compareAndSet(s, s.with(next))) keep()
        return r
    }

    companion object {
        private const val TAB = "contents.singleColumnMusicWatchNextResultsRenderer.tabbedRenderer.watchNextTabbedResultsRenderer.tabs.tabRenderer.content.musicQueueRenderer"
        private const val SONG = "playlistPanelVideoRenderer(videoId,selected,title.runs.text,longBylineText.runs.text,lengthText.runs.text,thumbnail.thumbnails)"
        /** The songs, which one is on and where it is. */
        const val QUEUE = "responseContext.serviceTrackingParams,currentVideoEndpoint.watchEndpoint(videoId,startTimeSeconds,index),$TAB(musicQueueConfig," +
            "content.playlistPanelRenderer.contents($SONG,playlistPanelVideoWrapperRenderer.primaryRenderer.$SONG))"

        /** Only which song is on and where it is: half a kilobyte, for asking often. */
        const val NOW = "responseContext.serviceTrackingParams,currentVideoEndpoint.watchEndpoint(videoId,startTimeSeconds),$TAB.musicQueueConfig.musicQueueRestorationInfo.lastWatchTimestamp"

        // The website's version of these days, for asking without a sign-in. An older one goes on being answered.
        private const val VERSION = "1.20261213.16.00"

        /** The songs with these ids, asked for with no sign-in, in one request. One that YouTube doesn't have fails them all: then they're asked for in halves. */
        fun songs(ids: List<String>, tries: Int = 3): List<Song> {
            val r = ask("music/get_queue", JSONObject().put("videoIds", JSONArray(ids)), VERSION, "queueDatas.content($SONG,playlistPanelVideoWrapperRenderer.primaryRenderer.$SONG)")
            if (r.ok) return JSONObject(r.text).optJSONArray("queueDatas").all().mapNotNull { row(it.optJSONObject("content")) }.map(::songOf)
            if (r.status != 404 && r.status != 500) throw IOException("music.youtube.com ${r.status}")
            if (ids.size < 2 || tries == 0) return emptyList()
            return ids.chunked((ids.size + 1) / 2).flatMap { songs(it, tries - 1) }
        }

        fun ask(path: String, body: JSONObject, version: String, mask: String?, headers: Map<String, String> = emptyMap()): Reply =
            request("POST", "$MUSIC/youtubei/v1/$path?prettyPrint=false", mapOf("Content-Type" to "application/json", "User-Agent" to BROWSER, "Origin" to MUSIC,
                "X-Origin" to MUSIC, "Referer" to "$MUSIC/", "X-Youtube-Client-Name" to "67", "X-Youtube-Client-Version" to version) + headers +
                (if (mask == null) emptyMap() else mapOf("X-Goog-FieldMask" to mask)),
                body.put("context", JSONObject().put("client", JSONObject().put("clientName", "WEB_REMIX").put("clientVersion", version).put("hl", "en"))).toString().toByteArray())

        private const val BROWSER = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36"
    }
}

/** Whether Google took the answer's request as signed in. */
fun knows(o: JSONObject): Boolean = o.optJSONObject("responseContext")?.optJSONArray("serviceTrackingParams").all().flatMap { it.optJSONArray("params").all() }
    .any { it.optString("key") == "logged_in" && it.optString("value") == "1" }

/** The queue in an answer, null when the account has none. */
fun queueOf(o: JSONObject): Queue? {
    val q = tabs(o).firstNotNullOfOrNull { it.at("tabRenderer", "content", "musicQueueRenderer") } ?: return null
    val rows = q.at("content", "playlistPanelRenderer")?.optJSONArray("contents").all().mapNotNull(::row)
    val now = nowOf(o)
    val at = rows.indexOfFirst { it.optBoolean("selected") }.takeIf { it >= 0 } ?: rows.indexOfFirst { it.optString("videoId") == now?.id }
    return if (at < 0) null else Queue(rows.map(::songOf), at, now?.place, now?.began ?: 0)
}

/** What is on, in an answer with the queue's songs or without them, null when nothing is. */
fun nowOf(o: JSONObject): Now? {
    val e = o.at("currentVideoEndpoint", "watchEndpoint")?.takeIf { it.optString("videoId").isNotEmpty() } ?: return null
    val t = tabs(o).firstNotNullOfOrNull { it.at("tabRenderer", "content", "musicQueueRenderer", "musicQueueConfig", "musicQueueRestorationInfo", "lastWatchTimestamp") }
    return Now(e.getString("videoId"), if (e.has("startTimeSeconds")) e.optInt("startTimeSeconds") else null, (t?.optLong("seconds") ?: 0) * 1000 + (t?.optLong("nanos") ?: 0) / 1_000_000)
}

private fun tabs(o: JSONObject) = o.at("contents", "singleColumnMusicWatchNextResultsRenderer", "tabbedRenderer", "watchNextTabbedResultsRenderer")?.optJSONArray("tabs").all()

// A song may come wrapped together with its video.
private fun row(o: JSONObject?) = (o?.at("playlistPanelVideoWrapperRenderer", "primaryRenderer") ?: o)?.optJSONObject("playlistPanelVideoRenderer")

/**
 * What YouTube says of songs by their ids, each asked for once and kept while Kav runs. One it doesn't know has a length of 0.
 * get: asks for some. news: something came after nobody waited for it anymore.
 */
class Lookup(private val get: (List<String>) -> List<Song>, private val news: () -> Unit) {
    private val had = ConcurrentHashMap<String, Song>()
    private val worker = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy()).apply { allowCoreThreadTimeOut(true) }
    @Volatile private var busy: Future<*>? = null
    @Volatile private var quietUntil = 0L

    /** The songs known by now, the ones not known yet asked for. Waits for them a moment only. */
    fun of(ids: List<String>): List<Song?> {
        val new = ids.filter { !had.containsKey(it) }.distinct()
        if (new.isNotEmpty() && busy?.isDone != false && System.currentTimeMillis() > quietUntil) {
            var late = false
            val f = worker.submit {
                try { val got = get(new).associateBy { it.id }; for (id in new) had[id] = got[id] ?: Song(id, "", "", null, 0) }
                // Offline or refused: the songs have no length for now.
                catch (e: Exception) { quietUntil = System.currentTimeMillis() + 30_000 }
                if (late) news()
            }
            busy = f
            try { f.get(1500, TimeUnit.MILLISECONDS) } catch (e: Exception) { late = true }
        }
        return ids.map { had[it] }
    }

    fun stop() { worker.shutdownNow() }
}

/** One row of a queue or of an answer about songs. ms is 0 when it doesn't say how long the song is. */
fun songOf(r: JSONObject): Song {
    val pictures = r.optJSONObject("thumbnail")?.optJSONArray("thumbnails").all()
    return Song(r.optString("videoId"), words(r, "title"), words(r, "longBylineText").substringBefore(" • "),
        (pictures.filter { it.optInt("width") >= 200 }.minByOrNull { it.optInt("width") } ?: pictures.lastOrNull())?.optString("url")?.ifEmpty { null }, length(words(r, "lengthText")))
}

private fun words(r: JSONObject, name: String) = r.optJSONObject(name)?.optJSONArray("runs").all().joinToString("") { it.optString("text") }

/** "3:25" or "1:02:03" in milliseconds, 0 when it's neither. */
fun length(s: String): Long {
    val p = s.trim().split(':').map { it.toIntOrNull() ?: return 0 }
    return if (p.size in 2..3) p.fold(0L) { a, b -> a * 60 + b } * 1000 else 0
}

private fun JSONObject.at(vararg path: String): JSONObject? = path.fold(this as JSONObject?) { o, k -> o?.optJSONObject(k) }
private fun JSONArray?.all(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)
