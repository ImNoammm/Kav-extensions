package kav.kavapp.examples.songs

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

// What plays in the rider's Spotify, on whichever of their devices, and the songs after it, the way Spotify's desktop app
// asks. It only reads and steers: the music stays in Spotify. No Android in it.

enum class Press(val word: String) { BACK("skip_prev"), PAUSE("pause"), PLAY("resume"), NEXT("skip_next") }

/** An answer about the player. playing null: nothing is on, on any device. */
sealed class Answer {
    class Now(val playing: Playing?) : Answer()
    object SignedOut : Answer()
    /** Not now: ask again after this many milliseconds, 0 when it didn't say. */
    class Later(val ms: Long) : Answer()
}

interface Player {
    val signedIn: Boolean
    fun ask(): Answer
    /** True when the player took it. */
    fun press(p: Press): Boolean
    // The next three never wait.
    /** Whether it tells the songs after the one that's on, with their lengths. */
    val whole get() = signedIn
    /** Whether it's known to play on this phone. */
    val playing get() = false
    /** How long, in milliseconds, its answers may still be from before a button that was pressed. */
    val takes get() = 4000L
}

/**
 * Whatever plays now, of several players in the order they're asked: the one on this phone first. Of those that rest, the first
 * that was only paused, else the first that has songs to go on with.
 */
class Either(private val phone: Player, private vararg val accounts: Player) : Player {
    @Volatile private var last: Player = phone
    override val signedIn get() = phone.signedIn || accounts.any { it.signedIn }
    override val whole get() = if (phone.playing) phone.whole else accounts.any { it.signedIn }
    override val playing get() = phone.playing || accounts.any { it.playing }
    override val takes get() = last.takes

    override fun ask(): Answer {
        val a = if (phone.signedIn) phone.ask() else null
        val here = (a as? Answer.Now)?.playing
        if (a is Answer.Later || here?.on == true) { last = phone; return a!! }
        var best: Pair<Player, Playing>? = here?.let { phone to it }
        var other: Answer? = null
        var failed: Exception? = null
        for (p in accounts) if (p.signedIn) {
            val b = try { p.ask() } catch (e: Exception) { failed = e; continue }
            val q = (b as? Answer.Now)?.playing
            if (q?.on == true) { last = p; return b }
            if (q != null && (best == null || best!!.second.idle && !q.idle)) best = p to q
            if (other == null || b is Answer.Later) other = b
        }
        best?.let { last = it.first; return Answer.Now(it.second) }
        failed?.let { throw it }
        return other ?: Answer.SignedOut
    }

    override fun press(p: Press) = last.press(p)
}

/** device: forty hex digits that stay the same on this phone, as Spotify knows its apps by. */
class Spotify(private val login: Login, private val device: String) : Player {
    // A button is pressed on a thread of its own, beside a question still waited for.
    @Volatile private var pass = ""
    @Volatile private var passUntil = 0L
    @Volatile private var host = ""
    @Volatile private var active = ""
    private val songs = object : LinkedHashMap<String, Song>(64, .75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Song>) = size > 400
    }

    override val signedIn get() = login.signedIn

    override fun ask(): Answer {
        // Signed out, nothing is asked of anyone.
        if (!login.signedIn) return Answer.SignedOut
        val r = call("GET", "/connect-state/v1/cluster") ?: return Answer.SignedOut
        if (r.status == 429 || r.status >= 500) return Answer.Later(r.retryAfter * 1000)
        if (!r.ok) throw IOException("cluster: ${r.status}")
        val cluster = JSONObject(r.text)
        active = cluster.optString("active_device_id")
        val now = System.currentTimeMillis()
        return Answer.Now(playing(cluster, now) { ids -> know(ids) })
    }

    override fun press(p: Press): Boolean {
        if (active.isEmpty()) return false
        val command = JSONObject().put("command", JSONObject().put("endpoint", p.word)
            .put("logging_params", JSONObject().put("command_id", java.util.UUID.randomUUID().toString().replace("-", ""))))
        // 410: the device was slow to say, and may still do it; the next answer tells.
        return call("POST", "/connect-state/v1/player/command/from/$device/to/$active", command.toString().toByteArray(), "application/json")
            ?.let { it.ok || it.status == 410 } ?: false
    }

    // Names, lengths and covers, for the songs not known yet, all in one request.
    private fun know(ids: List<String>): Map<String, Song> {
        val new = ids.distinct().filter { it !in songs }
        if (new.isNotEmpty()) {
            val ask = Msg()
            for (id in new) ask.msg(2, Msg().text(1, id).msg(2, Msg().num(1, if (":episode:" in id) 12 else 10)))
            val r = call("POST", "/extended-metadata/v0/extended-metadata", ask.bytes, "application/x-protobuf")
            // Without their lengths nothing can be counted: what was known goes on, and it's asked again.
            if (r != null && !r.ok) throw IOException("songs: ${r.status}")
            if (r != null) for (s in songsIn(r.body)) songs[s.id] = s
        }
        return ids.mapNotNull { songs[it] }.associateBy { it.id }
    }

    // A call with the rider's token; once more with a new one when it was turned down. null: signed out.
    private fun call(method: String, path: String, body: ByteArray? = null, type: String = "application/json"): Reply? {
        val at = host.ifEmpty { JSONObject(request("GET", "https://apresolve.spotify.com/?type=spclient", mapOf("User-Agent" to AGENT)).text).getJSONArray("spclient").getString(0).also { host = it } }
        if (System.currentTimeMillis() > passUntil) clientToken(device)?.let { (t, s) -> pass = t; passUntil = System.currentTimeMillis() + s * 1000 }
        var token = login.token() ?: return null
        for (again in 0..1) {
            val h = HashMap<String, String>()
            h["Authorization"] = "Bearer $token"; h["User-Agent"] = AGENT
            h["Accept"] = if (type == "application/json") type else "application/x-protobuf"
            if (pass.isNotEmpty()) h["client-token"] = pass
            if (body != null) h["Content-Type"] = type
            val r = try { request(method, "https://$at$path", h, body) } catch (e: IOException) { host = ""; throw e }
            if (r.status != 401 || again == 1) return r
            token = login.token(stale = token) ?: return null
        }
        return null
    }
}

/** The pass Spotify gives its desktop app before anyone signs in, and for how many seconds. null: it gave none. */
fun clientToken(device: String): Pair<String, Long>? = passIn(askPass(device))

fun askPass(device: String): Reply {
    val linux = Msg().text(1, "Linux").text(2, "0").text(3, "0").text(4, "x86_64")
    val ask = Msg().num(1, 1).msg(2, Msg().text(1, "1.2.95.453").text(2, CLIENT).msg(3, Msg().msg(1, Msg().msg(5, linux)).text(2, device)))
    return request("POST", "https://clienttoken.spotify.com/v1/clienttoken", mapOf("Accept" to "application/x-protobuf", "Content-Type" to "application/x-protobuf", "User-Agent" to AGENT), ask.bytes)
}

fun passIn(r: Reply): Pair<String, Long>? {
    val given = if (r.ok) Read(r.body).msg(2) else null
    return given?.text(1)?.takeIf { it.isNotEmpty() }?.let { it to given.num(3).coerceAtLeast(60) }
}

/** The songs of an extended-metadata answer (spotify.metadata.Track and Episode). */
fun songsIn(body: ByteArray): List<Song> = Read(body).all(2).flatMap { kind ->
    val episode = kind.num(2) == 12L
    kind.all(3).mapNotNull { e ->
        val m = e.msg(3)?.msg(2) ?: return@mapNotNull null
        val ms = m.signed(7)
        if (ms <= 0) return@mapNotNull null
        val covers = if (episode) m.msg(68) else m.msg(3)?.msg(17)
        // 300 pixels wide, or the nearest there is.
        val cover = covers?.all(1)?.minByOrNull { kotlin.math.abs(it.signed(3) - 300) }?.bytes(1)?.joinToString("") { "%02x".format(it) }
        val who = if (episode) m.msg(71)?.text(2).orEmpty() else m.all(4).joinToString(", ") { it.text(2) }
        Song(e.text(2), m.text(2), who, cover?.let { "https://i.scdn.co/image/$it" }, ms, episode)
    }
}

// As many songs ahead as are asked about. A player tells some eighty.
private const val AHEAD = 100

/** The player in a cluster answer, idle when no device has it, or null when it has no song either. know: what is known of the songs asked about, by their ids. */
fun playing(cluster: JSONObject, now: Long, know: (List<String>) -> Map<String, Song>): Playing? {
    val s = cluster.optJSONObject("player_state") ?: return null
    val track = s.optJSONObject("track") ?: return null
    val id = track.optString("uri")
    if (id.isEmpty()) return null
    val idle = cluster.optString("active_device_id").isEmpty()
    val o = s.optJSONObject("options") ?: JSONObject()
    val one = o.optBoolean("repeating_track")
    val round = one || o.optBoolean("repeating_context")
    // What the player will play: a list that doesn't repeat ends at its delimiter, with only autoplay's songs after it.
    val next = ArrayList<JSONObject>()
    if (!one) s.optJSONArray("next_tracks")?.let { a ->
        var over = false
        for (i in 0 until a.length()) {
            val t = a.optJSONObject(i) ?: continue
            val u = t.optString("uri")
            if (u.endsWith(":delimiter")) { over = true; continue }
            // A place in the list where a page of it ends, no song.
            if (u.startsWith("spotify:meta:")) continue
            if (t.optJSONObject("metadata")?.optString("hidden") == "true" || over && !round && t.optString("provider") != "autoplay") continue
            if (next.size < AHEAD) next += t
        }
    }
    fun asked(u: String) = u.startsWith("spotify:track:") || u.startsWith("spotify:episode:")
    val known = know((listOf(id) + next.map { it.optString("uri") }).filter(::asked))
    fun song(t: JSONObject, length: Long): Song? {
        val u = t.optString("uri")
        known[u]?.let { return it }
        val m = t.optJSONObject("metadata") ?: JSONObject()
        val local = u.split(':').takeIf { u.startsWith("spotify:local:") && it.size >= 6 }?.map { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        val ms = if (length > 0) length else m.optString("duration").toLongOrNull() ?: local?.get(5)?.toLongOrNull()?.times(1000) ?: 0
        if (ms <= 0) return null
        val cover = m.optString("image_url").substringAfterLast(':', "").takeIf { it.length == 40 }?.let { "https://i.scdn.co/image/$it" }
        return if (":ad:" in u) Song(u, "", "", null, ms) else Song(u, local?.get(4) ?: m.optString("title"), local?.get(2) ?: m.optString("artist_name"), cover, ms, ":episode:" in u)
    }
    // Podcasts may be heard faster, and take less time then. Songs never are.
    val speed = s.optDouble("playback_speed", 1.0).let { if (it > 0 && ":episode:" in id) it else 1.0 }
    fun timed(a: Song) = if (speed == 1.0 || !a.episode) a else Song(a.id, a.title, a.artist, a.cover, (a.ms / speed).toLong(), true)
    val first = song(track, s.optLong("duration"))?.let(::timed) ?: return null
    val on = !idle && s.optBoolean("is_playing") && !s.optBoolean("is_paused")
    val moved = if (on && !s.optBoolean("is_buffering")) (cluster.optLong("server_timestamp_ms") - s.optLong("timestamp")).coerceAtLeast(0) else 0
    // A song nothing is known of ends what can be counted: how long it takes isn't known.
    val rest = ArrayList<Song>()
    for (t in next) rest += timed(song(t, 0) ?: break)
    val no = s.optJSONObject("restrictions") ?: JSONObject()
    fun may(what: String) = (no.optJSONArray("disallow_${what}_reasons") ?: JSONArray()).length() == 0
    return Playing(listOf(first) + rest, if (idle) 0 else ((s.optLong("position_as_of_timestamp") / speed).toLong() + moved).coerceIn(0, first.ms), now, on, one,
        may("skipping_prev"), may(if (on) "pausing" else "resuming"), may("skipping_next"), idle)
}
