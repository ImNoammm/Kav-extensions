package kav.kavapp.examples.songs

import org.json.JSONObject
import java.io.IOException

// What plays in the rider's YouTube Music, out of two things that each know a part. Google's servers know the queue, which song
// is on, when it began, and where in it the player was at ten, twenty and thirty seconds and at a pause; all of it three to ten
// seconds late, and never that it was paused. Android tells any app whether music is heard on this phone, at once. What the
// servers tell and when was measured by PawiX25/ytm-discord-rpc (MIT). No Android in it.

/** When music was heard on this phone, as far as Kav was awake to hear it. Times are milliseconds since 1970. */
class Sounds {
    private class Turn(val at: Long, val on: Boolean)
    private val turns = ArrayList<Turn>()
    private var last = 0L

    @get:Synchronized val on get() = turns.lastOrNull()?.on == true

    /** Heard, or not, at this moment. Told now and then too while nothing changes: after a gap in that nothing from before it counts. */
    @Synchronized fun hear(on: Boolean, now: Long): Boolean {
        if (now - last > GAP || now < last) turns.clear()
        last = now
        val turned = turns.lastOrNull()?.on != on
        if (turned) turns += Turn(now, on)
        if (turns.size > 400) turns.subList(0, 200).clear()
        return turned
    }

    /** Whether it's known what was heard since then. */
    @Synchronized fun knows(since: Long) = turns.isNotEmpty() && turns[0].at <= since

    /** For how long there was no music between two times, as far as it's known. */
    @Synchronized fun silence(from: Long, to: Long): Long = turns.indices.sumOf { i ->
        if (turns[i].on) 0L else (minOf(to, turns.getOrNull(i + 1)?.at ?: to) - maxOf(from, turns[i].at)).coerceAtLeast(0)
    }

    /** Whether there was music at any time between these two. */
    @Synchronized fun heard(from: Long, to: Long) = turns.indices.any { i -> turns[i].on && turns[i].at < to && (turns.getOrNull(i + 1)?.at ?: to) > from }

    private companion object { const val GAP = 10_000L }
}

/** keys: presses a button of whatever played last on this phone, as a headset does. */
class YouTubeMusic(private val youtube: YouTube, private val sounds: Sounds, private val clock: () -> Long = System::currentTimeMillis, private val keys: (Press) -> Unit) : Player {
    @Volatile private var queue: Queue? = null
    @Volatile private var mine = false
    // The start of the last song that was heard on this phone: it's still this phone's after Kav slept.
    private var heardOf = 0L
    // By how much the phone's clock is ahead of Google's.
    private var ahead = 0L
    // When everything was asked for last, and when anything was.
    private var allAt = 0L
    private var askedAt = 0L
    // What is added to the place counted from the song's start, once the player said another: it was moved in the song.
    @Volatile private var moved = 0L
    // The place was told anew while nothing is heard here: it plays somewhere else.
    private var elsewhere = false
    private var refused = 0

    /** The account has no queue: YouTube Music keeps one for some accounts only. */
    @Volatile var none = false
        private set

    override val signedIn get() = youtube.signedIn
    // Google is that much behind the player.
    override val takes get() = 12_000L

    override fun ask(): Answer {
        if (!youtube.signedIn) return Answer.SignedOut
        val now = clock()
        val all = queue == null || now - allAt > 60_000
        // Told of a sound turned on or off right after an answer, nothing new is asked for.
        if (all || now - askedAt > 1200) {
            val r = youtube.queue(if (all) YouTube.QUEUE else YouTube.NOW) ?: return Answer.SignedOut
            if (r.status == 429 || r.status >= 500) return Answer.Later(r.retryAfter * 1000)
            val o = if (r.ok) JSONObject(r.text) else null
            if (o == null && r.status != 401 && r.status != 403) throw IOException("music.youtube.com ${r.status}")
            if (o == null || !knows(o)) {
                // Twice in a row Google didn't know the sign-in: it's over.
                if (++refused < 2) return Answer.Later(0)
                youtube.signOut()
                forget()
                return Answer.SignedOut
            }
            refused = 0
            // The server's clock is told in whole seconds.
            if (r.date > 0) (now - r.date - 500).let { if (kotlin.math.abs(it - ahead) > 1500) ahead = it }
            if (all) take(queueOf(o), now) else hear(nowOf(o), now)
            askedAt = now
        }
        return Answer.Now(queue?.let { say(it, now) })
    }

    /** Forgets what it knew, after a sign-in or out. */
    fun forget() { queue = null; mine = false; moved = 0; none = false; refused = 0; allAt = 0 }

    private fun take(q: Queue?, now: Long) { none = q == null; if (q != null) same(queue, q, now); queue = q; allAt = now }

    // Another song than before, or the same with news of its place.
    private fun hear(n: Now?, now: Long) {
        val was = queue
        if (n == null || was == null) { queue = null; allAt = 0; return }
        // The song after it, wherever it is again in the list; one that isn't in it means another list.
        val at = if (was.songs[was.at].id == n.id) was.at else (was.at + 1 until was.songs.size).firstOrNull { was.songs[it].id == n.id } ?: was.songs.indexOfFirst { it.id == n.id }
        // The list itself may have changed with the song.
        if (at != was.at) allAt = 0
        if (at < 0) { queue = null; return }
        val q = Queue(was.songs, at, n.place, n.began)
        same(was, q, now)
        queue = q
    }

    private fun same(was: Queue?, q: Queue, now: Long) {
        if (was == null || was.began != q.began || was.songs[was.at].id != q.songs[q.at].id) { moved = 0; elsewhere = false }
        val p = (q.place ?: return) * 1000L
        val at = counted(q, now)
        val news = was != null && was.began == q.began && was.place != q.place
        // With music on here it's this one. In a silence that began well before the last look it isn't.
        if (news) { if (sounds.on) heardOf = q.began; elsewhere = !sounds.on && sounds.knows(askedAt - LATE) && !sounds.heard(askedAt - LATE, now) }
        // Further than it can be by now, or, told just now, further back than ten seconds and more explain.
        if (p > at + 4000 || news && p < at - (now - askedAt) - LATE) moved += p + 3000 - at
    }

    private fun start(q: Queue) = q.began + ahead

    /** Whether it's this phone it plays on: music was heard as the song began, or is heard now, if Kav wasn't awake then. */
    private fun here(q: Queue): Boolean = !elsewhere && (heardOf == q.began ||
        if (sounds.knows(start(q))) sounds.heard(start(q) - LATE, start(q) + LATE) else sounds.on)

    /** Whether it's another device: silence here, while it's told of. */
    private fun away(q: Queue) = !here(q) && (elsewhere || sounds.knows(start(q)))

    /** Where the song is, by its start and, here, the time music was heard since. */
    private fun counted(q: Queue, now: Long) = (now - start(q) - (if (away(q)) 0 else sounds.silence(start(q), now)) + moved).coerceAtLeast(0)

    private fun say(q: Queue, now: Long): Playing {
        val songs = q.songs.drop(q.at).let { l -> l.take(1) + l.drop(1).takeWhile { it.ms > 0 } }
        val at = counted(q, now)
        mine = false
        // Long past its end with nothing after it: these are only the songs it would go on with.
        if (q.began == 0L || at > songs[0].ms + 90_000) return Playing(songs, 0, now, false, idle = true)
        val here = here(q)
        if (here) heardOf = q.began
        val away = away(q)
        val on = here && sounds.on || away
        mine = here
        // Kav woke up to silence: all that's known of the place is what was told last.
        val place = if (on || here) at else q.place?.let { it * 1000L } ?: at
        return Playing(songs, minOf(place, songs[0].ms + 90_000), now - 1, on, canBack = here, canPause = here, canNext = here, away = away).let { if (on) it.at(now) else it }
    }

    override fun press(p: Press): Boolean {
        val q = queue
        // Only for what was heard on this phone: a key for a song that plays elsewhere would start something else here.
        if (!mine || q == null) return false
        keys(p)
        val now = clock()
        if (p == Press.BACK) moved -= counted(q, now)
        if (p == Press.BACK || p == Press.NEXT) allAt = 0
        askedAt = 0
        return true
    }

    private companion object { const val LATE = 12_000L }
}
