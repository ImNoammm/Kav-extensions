package kav.kavapp.examples.songs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// What plays, kept true while something on screen shows it: asked for rarely and counted on in between. Everything here
// is called on the main thread; only the asking itself runs on a thread of its own.
class Follow(private val player: Player) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = threads(1)
    // A button doesn't wait for a question that is still being answered.
    private val hand = threads(1)
    private val watchers = LinkedHashSet<() -> Unit>()

    /** The player as last heard of, or null when nothing is known of one. */
    var playing: Playing? = null
        private set
    var signedOut = false
        private set
    /** Whether there may be songs to show: false while signed out, and while the last answer was that nothing plays. */
    val worth get() = player.signedIn && !(nothing && System.currentTimeMillis() < next)
    private var nothing = false
    private var asking = false
    // Raised by a sign-in or out: an answer from before it says nothing about now.
    private var round = 0
    private var next = 0L
    // Whether an answer is still from before the button just pressed, for a few seconds after it.
    private var old: ((Playing) -> Boolean)? = null
    private var pressedAt = 0L
    private var askedAt = 0L
    private var pressed = 0
    /** The last button pressed, for as long as its player hasn't said that it took it. */
    var pressing: Press? = null
        private set

    private val tick = object : Runnable {
        override fun run() {
            if (watchers.isEmpty()) return
            if (!asking && System.currentTimeMillis() >= next) ask()
            tell()
            main.postDelayed(this, 1000)
        }
    }

    /** Told now and then each second, for as long as it's on screen. */
    fun watch(w: () -> Unit) { if (!player.signedIn) signedOut = true; val first = watchers.isEmpty(); watchers += w; if (first) { main.removeCallbacks(tick); tick.run() } else w() }
    fun leave(w: () -> Unit) { watchers -= w }
    fun tell() { for (w in watchers.toList()) w() }

    /** Asked again at once, after a sign-in or out. Until the first answer it's still signedOut. */
    fun again() { round++; asking = false; old = null; playing = null; signedOut = signedOut || !player.signedIn; nothing = false; next = 0; if (watchers.isNotEmpty()) { main.removeCallbacks(tick); tick.run() } }

    /** Asked again in a moment: the player said that something changed. It says so several times for one song. */
    fun soon() { main.removeCallbacks(news); main.postDelayed(news, 100) }
    private val news = Runnable { if (asking) more = true else { next = 0; if (watchers.isNotEmpty()) { main.removeCallbacks(tick); tick.run() } } }
    // Whether something changed while an answer was on its way.
    private var more = false

    private fun ask() {
        asking = true; more = false
        askedAt = System.currentTimeMillis()
        val r = round
        worker.execute {
            val a = runCatching { player.ask() }.getOrNull()
            main.post { if (r == round) { asking = false; heard(a); if (more) next = 0; tell() } }
        }
    }

    private fun heard(a: Answer?) {
        val now = System.currentTimeMillis()
        // Offline or refused: what was known goes on, and it's asked again later.
        var wait = 30_000L
        if (a !is Answer.Now && player.signedIn) signedOut = false
        when (a) {
            is Answer.Now -> {
                val p = a.playing
                // A player that hasn't done yet what was just pressed: the song shown stays, and it's asked once more.
                val stale = p != null && (now - pressedAt < player.takes || askedAt < pressedAt || pressed > 0) && old?.invoke(p) == true
                val was = old
                old = null
                if (stale) { old = was; next = now + 2500; return }
                pressing = pressing.takeIf { pressed > 0 }
                signedOut = false
                // The same song on repeat keeps count, for its two colors to stay where they are.
                val turn = playing?.at(now)?.takeIf { it.repeats && p?.repeats == true && it.song?.id == p.song?.id }?.over ?: 0
                playing = p?.takeIf { it.songs.isNotEmpty() }?.let { if (turn % 2 == 0) it else Playing(it.songs, it.position, it.at, it.on, true, it.canBack, it.canPause, it.canNext, it.idle, 1) }
                nothing = playing == null
                wait = if (p == null || p.idle) 60_000 else if (p.on) (if (player.takes > 4000) 8000 else 15_000) else 30_000
            }
            Answer.SignedOut -> { pressing = null; signedOut = true; playing = null; wait = 60_000 }
            is Answer.Later -> wait = maxOf(a.ms, 30_000)
            null -> Unit
        }
        if (pressed == 0 && now - pressedAt > player.takes) pressing = null
        next = now + wait
    }

    /** A button: shown as done at once, then done. */
    fun press(b: Press) {
        val now = System.currentTimeMillis()
        val before = playing
        val p = before?.at(now) ?: return
        val was = p.song?.id
        playing = when (b) {
            Press.PAUSE -> p.with(at = now, on = false)
            Press.PLAY -> p.with(at = now, on = true)
            // Back begins the song again, as every player's does a little way in; just begun, the answer brings the one before.
            Press.BACK -> p.with(position = 0, at = now)
            Press.NEXT -> if (p.songs.size > 1) p.with(songs = p.songs.drop(1), position = 0, at = now, on = true) else p
        }
        old = when (b) { Press.PAUSE -> { q -> q.on }; Press.PLAY -> { q -> !q.on }; Press.NEXT -> { q -> q.song?.id == was }; Press.BACK -> null }
        pressedAt = now
        val done = playing
        pressed++; pressing = b
        tell()
        hand.execute {
            val took = runCatching { player.press(b) }.getOrDefault(false)
            main.post {
                // A player heard of late shows that it's on its way until the new song is told.
                if (--pressed == 0 && !(took && old != null && player.takes > 4000)) pressing = null
                // Not taken: back to what was, unless something newer is known by now.
                if (!took) { old = null; if (playing === done) playing = before }
                next = minOf(next, System.currentTimeMillis() + if (took) 1500 else 0)
                tell()
            }
        }
    }

    fun stop() { watchers.clear(); main.removeCallbacksAndMessages(null); worker.shutdownNow(); hand.shutdownNow() }
}

/** The songs' covers: from memory, else from the player on this phone (here), the app's cache or the picture servers of Spotify and YouTube. For the main thread. */
class Covers(context: Context, private val size: Int, private val here: (String) -> Bitmap?, private val changed: () -> Unit) {
    class Cover(val picture: Bitmap, val colors: List<Int>)

    private val dir = File(context.cacheDir, "songs-on-the-way")
    private val main = Handler(Looper.getMainLooper())
    private val worker = threads(3)
    private val had = object : LinkedHashMap<String, Cover>(64, .75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Cover>) = this.size > 80
    }
    private val asked = HashMap<String, Long>()
    private val failed = HashSet<String>()

    fun of(s: Song): Cover? {
        val url = s.cover ?: return null
        had[url]?.let { return it }
        val now = System.currentTimeMillis()
        // One that didn't come is asked for again a minute later.
        if (now - (asked[url] ?: 0) < 60_000) return null
        asked[url] = now
        worker.execute {
            val c = runCatching { load(url) }.getOrNull()
            main.post { if (c == null) failed += url else { had[url] = c; asked.remove(url); failed -= url }; changed() }
        }
        return null
    }

    /** Whether it's known how a song looks: its cover is here, it has none, or the last try for it failed. */
    fun settled(s: Song) = of(s) != null || s.cover == null || s.cover in failed

    private fun load(url: String): Cover? {
        if (url.startsWith("phone:")) return here(url)?.let { cover(if (it.config == Bitmap.Config.HARDWARE) it.copy(Bitmap.Config.ARGB_8888, false) else it) }
        val f = File(dir, java.util.UUID.nameUUIDFromBytes(url.toByteArray()).toString())
        val bytes = if (f.exists()) f.readBytes() else request("GET", url, emptyMap()).takeIf { it.ok }?.body ?: return null
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        if (f.exists()) f.setLastModified(System.currentTimeMillis()) else {
            dir.mkdirs()
            dir.listFiles()?.takeIf { it.size > 120 }?.sortedBy { it.lastModified() }?.take(40)?.forEach { it.delete() }
            f.writeBytes(bytes)
        }
        return cover(b)
    }

    private fun cover(whole: Bitmap): Cover {
        // A video's picture is wide: its middle.
        val side = minOf(whole.width, whole.height)
        val b = if (whole.width == whole.height) whole else Bitmap.createBitmap(whole, (whole.width - side) / 2, (whole.height - side) / 2, side, side)
        val small = Bitmap.createScaledBitmap(b, 24, 24, true)
        val px = IntArray(24 * 24).also { small.getPixels(it, 0, 24, 0, 0, 24, 24) }
        return Cover(Bitmap.createScaledBitmap(b, size, size, true), coverColors(px))
    }

    fun stop() { main.removeCallbacksAndMessages(null); worker.shutdownNow() }
}

// Threads that end when there's nothing to do, and that let pass what's asked of them after the extension was stopped.
private fun threads(n: Int) = ThreadPoolExecutor(n, n, 20, TimeUnit.SECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy()).apply { allowCoreThreadTimeOut(true) }
