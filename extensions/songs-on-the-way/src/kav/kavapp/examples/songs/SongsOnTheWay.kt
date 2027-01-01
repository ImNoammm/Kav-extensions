package kav.kavapp.examples.songs

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import kav.kavapp.api.Kav
import kav.kavapp.api.KavExtension
import org.json.JSONObject
import kotlin.math.roundToInt

// The share of a cover's room in which a stop's mark would touch it.
private const val RING = .62

// The meters a cover takes on navigation's map while that stays close to the rider.
private const val CLOSE = 45.0

// Songs on the way: a trip as the songs heard on it. Under each route the songs it takes; on a trip's page the same with
// the list behind a tap, and the way on its map colored song by song; while the trip is under way a small player under
// navigation's step dots, whose songs move the colors as they change. It follows and steers what plays on this phone in a
// player that tells (Phone.kt), else in the rider's own Spotify or YouTube Music, wherever that is, and plays nothing itself.
open class SongsOnTheWay : KavExtension {
    protected lateinit var kav: Kav
    private lateinit var look: Look
    private lateinit var login: Login
    private lateinit var youtube: YouTube
    private lateinit var music: YouTubeMusic
    private lateinit var ear: Ear
    private lateinit var phone: Phone
    private lateinit var follow: Follow
    private lateinit var covers: Covers
    private lateinit var road: Road
    private val colors = Colors()
    private val main = Handler(Looper.getMainLooper())

    protected open fun player(login: Login, device: String): Player = Spotify(login, device)
    protected open fun youtube(c: Context) = YouTube(Keys(c, "songs-on-the-way-youtube"))

    override fun start(kav: Kav) {
        this.kav = kav
        val c = kav.context()
        look = Look(kav)
        val keys = Keys(c)
        login = Login(keys)
        youtube = youtube(c)
        val sounds = Sounds()
        ear = Ear(c, sounds) { follow.soon() }
        music = YouTubeMusic(youtube, sounds) { ear.press(it) }
        val lookup = Lookup({ YouTube.songs(it) }) { main.post { follow.soon() } }
        phone = Phone(c, lookup, { ear.listen(it && youtube.signedIn) }) { follow.soon() }
        // Spotify tells exactly what plays and where, so it's believed before YouTube Music.
        val player = Either(phone, player(login, keys.device), music)
        follow = Follow(player)
        covers = Covers(c, look.dp(c, 56f).roundToInt(), phone::picture) { follow.tell() }
        road = Road(kav.map(), look, covers, above)
        // No line at all where there's nothing to say: an empty one would still take its space from Kav's card.
        kav.card("results") { context, about ->
            // Nor with a player that tells only its song on now: that says nothing of a route.
            if (player.whole && follow.worth && follow.playing?.alone == null) JSONObject(about).optJSONObject("trip")?.let { ResultLine(context, it) } else null
        }
        kav.part("trip.summary", "after") { context, about -> TripCard(context, JSONObject(about).getJSONObject("trip")) }
        kav.part("nav.banner", "after", ::banner)
        kav.settingsScreen { context, _ -> Account(context) }
        main.post(phone::start)
        // Kav 5.5 has no word for being switched off; there what's asked for ends with the last view on screen.
        try {
            kav.onStop { why ->
                // Removed, it leaves no sign-in behind.
                if (why == "removed") { login.signOut(); youtube.signOut() }
                main.post { attempt?.cancel(); page?.close(); phone.stop(); follow.stop(); covers.stop(); lookup.stop() }
            }
        } catch (e: LinkageError) { small = true }
    }

    // Whether an extension's lines lie over everything on Kav's map, the rider's arrow and the stops too: before Kav 6.0.
    private val above by lazy { kav.context().run { packageManager.getPackageInfo(packageName, 0).longVersionCode } < 58 }

    // Kav 5.5, whose trip page has its map in a card. Later the page is a map with a sheet over it.
    private var small = false

    // -- What the views share --------------------------------------------------------------------------------------

    /** A view that is told each second while it's on screen, and looks after itself then. */
    private abstract inner class Live(c: Context) : FrameLayout(c) {
        private var light = look.light
        private val told = {
            // Its texts follow Kav's look when that changes under them.
            if (light != look.light) { light = look.light; look.paint(this) }
            update(System.currentTimeMillis())
        }
        private var on = false
        abstract fun update(now: Long)
        open fun gone() = Unit
        private fun set(v: Boolean) {
            if (v == on) return
            on = v
            if (v) { look.paint(this); follow.watch(told) } else { follow.leave(told); gone() }
        }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); set(windowVisibility == VISIBLE) }
        override fun onDetachedFromWindow() { super.onDetachedFromWindow(); set(false) }
        override fun onWindowVisibilityChanged(visibility: Int) { super.onWindowVisibilityChanged(visibility); set(visibility == VISIBLE && isAttachedToWindow) }
    }

    /** Holds a view's first look back until the covers in it are here, so that it comes in finished; two seconds at most. */
    private inner class First {
        private var since = 0L
        fun ready(songs: List<Span>): Boolean {
            if (since == -1L) return true
            val now = SystemClock.elapsedRealtime()
            if (since == 0L) since = now
            // All of them asked for at once, not one after another.
            if (songs.take(3).map { covers.settled(it.song) }.all { it } || now - since > 2000) since = -1
            return since == -1L
        }
    }

    /** The colors of songs by their numbers in the list as it was heard: the same song has the same one in every view. */
    private fun colorsOf(songs: List<Span>): IntArray {
        val all = colors.of(follow.playing?.songs.orEmpty(), (songs.maxOfOrNull { it.n } ?: -1) + 1, look.light, look.grounds) { covers.of(it)?.colors }
        return IntArray(songs.size) { all.getOrElse(songs[it].n) { 0 } }
    }

    /** The songs of a trip, in time: the trip's legs from now or from its start, which song is where, and all songs until it ends. */
    private class Heard(val trip: List<Timed>, val songs: List<Span>, val all: List<Span>) {
        val more = trip.last().to - all.last().to > 15_000
    }

    private fun heard(trip: List<Timed>, now: Long): Heard? {
        val p = follow.playing
        if (p == null || trip.isEmpty()) return null
        return ahead(p, now, trip.first().from, trip.last().to).let { if (it.trip.isEmpty()) null else Heard(trip, it.trip, it.all) }
    }

    private fun planned(legs: List<Leg>, now: Long, eta: Long = 0) = heard(until(laid(legs, now), eta), now)

    // -- Results --------------------------------------------------------------------------------------------------

    private inner class ResultLine(c: Context, trip: JSONObject) : Live(c) {
        private val legs = legsOf(trip, look.he)
        private val stack = Stack(c, look, covers, look.dp(c, 24f).roundToInt(), "caption", "textSecondary")
        private val fold = Unfold(c, look.row(c).apply { setPadding(0, look.gap(c, "gap1"), 0, 0); put(stack) })
        private val first = First()
        init { addView(fold) }

        override fun update(now: Long) {
            val h = planned(legs, now)?.takeIf { follow.playing?.alone == null && first.ready(it.songs) }
            if (h != null) stack.set(h.songs, h.more, look.count(h.songs, h.more), colorsOf(h.songs))
            fold.show(h != null)
        }
    }

    // -- A trip's page --------------------------------------------------------------------------------------------

    private inner class TripCard(c: Context, trip: JSONObject) : Live(c) {
        private val legs = legsOf(trip, look.he)
        private val twice = Twice(legs)
        private val stack = Stack(c, look, covers, look.dp(c, 34f).roundToInt(), "body")
        private var heard: Heard? = null
        private var asks = false
        private val songs = Unfold(c, padded(kav.ui().card(c, wide(look.row(c)).apply {
            minimumHeight = look.dp(c, 34f).roundToInt()
            put(stack, 0, weight = 1f)
            put(Chevron(c, look), look.dp(c, 20f).roundToInt(), look.dp(c, 20f).roundToInt())
            opens(this) { list(context) { heard } }
        })))
        private val problem = look.text(c, "subhead", 400, "problem", lines = 4)
        private val told = Unfold(c, problem)
        private val mark = Chevron(c, look)
        private val first = First()
        private val signIn = Unfold(c, padded(kav.ui().card(c, wide(look.row(c)).apply {
            put(look.column(c).apply { put(look.text(c, "body", 400).apply { text = look.words("Connect your music", "חיבור המוזיקה שלכם") }, FILL); put(told, FILL) }, 0, weight = 1f)
            put(mark, look.dp(c, 20f).roundToInt(), look.dp(c, 20f).roundToInt())
            opens(this) { connect(context) }
        })))

        init { addView(look.column(c).apply { put(songs, FILL); put(signIn, FILL) }) }

        // Kav's card gives its content the whole width only when that asks for it.
        private fun wide(row: LinearLayout) = row.apply { layoutParams = ViewGroup.LayoutParams(FILL, ViewGroup.LayoutParams.WRAP_CONTENT) }

        // Its own space from the summary over it, folded away with it.
        private fun padded(v: View) = FrameLayout(context).apply { val s = look.gap(context, "gap4"); setPadding(s, 0, s, 0); addView(v) }

        override fun update(now: Long) {
            val known = planned(legs, now)
            val h = known?.takeIf { first.ready(it.songs) }
            heard = h
            songs.show(h != null)
            // Signed in, the row waits on for the first answer, and the songs take its place once they can be seen.
            val says = trouble.ifEmpty { if (h == null) lack() else "" }
            asks = follow.signedOut || says.isNotEmpty() && h == null || asks && known != null && h == null
            signIn.show(asks)
            val waiting = attempt != null || page != null || (login.signedIn || youtube.signedIn) && asks && says.isEmpty()
            mark.waits(waiting)
            mark.contentDescription = if (waiting) look.words("Waiting for your music", "ממתינים למוזיקה שלכם") else null
            if (says.isNotEmpty()) problem.change(says)
            told.show(says.isNotEmpty())
            if (h == null) { road.hide(this, context); return }
            val colors = colorsOf(h.songs)
            val only = follow.playing?.takeIf { it.alone != null }?.song
            if (only != null) stack.set(h.songs, look.name(only), if (only.artist.isEmpty()) look.name(only) else "${look.name(only)}, ${only.artist}", colors)
            else stack.set(h.songs, h.more, look.count(h.songs, h.more), colors)
            // Its map is as wide as the card and shows the whole trip: in a card 190 dp high, or over a sheet that leaves it two
            // fifths of the screen or more, less the page's buttons.
            val high = maxOf(look.dp(context, 190f), if (small) 0f else rootView.height * .42f - look.dp(context, 92f))
            val room = room(context, legs.map { it.way }, (if (width > 0) width else resources.displayMetrics.widthPixels) - 2.0 * look.gap(context, "gap4"), high.toDouble())
            road.show(this, context, draw(h.trip, h.songs, twice), h.songs, colors, 0.0, room * RING, me(), pin(legs)) { room }
        }

        override fun gone() = road.hide(this)
    }

    // The meters a cover takes with some of the line beside it, where Kav's map frames these ways in a part of the screen this wide and
    // high, in pixels. It leaves a tenth free on each side.
    private fun room(c: Context, ways: List<DoubleArray>, wide: Double, high: Double, far: Double = 0.0, walk: Boolean = false) =
        look.dp(c, 40f) * scale(ways, wide.coerceAtLeast(1.0) * .8, high.coerceAtLeast(1.0) * .8, far, walk)

    private fun opens(v: View, open: () -> Unit) {
        v.isClickable = true; v.isFocusable = true
        v.setOnClickListener { open() }
    }

    // -- On the way -----------------------------------------------------------------------------------------------

    private var bar: Banner? = null

    private fun banner(c: Context, about: String): View {
        val b = bar?.takeIf { it.context === c } ?: Banner(c).also { bar = it }
        b.tell(JSONObject(about))
        return b
    }

    private inner class Banner(c: Context) : Live(c) {
        private var legs = emptyList<Leg>()
        private var twice = Twice(legs)
        private var step = 0
        private var kind = "start"
        // The step whose card the rider looks at, which is what the map shows.
        private var shown = 0
        private var told = 0L
        private var heard: Heard? = null

        private val art = Picture(c, look, 10f)
        private val title = look.text(c, "body", 600)
        private val under = look.text(c, "subhead", 400, "textSecondary")
        // As high as the words are at a big text.
        private val stack = Stack(c, look, covers, maxOf(look.dp(c, 26f).roundToInt(), under.lineHeight), "subhead", "textSecondary")
        private val line = Swap(c, stack, under)
        private val back = Key(c, look, Press.BACK).apply { contentDescription = look.words("Previous song", "השיר הקודם"); setOnClickListener { follow.press(Press.BACK) } }
        private val play = Key(c, look, Press.PLAY).apply { setOnClickListener { follow.press(if (follow.playing?.on == true) Press.PAUSE else Press.PLAY) } }
        private val next = Key(c, look, Press.NEXT).apply { contentDescription = look.words("Next song", "השיר הבא"); setOnClickListener { follow.press(Press.NEXT) } }
        private val stop = Unfold(c, FrameLayout(c).apply {
            setPadding(0, look.gap(c, "gap3"), 0, 0)
            addView(kav.ui().button(c, look.words("Stop the music", "עצירת המוזיקה"), false) { follow.press(Press.PAUSE) })
        })
        private val fold: Unfold
        private val row: LinearLayout
        private val keys: LinearLayout
        private val first = First()

        init {
            val key = look.dp(c, 44f).roundToInt()
            val pad = look.gap(c, "gap3")
            val side = look.dp(c, 44f).roundToInt()
            row = look.row(c).apply {
                minimumHeight = look.dp(c, 48f).roundToInt()
                put(art, side, side)
                put(look.column(c).apply { put(title, FILL); put(line, FILL, top = look.dp(c, 3f).roundToInt()) }, 0, weight = 1f, start = pad)
                opens(this) { heard?.let { list(context) { heard } } }
            }
            // A player's keys keep their order in Hebrew, as every player's do.
            keys = LinearLayout(c).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; put(back, key, key); put(play, key, key); put(next, key, key) }
            val top = if (look.big(c)) look.column(c).apply {
                put(row, FILL)
                put(keys.apply { gravity = Gravity.CENTER_HORIZONTAL }, FILL, top = look.gap(c, "gap1"))
            } else look.row(c).apply {
                clipToPadding = false
                put(row, 0, weight = 1f)
                // The last key's mark is as far from the card's edge as the cover is, its touch area over that edge.
                put(keys)
                (keys.layoutParams as LinearLayout.LayoutParams).marginEnd = -look.dp(c, 10f).roundToInt()
            }
            fold = Unfold(c, look.column(c).apply { clipToPadding = false; setPadding(pad, pad - look.dp(c, 2f).roundToInt(), pad, pad - look.dp(c, 2f).roundToInt()); put(top, FILL); put(stop, FILL) })
            addView(fold)
        }

        fun tell(about: JSONObject) {
            told = SystemClock.elapsedRealtime()
            val trip = about.getJSONObject("trip")
            val index = about.optInt("index", -1)
            eta = about.optLong("eta") * 1000
            step = about.optInt("step"); kind = about.optString("kind"); shown = about.optInt("shown", step)
            // The line the rider chose at this stop, which may be another than the plan's.
            about.optJSONObject("leg")?.let { trip.optJSONArray("legs")?.let { l -> if (index in 0 until l.length()) l.put(index, it) } }
            legs = legsOf(trip, look.he)
            twice = twice.of(legs)
            at = legOfStep(legs, step, kind, index)
            if (isAttachedToWindow) update(System.currentTimeMillis())
        }
        private var at = 0
        // When Kav says the trip gets there, 0 from one that doesn't tell.
        private var eta = 0L
        private val steady = Steady()

        override fun update(now: Long) {
            // Kav tells a part anew when it's asked for again: that's how a late bus and another arrival are heard of while a step goes on.
            if (SystemClock.elapsedRealtime() - told > 10_000) { told = SystemClock.elapsedRealtime(); main.post { kav.part("nav.banner", "after", ::banner) } }
            // A player nobody has on has nothing to steer.
            val p = follow.playing?.takeIf { !it.idle }?.at(now)
            val song = p?.song
            if (p == null || song == null) { fold.show(false); heard = null; road.hide(this, context); return }
            val arrived = kind == "arrive"
            // How far along its leg the rider is, when they are on it.
            val on = share(legs.getOrNull(at))
            val early = kind == "start" && legs.isNotEmpty() && now < leaves(legs)
            val h = if (arrived || legs.isEmpty()) null else if (early) planned(legs, now, eta) else heard(steady.of(until(laid(legs, now, at, on), eta)), now)
            heard = h
            // With no song known on the trip there's no list to open.
            row.isClickable = h != null
            art.set(song, colorsOf(listOf(Span(song, now, now, p.over)))[0], covers)
            title.change(look.name(song))
            title.contentDescription = if (song.artist.isEmpty()) null else "${look.name(song)}, ${song.artist}"
            val over = song.ms - p.position
            // The songs still to come until the trip's end, also those before it begins. With none, who sings.
            val all = h?.all.orEmpty()
            val coming = all.filter { it.n > p.over }
            val more = h?.more == true
            if (coming.isNotEmpty()) stack.set(coming, more, look.count(coming, more).let { look.words("$it after it", "ועוד $it") }, colorsOf(coming))
            else under.change(if (arrived && p.on) clock(over).let { look.words("$it left in this song", "עוד $it לסוף השיר") } else song.artist)
            line.show(if (coming.isNotEmpty()) 0 else 1)
            play.on(p.on); play.contentDescription = if (p.on) look.words("Pause the music", "השהיית המוזיקה") else look.words("Play the music", "הפעלת המוזיקה")
            // Nothing here can be pressed for another device: then there are no buttons at all.
            keys.visibility = if (p.away) View.GONE else View.VISIBLE
            back.may(p.canBack); play.may(p.canPause); next.may(p.canNext && (p.songs.size > 1 || p.repeats || p.alone != null))
            back.waits(follow.pressing == Press.BACK); next.waits(follow.pressing == Press.NEXT)
            play.waits(follow.pressing == Press.PLAY || follow.pressing == Press.PAUSE)
            stop.show(arrived && p.on)
            fold.show(first.ready(all))
            if (h == null) road.hide(this, context) else {
                // On the leg shown the covers have the room its own frame gives, on the others what the whole trip's does.
                val s = stepsOf(legs).getOrNull(shown)
                val whole = framed(legs.map { it.way }, 0.0)
                val all = s == null || s.kind == "start" || s.kind == "arrive"
                val here = if (s == null || all) emptyList() else legs.drop(s.leg).let { l -> if (s.kind == "walk") l.takeWhile { it.kind == "walk" } else l.take(if (l[0].kind == "wait") 2 else 1) }
                val step = if (s == null || all) whole else framed(s, now)
                // On a walk or a ride the rider is already on, the map stays close to them.
                val near = here.firstOrNull()?.takeIf { it.kind != "wait" }?.let { l -> share(l).let { it >= 0 && (l.kind == "walk" || it * l.metres >= 60) } } == true
                // At the start the map is closer than the whole trip, somewhere down to its first leg: the covers keep the more room,
                // and a ring is left out beside one only where it would surely lie on it.
                val close = if (near) CLOSE else if (s?.kind == "start") framed(Step(legs[0].kind, 0), now) else step
                road.show(this, context, draw(h.trip, h.songs, twice), h.songs, colorsOf(h.songs), if (on < 0 || !above) 0.0 else 30.0, close * RING, me(), pin(legs)) { if (it.leg in here) step else whole }
            }
        }

        // The meters a cover takes on navigation's map at a step: it frames the step's way and the bus that comes for it.
        private fun framed(s: Step, now: Long): Double {
            val leg = legs[s.leg]
            val ways = when (s.kind) {
                "wait" -> listOf(leg.at)
                "walk" -> legs.drop(s.leg).takeWhile { it.kind == "walk" }.map { it.way }
                else -> listOf(leg.way)
            }
            // Where the bus is isn't told, only when it comes: as far as one gets in that time.
            val bus = if (s.kind == "wait" || s.kind == "ride") legs.drop(s.leg).firstOrNull { it.kind == "ride" }?.liveDep else null
            val far = if (bus == null) 0.0 else (bus - now).coerceIn(0, 30 * 60_000L) / 1000 * 4.0
            return framed(ways, far, s.kind == "walk")
        }

        private fun framed(ways: List<DoubleArray>, far: Double, walk: Boolean = false): Double {
            // Between this card and the step's, or beside the step's on a low screen (Kav's Navigate.kt).
            val dp = look.dp(context, 1f); val w = rootView.width / dp; val h = rootView.height / dp
            val top = (IntArray(2).also { getLocationInWindow(it) }[1] + height) / dp
            val low = h < 480
            return room(context, ways, (if (low) w - (w * .46f).coerceIn(240f, 340f) else w) * dp.toDouble(),
                (h - top.coerceAtLeast(138f) - if (low) 12f else (h * .3f).coerceIn(160f, 240f) + 88f) * dp.toDouble(), far, walk)
        }

        override fun gone() = road.hide(this)
    }

    private fun clock(ms: Long) = (ms / 1000).let { s -> (if (s >= 3600) "%d:%02d:%02d" else "%2\$d:%3\$02d").format(java.util.Locale.US, s / 3600, s / 60 % 60, s % 60) }

    // Where the rider is by the phone's own last place, or null when that's old or rough. Kav asks for places while a trip is
    // under way; this only reads the last one.
    private fun me(): Pair<Double, Double>? {
        val c = kav.context()
        if (c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val lm = c.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val at: Location = lm.allProviders.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .filter { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < 30_000_000_000L && it.accuracy <= 60 }
            .maxByOrNull { it.elapsedRealtimeNanos } ?: return null
        return at.latitude to at.longitude
    }

    // Where Kav has its pin. A lone ride is a bus it follows to a stop, with none.
    private fun pin(legs: List<Leg>) = legs.lastOrNull()?.way?.takeIf { it.size >= 4 && legs.size > 1 }?.let { it[it.size - 2] to it[it.size - 1] }

    // How far along a leg they are, or -1 when that isn't known or they are off its way.
    private fun share(leg: Leg?): Double {
        if (leg == null || leg.way.size < 4) return -1.0
        val (share, off) = me()?.let { leg.nearest(it.first, it.second) } ?: return -1.0
        return if (off <= 80) share else -1.0
    }

    // -- The songs, one under another ---------------------------------------------------------------------------------

    // Its title says no number: Kav sets it once, and the songs go on.
    private fun list(c: Context, of: () -> Heard?) {
        if (of() != null) kav.ui().sheet(c, look.words("Songs on the way", "שירים בדרך"), Songs(c, of))
    }

    private inner class Songs(c: Context, private val of: () -> Heard?) : Live(c) {
        private inner class Line { val row = SongRow(context); val fold = Unfold(context, row) }
        private val column = look.column(c)
        // The rows of the songs there are; one whose song is over still folds away over them.
        private val lines = ArrayList<Line>()
        private var shown = emptyList<String>()
        private val scroll = object : ScrollView(c) {
            // No taller than what the sheet has room for: the rest scrolls.
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec((resources.displayMetrics.heightPixels * .6f).roundToInt(), MeasureSpec.AT_MOST))
        }.apply { isVerticalScrollBarEnabled = false; addView(column) }
        private val none = Unfold(c, look.text(c, "body", 400, "textSecondary", lines = 3).apply { text = look.words("Nothing is playing now.", "שום דבר לא מתנגן עכשיו."); look.gap(c, "gap3").let { setPadding(0, it, 0, it) } })
        // What comes after a song whose player doesn't say.
        private val rest = look.text(c, "subhead", 400, "textSecondary", lines = 4)
        private val alone = Unfold(c, rest.apply { look.gap(c, "gap3").let { setPadding(0, it, 0, it) } })
        init { addView(look.column(c).apply { put(none, FILL); put(scroll, FILL); put(alone, FILL) }) }

        override fun update(now: Long) {
            val h = of()
            none.show(h == null)
            val app = follow.playing?.alone
            val away = follow.playing?.away == true
            if (away) rest.change(look.words("Playing on another device, so Kav can only show it.", "מתנגן במכשיר אחר, ולכן Kav יכולה רק להראות את השירים.")) else if (app != null) rest.change(look.words("$app doesn't tell Kav what comes next.", "האפליקציה $app לא מספרת לKav מה מתנגן אחר כך."))
            alone.show(h?.more == true && app != null || h != null && away)
            val songs = h?.songs?.map { it.song }.orEmpty()
            val colors = colorsOf(h?.songs.orEmpty())
            val marks = h?.let { draw(it.trip, it.songs).marks }.orEmpty()
            val ids = songs.map { it.id }
            val moves = column.isLaidOut
            fun close(l: Line) = l.fold.show(false, moves) { column.removeView(l.fold) }
            if (ids != shown) {
                // Songs over fold away from the top, and the rest stay the rows they are; in any other change each row
                // fades to its new song.
                val gone = if (ids.isEmpty()) -1 else shown.indexOf(ids[0])
                if (gone > 0) repeat(gone) { close(lines.removeAt(0)) }
                while (lines.size > ids.size) close(lines.removeAt(lines.size - 1))
                while (lines.size < ids.size) lines += Line().also { column.put(it.fold, FILL); it.fold.show(true, moves) }
                shown = ids
            }
            for (i in ids.indices) lines[i].row.set(songs[i], colors[i], if (i == 0 && h!!.songs[0].from <= now + 1000 && follow.playing?.on == true) look.words("Now", "עכשיו") else marks.getOrNull(i)?.name.orEmpty())
        }
    }

    private inner class SongRow(c: Context) : LinearLayout(c) {
        private val art = Picture(c, look, 10f)
        private val title = look.text(c, "body", 400, lines = if (look.big(c)) 2 else 1)
        private val place = look.text(c, "subhead", 400, "textSecondary", lines = if (look.big(c)) 2 else 1)
        private var color = 0
        private var turn: android.animation.ValueAnimator? = null
        // A piece of the line in the song's color: a round dot beside a stop's name would look like the stop.
        private val piece = object : View(c) {
            private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: android.graphics.Canvas) { p.color = color; canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), height / 2f, height / 2f, p) }
        }

        init {
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = if (look.he) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            val s = look.dp(c, 44f).roundToInt(); val g = look.gap(c, "gap2")
            setPadding(0, g, 0, g)
            put(art, s, s)
            // Beside the first line of the place.
            val d = look.dp(c, 4f).roundToInt()
            val at = look.row(c).apply { gravity = Gravity.TOP; put(piece, look.dp(c, 16f).roundToInt(), d, top = (place.lineHeight - d) / 2); put(place, 0, weight = 1f, start = g) }
            put(look.column(c).apply { put(title, FILL); put(at, FILL, top = look.dp(c, 3f).roundToInt()) }, 0, weight = 1f, start = look.gap(c, "gap3"))
        }

        fun set(s: Song, color: Int, where: String) {
            art.set(s, color, covers)
            title.change(look.name(s)); place.change(where)
            title.contentDescription = if (s.artist.isEmpty()) null else "${look.name(s)}, ${s.artist}"
            if (goal == color) return
            goal = color
            turn?.cancel()
            if (!isShown || this.color == 0) { this.color = color; piece.invalidate(); return }
            turn = android.animation.ValueAnimator.ofArgb(this.color, color).apply { duration = 220; addUpdateListener { this@SongRow.color = it.animatedValue as Int; piece.invalidate() }; start() }
        }
        private var goal = 0
    }

    // -- The sign-in --------------------------------------------------------------------------------------------------

    private var attempt: Login.Attempt? = null
    private var page: GooglePage? = null
    private var trouble = ""
    private var account: Account? = null

    /** Why there are no songs though the rider signed in, in one line. */
    private fun lack() = if (youtube.signedIn && music.none && !login.signedIn) look.words("YouTube Music has no queue for you. It syncs one for Premium accounts.", "אין לכם תור בYouTube Music. הוא מסונכרן בחשבונות Premium.") else ""

    /** Where to connect, over a trip's page; it closes once the rider is in. */
    private fun connect(c: Context) = kav.ui().sheet(c, look.words("Your music", "המוזיקה שלכם"), Account(c, true))

    /** The sign-ins: in the extension's part of Settings, and in the sheet over a trip's page. */
    private inner class Account(c: Context, private val sheet: Boolean = false) : FrameLayout(c) {
        private val problem = look.text(c, "subhead", 400, "problem", lines = 4)
        private val told = Unfold(c, problem)
        private val waits = Waits(c, look)
        private val spotify = Swap(c,
            kav.ui().button(c, look.words("Sign in to Spotify", "כניסה לSpotify"), false) { if (attempt == null) signIn(c) },
            // While the page is open: the same place, waiting, and a way out.
            FrameLayout(c).apply {
                addView(kav.ui().button(c, look.words("Cancel", "ביטול"), false) { attempt?.cancel(); attempt = null; show(); follow.tell() })
                val s = look.dp(c, 20f).roundToInt()
                addView(waits, LayoutParams(s, s, Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = look.gap(c, "gap5") })
            },
            kav.ui().button(c, look.words("Sign out of Spotify", "יציאה מSpotify"), false) { if (login.signedIn) { login.signOut(); follow.again(); show() } })
        private val google = Swap(c,
            kav.ui().button(c, look.words("Sign in to YouTube Music", "כניסה לYouTube Music"), false) { if (page == null) signInGoogle(c) },
            kav.ui().button(c, look.words("Sign out of YouTube Music", "יציאה מYouTube Music"), false) { if (youtube.signedIn) { youtube.signOut(); music.forget(); ear.listen(false); follow.again(); show() } })
        private val warns = Unfold(c, small(c, look.words("Gives Kav your whole Google sign-in, not only your music. It stays locked on this phone and is sent only to YouTube Music.",
            "נותנת לKav את כל הכניסה שלכם לGoogle, לא רק למוזיקה. היא נשארת נעולה בטלפון הזה ונשלחת רק לYouTube Music.")))
        private val lacks = small(c, "")
        private val without = Unfold(c, lacks)
        private val open = small(c, look.words("Vivi Music and players like it need no sign-in.", "בVivi Music ובנגנים דומים אין צורך בכניסה."))
        init {
            look.gap(c, "gap4").let { problem.setPadding(it, 0, it, look.gap(c, "gap3")) }
            addView(look.column(c).apply {
                put(told, FILL); put(spotify, FILL)
                put(google, FILL, top = look.gap(c, "gap3")); put(warns, FILL); put(without, FILL)
                put(open, FILL, top = look.gap(c, "gap3"))
            })
            show()
        }
        private fun small(c: Context, words: String) = look.text(c, "subhead", 400, "textSecondary", lines = 6).apply { text = words; look.gap(c, "gap4").let { setPadding(it, look.gap(c, "gap2"), it, 0) } }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); account = this; look.paint(this); show() }
        override fun onDetachedFromWindow() { super.onDetachedFromWindow(); if (account === this) account = null }
        fun show() {
            if (trouble.isNotEmpty()) problem.change(trouble)
            told.show(trouble.isNotEmpty())
            val waiting = attempt != null && !login.signedIn
            waits.show(waiting)
            spotify.show(if (login.signedIn) 2 else if (waiting) 1 else 0)
            google.show(if (youtube.signedIn) 1 else 0)
            warns.show(!youtube.signedIn)
            lack().let { if (it.isNotEmpty()) lacks.change(it); without.show(it.isNotEmpty()) }
        }
        /** Signed in: over a trip's page there's nothing more to do here. */
        fun done() { if (sheet) try { kav.ui().closeSheet(this) } catch (e: LinkageError) { } }
    }

    private fun activityOf(c: Context) = generateSequence(c) { (it as? ContextWrapper)?.baseContext }.firstNotNullOfOrNull { it as? Activity }

    private fun signInGoogle(c: Context) {
        val activity = activityOf(c) ?: return
        trouble = ""
        page = GooglePage(activity, look) { s, _ ->
            page = null
            if (s != null) { youtube.signIn(s); music.forget(); ear.listen(true); follow.again(); account?.done() }
            account?.show()
            follow.tell()
        }.also { it.open() }
        follow.tell()
    }

    private fun signIn(c: Context) {
        val activity = activityOf(c) ?: return
        attempt?.cancel()
        trouble = ""
        val a = try { login.begin() } catch (e: java.io.IOException) {
            trouble = look.words("Another app is signing in to Spotify. Close it and try again.", "אפליקציה אחרת נכנסת עכשיו לSpotify. סגרו אותה ונסו שוב.")
            account?.show()
            follow.tell()
            return
        }
        attempt = a
        account?.show()
        // The page as a sheet over Kav where the browser can: Kav stays in sight under it, so Android doesn't put it to sleep
        // while the rider signs in. Another browser opens it whole.
        val page = Intent(Intent.ACTION_VIEW, Uri.parse(a.url))
            .putExtras(Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) })
            .putExtra("androidx.browser.customtabs.extra.INITIAL_ACTIVITY_HEIGHT_PX", (activity.resources.displayMetrics.heightPixels * .85f).roundToInt())
        try { @Suppress("DEPRECATION") activity.startActivityForResult(page, 0x50) } catch (e: android.content.ActivityNotFoundException) { a.cancel() }
        val left = Left(activity, { a.back }) { a.cancel() }
        follow.tell()
        Thread {
            val done = a.finish(::page)
            main.post {
                left.over()
                if (attempt === a) {
                    attempt = null
                    if (!done && !left.gaveUp) trouble = if (a.offline) look.words("Spotify can't be reached. Check your connection and try again.", "אין חיבור לSpotify. בדקו את החיבור לאינטרנט ונסו שוב.")
                        else look.words("You aren't signed in. Try again.", "לא נכנסתם. נסו שוב.")
                    // Back to Kav, where the rider was: the page over it closes.
                    if (done) account?.done()
                    if (!left.gaveUp) runCatching { activity.startActivity(Intent(activity, activity.javaClass).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                }
                follow.again()
                account?.show()
            }
        }.start()
    }

    /** Tells when the rider closed the page without an answer: Kav in front again, and still so ten seconds later. */
    private inner class Left(private val activity: Activity, private val back: () -> Boolean, private val gone: () -> Unit) : Application.ActivityLifecycleCallbacks {
        var gaveUp = false
            private set
        private val tell = Runnable { if (!back()) { gaveUp = true; gone() } }
        init { activity.application.registerActivityLifecycleCallbacks(this) }
        fun over() { main.removeCallbacks(tell); activity.application.unregisterActivityLifecycleCallbacks(this) }
        override fun onActivityResumed(a: Activity) { if (a === activity) main.postDelayed(tell, 10_000) }
        override fun onActivityPaused(a: Activity) { if (a === activity) main.removeCallbacks(tell) }
        override fun onActivityCreated(a: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) { if (a === activity) { gaveUp = true; gone() } }
    }

    private fun page(done: Boolean): String {
        val words = if (done) look.words("You're signed in. Go back to Kav.", "נכנסתם. אפשר לחזור לKav.") else look.words("You aren't signed in. Go back to Kav and try again.", "לא נכנסתם. חזרו לKav ונסו שוב.")
        return "<!doctype html><html lang=\"${if (look.he) "he\" dir=\"rtl" else "en"}\"><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"><title>Kav</title>" +
            "<style>body{font:600 20px system-ui;display:grid;place-items:center;min-height:90vh;margin:24px;text-align:center;color-scheme:light dark}</style><body>$words</body></html>"
    }
}
