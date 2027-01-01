package kav.kavapp.examples.songs

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.ResultReceiver
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

// What plays on this phone, in any player that lets other apps ask the way a car does (a MediaBrowserService): Vivi Music
// and most open ones, with no sign-in and no permission. Such a player tells the song on now, how long it is and where it is
// in it. Of the songs after it Android has names and no lengths: where a player plays from YouTube, as Vivi Music does, YouTube
// is asked for them by the songs' own ids (lookup), and of any other player nothing is asked of anyone. YouTube Music lets
// only the apps it chose ask, so it has a way of its own (YouTubeMusic.kt). Nothing is started by this: a player is asked once
// it runs, while Kav is in front.
/** awake: told when Kav comes to the front and leaves it. */
class Phone(private val c: Context, private val lookup: Lookup, private val awake: (Boolean) -> Unit, private val changed: () -> Unit) : Player {
    private val main = Handler(Looper.getMainLooper())
    private val players = HashMap<ComponentName, One>()
    @Volatile private var known = emptyList<MediaController>()
    @Volatile private var asked: MediaController? = null
    private val modes = ConcurrentHashMap<MediaController, Modes>()
    // The picture of the song told last, by the name it has in Song.cover.
    @Volatile private var art: Pair<String, Bitmap>? = null
    // The song whose picture is still on its way, and since when.
    private var due = "" to 0L
    private var front = 0

    private val life = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(a: Activity) { front++; look(); awake(true) }
        override fun onActivityStopped(a: Activity) { front--; if (front <= 0) { front = 0; close(); awake(false) } }
        override fun onActivityCreated(a: Activity, state: Bundle?) = Unit
        override fun onActivityResumed(a: Activity) = Unit
        override fun onActivityPaused(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) = Unit
    }

    fun start() { (c.applicationContext as? Application)?.registerActivityLifecycleCallbacks(life); look(); awake(true) }
    fun stop() { (c.applicationContext as? Application)?.unregisterActivityLifecycleCallbacks(life); close(); awake(false); main.removeCallbacksAndMessages(null) }

    // Players installed since are found the next time Kav comes to the front.
    private fun look() {
        for (r in c.packageManager.queryIntentServices(Intent(ASK), 0)) {
            val s = r.serviceInfo
            val name = ComponentName(s.packageName, s.name)
            // Spotify's own way tells its whole queue.
            if (s.exported && s.permission == null && s.packageName != "com.spotify.music" && name !in players) players[name] = One(name).also { it.await() }
        }
    }

    private fun close() { players.values.forEach { it.leave() }; players.clear(); known = emptyList() }

    /** One player: waited for until it runs, then heard. */
    private inner class One(private val name: ComponentName) : ServiceConnection {
        private var browser: MediaBrowser? = null
        private var on: MediaController? = null
        private val order = Order(c, name) { main.post(changed) }
        private val told = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) = changed()
            override fun onMetadataChanged(metadata: MediaMetadata?) = changed()
            override fun onQueueChanged(queue: List<MediaSession.QueueItem>?) = changed()
            override fun onSessionDestroyed() = lose()
        }

        // With no flags a player that isn't running stays so, and this is told when it starts.
        fun await() { runCatching { c.bindService(Intent(ASK).setComponent(name), this, 0) }; order.await() }
        fun leave() { order.leave(); runCatching { c.unbindService(this) }; lose() }

        override fun onServiceConnected(n: ComponentName, b: IBinder) {
            lose()
            var it: MediaBrowser? = null
            it = MediaBrowser(c, name, object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() {
                    val b = it ?: return
                    if (browser !== b) return
                    on = MediaController(c, b.sessionToken).also { m -> m.registerCallback(told, main); modes[m] = Modes(m, main, order); known = known + m }
                    // Its session is heard without it, and a player still held here couldn't end.
                    end()
                    changed()
                }
            }, null)
            browser = it
            it.connect()
        }
        override fun onServiceDisconnected(n: ComponentName) = lose()
        override fun onBindingDied(n: ComponentName) { leave(); await() }

        private fun end() { browser?.let { runCatching { it.disconnect() } }; browser = null }
        private fun lose() {
            end()
            val m = on ?: return
            on = null
            m.unregisterCallback(told)
            known = known - m
            modes -= m
            changed()
        }
    }

    override val signedIn get() = known.isNotEmpty()
    override val playing get() = chosen()?.second?.state in ON
    override val whole get() = chosen()?.let { (m, s) -> Turns(m, s).next.isNotEmpty() } == true

    // The one that plays, else the one heard last.
    private fun chosen() = known.mapNotNull { m -> m.playbackState?.takeIf { it.state in ON || it.state == PlaybackState.STATE_PAUSED }?.let { m to it } }
        .maxWithOrNull(compareBy({ it.second.state in ON }, { it.second.lastPositionUpdateTime }))

    /** A player's queue: its song on now and those after it, as long as the order they play in is told and they're YouTube's. */
    private inner class Turns(m: MediaController, s: PlaybackState) {
        private val all = m.queue.orEmpty()
        private val at = all.indexOfFirst { it.queueId == s.activeQueueItemId }
        private val mode = modes[m]
        val once = mode?.repeat == Modes.ONE
        val now = all.getOrNull(at)?.let(::idOf)
        // Shuffled, the queue still has its first order, and the one it plays in is told apart from it, or not at all.
        private val turns = if (mode?.shuffled == true) mode.order?.takeIf { it.size == all.size } else all.indices.toList()
        // Repeated, it begins again.
        val next: List<MediaSession.QueueItem> = if (now == null || turns == null || once) emptyList()
            else turns.indexOf(at).let { turns.drop(it + 1) + if (mode?.repeat == Modes.ALL) turns.take(it + 1) else emptyList() }.take(MOST).map { all[it] }.takeWhile { idOf(it) != null }
        /** The song on now is the last one, and nothing comes after it. */
        val last = at >= 0 && turns?.last() == at && mode?.repeat != Modes.ALL
    }

    // A song's id at YouTube: one that looks like it, with a picture that comes from there.
    private fun idOf(i: MediaSession.QueueItem): String? {
        val host = i.description.iconUri?.host ?: return null
        return i.description.mediaId?.takeIf { ID.matches(it) && PICTURES.any { p -> host == p || host.endsWith(".$p") } }
    }

    override fun ask(): Answer {
        val (m, s) = chosen() ?: return Answer.Now(null)
        val d = m.metadata
        val ms = d?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0
        val title = (d?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: d?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)).orEmpty()
        // Between two songs the length comes a moment after the name. One that plays without a length is a stream, and no song.
        if (ms <= 0 || title.isEmpty()) return if (s.state in ON && s.state != PlaybackState.STATE_PLAYING) Answer.Later(0) else Answer.Now(null)
        val artist = (d?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: d?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)).orEmpty()
        val turns = Turns(m, s)
        val found = lookup.of(listOfNotNull(turns.now) + turns.next.map { idOf(it)!! })
        val cover = turns.now?.let { found[0]?.cover }
        val after = found.drop(1).mapIndexed { i, f -> turns.next[i].description.let { d -> Song(idOf(turns.next[i])!!, d.title?.toString().orEmpty(), d.subtitle?.toString().orEmpty(), f?.cover, f?.ms ?: 0) } }
        val id = turns.now ?: "phone:${m.packageName}:$title:$artist"
        val picture = d?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: d?.getBitmap(MediaMetadata.METADATA_KEY_ART) ?: d?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (cover != null) due = "" to 0L
        else if (picture != null) art = "phone:$id" to picture
        // The picture comes a moment after the name too: till then the song before it stays, two seconds at most.
        else if (d?.getString(MediaMetadata.METADATA_KEY_ART_URI) != null || d?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI) != null) {
            val now = SystemClock.elapsedRealtime()
            if (due.first != id) { due = id to now; main.postDelayed(changed, 2000) }
            if (now - due.second < 2000) return Answer.Later(0)
        }
        asked = m
        val app = runCatching { c.packageManager.run { getApplicationLabel(getApplicationInfo(m.packageName, 0)) }.toString() }.getOrDefault("")
        fun may(a: Long) = s.actions and a != 0L
        val on = s.state in ON
        return Answer.Now(here(Song(id, title, artist, cover ?: if (picture != null) "phone:$id" else null, ms), after, !turns.last, turns.once, s.position,
            if (s.state == PlaybackState.STATE_PLAYING) SystemClock.elapsedRealtime() - s.lastPositionUpdateTime else 0, s.playbackSpeed.toDouble(), System.currentTimeMillis(), on, app,
            may(PlaybackState.ACTION_SKIP_TO_PREVIOUS), may((if (on) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY) or PlaybackState.ACTION_PLAY_PAUSE), may(PlaybackState.ACTION_SKIP_TO_NEXT)))
    }

    /** The picture a song told here came with. */
    fun picture(cover: String): Bitmap? = art?.takeIf { it.first == cover }?.second

    override fun press(p: Press): Boolean {
        val t = asked?.transportControls ?: return false
        when (p) { Press.BACK -> t.skipToPrevious(); Press.PAUSE -> t.pause(); Press.PLAY -> t.play(); Press.NEXT -> t.skipToNext() }
        return true
    }

    private companion object {
        // As many songs as the longest trips take.
        const val MOST = 40
        val ID = Regex("[A-Za-z0-9_-]{11}")
        val PICTURES = listOf("ytimg.com", "googleusercontent.com", "ggpht.com")
        const val ASK = "android.media.browse.MediaBrowserService"
        val ON = setOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING,
            PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS, PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM)
    }
}

/**
 * Whether a player shuffles or repeats. Android's own controller has no word for it; players made with AndroidX tell it to
 * the apps that ask as AndroidX does: a binder of theirs, asked for by a command, and two of its calls (IMediaSession, whose
 * numbers stay the same). One that doesn't answer neither shuffles nor repeats.
 */
private class Modes(m: MediaController, main: Handler, private val turns: Order) {
    @Volatile private var binder: IBinder? = null
    init {
        runCatching { m.sendCommand("android.support.v4.media.session.command.GET_EXTRA_BINDER", null, object : ResultReceiver(main) {
            override fun onReceiveResult(code: Int, data: Bundle?) { binder = data?.getBinder("android.support.v4.media.session.EXTRA_BINDER") }
        }) }
    }
    val repeat get() = call(36)
    val shuffled get() = call(46) > 0
    val order get() = turns.now

    private fun call(n: Int): Int {
        val b = binder ?: return 0
        val a = Parcel.obtain(); val r = Parcel.obtain()
        return try {
            a.writeInterfaceToken("android.support.v4.media.session.IMediaSession")
            if (!b.transact(IBinder.FIRST_CALL_TRANSACTION + n, a, r, 0)) return 0
            r.readException()
            r.readInt()
        } catch (e: Exception) { 0 } finally { a.recycle(); r.recycle() }
    }

    companion object { const val ONE = 1; const val ALL = 2 }
}

/**
 * The order a player's queue is shuffled in, as places in the queue. Android's own controller doesn't have it; AndroidX
 * (Media3) tells it to its own controllers, and this is as much of one as that takes: it says hello to the session's service
 * and hears of the queue. The numbers and names are those of its interfaces, which stay the same from version to version.
 */
private class Order(private val c: Context, private val name: ComponentName, private val changed: () -> Unit) : ServiceConnection {
    @Volatile var now: List<Int>? = null
        private set
    @Volatile private var session: IBinder? = null

    private val told = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code !in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            val n = code - FIRST_CALL_TRANSACTION
            // Connected, or news of the player. Anything else it's told isn't needed.
            if (n == 3000 || n == 3006 || n == 3012) runCatching {
                data.enforceInterface(CONTROLLER)
                data.readInt()
                val b = if (data.readInt() == 0) return true else Bundle.CREATOR.createFromParcel(data)
                if (n == 3000) session = b.getBinder("1")
                val order = (if (n == 3000) b.getBundle("7") else b)?.getBundle("4")?.getIntArray("2")?.toList()
                if (order != null && order != now) { now = order; changed() }
            }
            return true
        }
    }

    fun await() { runCatching { c.bindService(Intent("androidx.media3.session.MediaSessionService").setComponent(name), this, 0) } }
    fun leave() { runCatching { c.unbindService(this) }; lose() }

    override fun onServiceConnected(n: ComponentName, b: IBinder) = send(b, "IMediaSessionService", 3000) {
        writeInt(1)
        // The library's version, this app, its process, and the interface's version.
        Bundle().apply { putInt("0", 1_008_000_300); putString("1", c.packageName); putInt("2", Process.myPid()); putBundle("3", Bundle()); putInt("4", 4) }.writeToParcel(this, 0)
    }
    override fun onServiceDisconnected(n: ComponentName) = lose()

    // Says goodbye, or the player would go on telling.
    private fun lose() { session?.let { send(it, "IMediaSession", 3034) { writeInt(0) } }; session = null; now = null }

    private fun send(to: IBinder, what: String, n: Int, rest: Parcel.() -> Unit) {
        val p = Parcel.obtain()
        runCatching { p.writeInterfaceToken("androidx.media3.session.$what"); p.writeStrongBinder(told); p.rest(); to.transact(IBinder.FIRST_CALL_TRANSACTION + n, p, null, IBinder.FLAG_ONEWAY) }
        p.recycle()
    }

    private companion object { const val CONTROLLER = "androidx.media3.session.IMediaController" }
}
