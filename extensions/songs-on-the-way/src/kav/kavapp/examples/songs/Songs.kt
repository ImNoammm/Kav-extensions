package kav.kavapp.examples.songs

import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.hypot

// A trip as the songs heard on it. Plain Kotlin with no Android in it, so it runs in a unit test: the songs a player has
// ahead (Playing), the trip's legs laid out in time (Leg, laid), which song falls where (lay) and what that is on a map
// (Drawing). Times are milliseconds since 1970, places latitude and longitude in degrees.

/** One song or episode. cover: the address of its picture without its size (Covers), or null. title is "" for an ad. */
class Song(val id: String, val title: String, val artist: String, val cover: String?, val ms: Long, val episode: Boolean = false)

/**
 * What a player has: the song on now, first, and those after it, the first one's position being true at `at`.
 * repeats: the last song plays again and again. The three `can` say which buttons the player takes now. idle: no device has
 * it now, and these are the songs it would go on with, from the last one's start. over: how many songs of the list as it
 * was heard are over by now, so a song keeps its number in that list (Span.n) while the list moves on. alone: the name of a
 * player that tells the song on now and nothing of how long the next ones are, else null. away: it plays on another device,
 * where nothing here can press a button.
 */
class Playing(
    val songs: List<Song>, val position: Long, val at: Long, val on: Boolean, val repeats: Boolean = false,
    val canBack: Boolean = true, val canPause: Boolean = true, val canNext: Boolean = true, val idle: Boolean = false,
    val over: Int = 0, val alone: String? = null, val away: Boolean = false,
) {
    val song get() = songs.firstOrNull()

    fun with(songs: List<Song> = this.songs, position: Long = this.position, at: Long = this.at, on: Boolean = this.on) =
        Playing(songs, position, at, on, repeats, canBack, canPause, canNext, idle, alone = alone, away = away)

    /** The same player at another time, the songs over by then gone. Past its last song it has none. */
    fun at(now: Long): Playing {
        if (!on || now <= at) return this
        // Its player says itself when the next one begins: until then the song is in its last second.
        if (alone != null) return with(position = minOf(position + (now - at), (songs[0].ms - 1000).coerceAtLeast(0)), at = now)
        var left = songs
        var pos = position + (now - at)
        var gone = over
        while (left.isNotEmpty() && pos >= left[0].ms) {
            if (repeats && left.size == 1) { val ms = left[0].ms; if (ms > 0) { gone += (pos / ms).toInt(); pos %= ms } else pos = 0; break }
            pos -= left[0].ms
            left = left.subList(1, left.size)
            gone++
        }
        return Playing(left, if (left.isEmpty()) 0 else pos, now, on, repeats, canBack, canPause, canNext, idle, gone, away = away)
    }
}

/**
 * A player on this phone, whose song on now was at `position` `ago` milliseconds back. Heard faster, a song takes less time. after:
 * the songs after it, up to the first whose length isn't known. With none of them known, though it has some or doesn't say
 * (more), it tells only its song on now. once: that one plays again and again.
 */
fun here(song: Song, after: List<Song>, more: Boolean, once: Boolean, position: Long, ago: Long, speed: Double, now: Long, on: Boolean, app: String, back: Boolean, pause: Boolean, next: Boolean): Playing {
    val by = if (speed > 0) speed else 1.0
    val songs = (listOf(song) + after.takeWhile { it.ms > 0 }).map { if (by == 1.0) it else Song(it.id, it.title, it.artist, it.cover, (it.ms / by).toLong(), it.episode) }
    return Playing(songs, ((position / by).toLong() + if (on) ago.coerceAtLeast(0) else 0).coerceIn(0, (songs[0].ms - 1000).coerceAtLeast(0)), now, on, once, back, pause, next,
        alone = app.takeIf { songs.size == 1 && more && !once })
}

private val GUESTS = Regex("\\s*[(\\[](feat|ft|featuring|with)\\b[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE)

/** A title without the guests in brackets, whom the artists' line names already. */
fun short(title: String) = title.replace(GUESTS, "").trim().ifEmpty { title }

/** One song's stretch of time. n: its number in the list as it was heard; one that repeats has a new one each time. */
class Span(val song: Song, val from: Long, val to: Long, val n: Int = 0)

/** The songs from one time to another. A list that ends sooner ends there: what plays then isn't known. */
fun lay(p: Playing, from: Long, to: Long): List<Span> {
    val out = ArrayList<Span>()
    var t = from
    var i = 0
    var n = p.over
    var pos = p.position
    while (i < p.songs.size && t < to) {
        val s = p.songs[i]
        val end = t + (s.ms - pos).coerceAtLeast(0)
        if (end > t) out += Span(s, t, minOf(end, to), n)
        t = end
        pos = 0
        n++
        if (!(p.repeats && i == p.songs.size - 1)) i++ else if (s.ms <= 0) break
    }
    return whole(out)
}

// The last seconds of a song at either end aren't a song of the trip: the one beside it has them, so no time is nobody's.
private fun whole(l: List<Span>): List<Span> {
    val out = ArrayList(l)
    if (out.size > 1 && out[0].let { it.to - it.from } < SLIVER) { val a = out.removeAt(0); out[0] = out[0].let { Span(it.song, a.from, it.to, it.n) } }
    if (out.size > 1 && out.last().let { it.to - it.from } < SLIVER) { val z = out.removeAt(out.size - 1); out[out.size - 1] = out.last().let { Span(it.song, it.from, z.to, it.n) } }
    return out
}

private const val SLIVER = 10_000L

// A trip that starts within this is counted from the song that plays then; a later one from the song on now, since
// nobody knows what will play in an hour. So is one while the music is paused: no song goes by until it's on again.
private const val SOON = 30 * 60_000L

/** The songs up to a trip's end: those on the trip itself, and all of them, which begin sooner when the music is on before it starts. */
class Ahead(val trip: List<Span>, val all: List<Span>)

/** The songs of a trip that leaves, or left, at `from` and gets there at `to`. What was heard on it before now isn't known. */
fun ahead(p: Playing, now: Long, from: Long, to: Long): Ahead {
    val start = maxOf(from, now)
    val here = p.at(now)
    if (!p.on || start - now > SOON) return lay(here, start, to).let { Ahead(it, it) }
    val all = lay(here, now, to)
    return Ahead(whole(all.filter { it.to > start }.map { if (it.from >= start) it else Span(it.song, start, it.to, it.n) }), all)
}

/** A stop or a turn on a leg's way: its name, how far along it is, and for a stop where Kav has its mark. */
class Place(val name: String, val along: Double, val on: Pair<Double, Double>? = null)

/**
 * A leg of a trip: its times, its way with the meters up to each point, and what is on it. at: where it begins. ends: where
 * Kav has its rings, the stops it's boarded and left at put on the ride's own road. NaN where the rider goes on inside a
 * station: its platforms have marks of their own.
 */
class Leg(
    val kind: String, val dep: Long, val arr: Long, val liveDep: Long?, val liveArr: Long?,
    val way: DoubleArray, val from: Place, val to: Place, val places: List<Place>, val at: DoubleArray,
    val ends: DoubleArray? = null,
) {
    val along: DoubleArray = DoubleArray(way.size / 2).also { a ->
        for (i in 1 until a.size) a[i] = a[i - 1] + metres(way[2 * i - 2], way[2 * i - 1], way[2 * i], way[2 * i + 1])
    }
    val metres: Double get() = along.lastOrNull() ?: 0.0

    /** The part of its way from one share of it to another. */
    fun slice(from: Double, to: Double): DoubleArray {
        if (way.size < 4 || to <= from) return DoubleArray(0)
        val a = from * metres; val b = to * metres
        val out = ArrayList<Double>()
        point(a).let { out += it.first; out += it.second }
        for (i in along.indices) if (along[i] > a && along[i] < b) { out += way[2 * i]; out += way[2 * i + 1] }
        point(b).let { out += it.first; out += it.second }
        return out.toDoubleArray()
    }

    fun point(metres: Double): Pair<Double, Double> {
        if (way.size < 4) return at[0] to at[1]
        val i = (1 until along.size).firstOrNull { along[it] >= metres } ?: (along.size - 1)
        val len = along[i] - along[i - 1]
        val t = if (len <= 0) 0.0 else ((metres - along[i - 1]) / len).coerceIn(0.0, 1.0)
        return way[2 * i - 2] + (way[2 * i] - way[2 * i - 2]) * t to way[2 * i - 1] + (way[2 * i + 1] - way[2 * i - 1]) * t
    }

    /** How far along its way the place nearest to a point is, as a share of it, and how far from the way the point is. */
    fun nearest(lat: Double, lon: Double): Pair<Double, Double> {
        var best = Double.MAX_VALUE; var share = 0.0
        val kx = cos(Math.toRadians(lat)) * 111_320.0
        for (i in 1 until along.size) {
            val ax = (way[2 * i - 1] - lon) * kx; val ay = (way[2 * i - 2] - lat) * 110_574.0
            val dx = (way[2 * i + 1] - lon) * kx - ax; val dy = (way[2 * i] - lat) * 110_574.0 - ay
            val len = dx * dx + dy * dy
            val t = if (len == 0.0) 0.0 else ((-ax * dx - ay * dy) / len).coerceIn(0.0, 1.0)
            val d = hypot(ax + dx * t, ay + dy * t)
            if (d < best) { best = d; share = (along[i - 1] + (along[i] - along[i - 1]) * t) / metres.coerceAtLeast(1.0) }
        }
        return share to best
    }

    /** Where on it a share of its way is, in words: the stop or the street, or the stop it waits at. */
    fun name(share: Double): String {
        val m = share * metres
        return when (kind) {
            "ride" -> places.minByOrNull { kotlin.math.abs(it.along - m) }?.name ?: from.name
            "wait" -> from.name
            // A street whose name isn't known in the rider's language is told by the stop the walk goes to.
            else -> places.lastOrNull { it.along <= m }?.name?.ifEmpty { to.name.ifEmpty { from.name } } ?: from.name.ifEmpty { to.name }
        }
    }
}

fun metres(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double =
    hypot((bLon - aLon) * cos(Math.toRadians((aLat + bLat) / 2)) * 111_320.0, (bLat - aLat) * 110_574.0)

/** A trip's legs, as Kav tells an extension about a route (docs/hooks.md, "A leg"). he: whether Hebrew street names, all Kav has, are shown. */
fun legsOf(trip: JSONObject, he: Boolean): List<Leg> {
    val a = trip.optJSONArray("legs") ?: return emptyList()
    val legs = (0 until a.length()).map(a::getJSONObject)
    val roads = legs.map { polyline(it.optString("shape")) }
    val ways = joined(legs.map { it.optString("kind") }, roads, legs.map { place(it.getJSONObject("from")) }, legs.map { place(it.getJSONObject("to")) })
    val ends = ends(legs, roads)
    return legs.mapIndexed { i, l ->
        fun time(k: String) = if (l.isNull(k)) null else l.getLong(k) * 1000
        val end = l.getJSONObject("to")
        val start = l.getJSONObject("from")
        fun name(o: JSONObject) = if (o.isNull("name")) "" else o.optString("name")
        val kind = l.optString("kind")
        val way = ways[i]
        // The rider waits where the ride's way begins.
        val at = if (kind == "wait") (i + 1 until ways.size).firstOrNull { ways[it].size >= 4 }?.let { ways[it].copyOf(2) } else if (way.size >= 2) way.copyOf(2) else null
        val bare = Leg(kind, time("dep") ?: 0, time("arr") ?: 0, time("liveDep"), time("liveArr"), way,
            Place(name(start), 0.0), Place(name(end), 0.0), emptyList(), at ?: place(start) ?: doubleArrayOf(0.0, 0.0), ends[i])
        val places = ArrayList<Place>()
        l.optJSONArray("stopList")?.let { s ->
            for (j in 0 until s.length()) s.getJSONObject(j).let { places += Place(name(it), bare.nearest(it.optDouble("lat"), it.optDouble("lon")).first * bare.metres, place(it)?.let { p -> onto(roads[i], p) }) }
        }
        if (places.isEmpty()) l.optJSONArray("turns")?.let { t ->
            // Its turns are told along its own road, which may begin a little after its way does.
            var m = roads[i].takeIf { it.size >= 2 }?.let { metres(way[0], way[1], it[0], it[1]) } ?: 0.0
            for (j in 0 until t.length()) t.getJSONObject(j).let { places += Place(it.optString("street").takeIf { n -> he || n.none { c -> c in 'א'..'ת' } }.orEmpty(), m); m += it.optDouble("metres", 0.0) }
        }
        Leg(bare.kind, bare.dep, bare.arr, bare.liveDep, bare.liveArr, way, bare.from, bare.to, places, bare.at, ends[i])
    }
}

// Where Kav has the rings of each leg that isn't walked (RouteMap.kt, rideRings): a change at one stop has one, between both roads.
private fun ends(legs: List<JSONObject>, roads: List<DoubleArray>): List<DoubleArray?> {
    val rides = legs.indices.filter { legs[it].optString("kind").let { k -> k != "walk" && k != "wait" } && roads[it].size >= 4 }
    val out = legs.indices.map { i -> if (i !in rides) null else listOf("from", "to").flatMapIndexed { k, end ->
        (place(legs[i].getJSONObject(end))?.let { onto(roads[i], it) } ?: roads[i].let { r -> if (k == 0) r[0] to r[1] else r[r.size - 2] to r[r.size - 1] }).toList()
    }.toDoubleArray() }
    for ((a, b) in rides.zipWithNext()) {
        val stop = legs[a].getJSONObject("to").opt("stop")
        if (stop !is String || stop != legs[b].getJSONObject("from").opt("stop")) continue
        for (k in 0..1) { val x = (out[a]!![2 + k] + out[b]!![k]) / 2; out[a]!![2 + k] = x; out[b]!![k] = x }
    }
    fun inside(i: Int, by: Int): Boolean {
        val k = if (legs.getOrNull(i + by)?.optString("kind") == "wait") i + 2 * by else i + by
        return legs.getOrNull(k)?.optString("kind") == "walk" && roads[k].size < 4
    }
    for (i in rides) { if (inside(i, -1)) out[i]!!.fill(Double.NaN, 0, 2); if (inside(i, 1)) out[i]!!.fill(Double.NaN, 2, 4) }
    return out
}

// The place on a road nearest to this one.
private fun onto(road: DoubleArray, p: DoubleArray): Pair<Double, Double> =
    if (road.size < 4) p[0] to p[1] else Leg("", 0, 0, null, null, road, Place("", 0.0), Place("", 0.0), emptyList(), road).run { point(nearest(p[0], p[1]).first * metres) }

private fun place(o: JSONObject): DoubleArray? = doubleArrayOf(o.optDouble("lat"), o.optDouble("lon")).takeIf { p -> p.none { it.isNaN() } }

/**
 * The legs' ways as one with no gap: Kav tells a walk to the edge of the street and the ride from the middle of its road, and
 * a walk inside a station with no way at all. What is between goes to the walk, on whose legs it is done. from, to: where a
 * leg without a way begins and ends.
 */
fun joined(kinds: List<String>, roads: List<DoubleArray>, from: List<DoubleArray?>, to: List<DoubleArray?>): List<DoubleArray> {
    val ways = roads.toMutableList()
    val on = kinds.indices.filter { kinds[it] != "wait" }
    for ((k, i) in on.withIndex()) if (ways[i].size < 4) {
        val a = on.take(k).lastOrNull { ways[it].size >= 4 }?.let { ways[it].copyOfRange(ways[it].size - 2, ways[it].size) } ?: from[i]
        val b = on.drop(k + 1).firstOrNull { roads[it].size >= 4 }?.takeIf { on[k + 1] == it }?.let { roads[it].copyOf(2) } ?: to[i]
        ways[i] = if (a != null && b != null) a + b else DoubleArray(0)
    }
    val real = on.filter { ways[it].size >= 4 }
    for ((a, b) in real.zipWithNext()) {
        val e = ways[a].copyOfRange(ways[a].size - 2, ways[a].size); val s = ways[b].copyOf(2)
        if (e[0] == s[0] && e[1] == s[1]) continue
        if (kinds[a] == "walk") ways[a] += s else ways[b] = e + ways[b]
    }
    return ways
}

/** Google's encoded polyline at five decimal places, as latitude, longitude, latitude... */
fun polyline(s: String): DoubleArray {
    val out = ArrayList<Double>()
    var i = 0; var lat = 0; var lon = 0
    fun next(): Int {
        var shift = 0; var r = 0
        while (i < s.length) { val b = s[i++].code - 63; r = r or ((b and 31) shl shift); shift += 5; if (b < 32) break }
        return if (r and 1 != 0) (r shr 1).inv() else r shr 1
    }
    while (i < s.length) { lat += next(); lon += next(); out += lat / 1e5; out += lon / 1e5 }
    return out.toDoubleArray()
}

/** A leg in time as it's expected now: from `share` of its way at `from` to its end at `to`. */
class Timed(val leg: Leg, val from: Long, val to: Long, val share: Double = 0.0) {
    fun shareAt(t: Long) = if (to <= from) 1.0 else share + (1 - share) * ((t - from).toDouble() / (to - from)).coerceIn(0.0, 1.0)
}

// What is left of a leg that should be over by now and isn't.
private const val LATE = 15_000L

/** When the rider sets out: a first bus that runs late is waited for at home, as Kav's own time to leave has it (LeaveNow.kt). */
fun leaves(legs: List<Leg>): Long {
    val first = legs.firstOrNull() ?: return 0
    val ride = legs.firstOrNull { it.kind != "walk" && it.kind != "wait" }?.takeIf { it !== first }
    return first.dep + (ride?.liveDep?.minus(ride.dep) ?: 0).coerceAtLeast(0)
}

/**
 * The trip's legs in time. Before it starts (current -1), from when the rider leaves for it. Under way, from now, the leg the
 * rider is on first; share: how far along it they are, or -1 when that isn't known, and then its times tell. Walks take
 * what they take, a ride leaves by its live time or the plan's but never before the rider is there, and a wait is what
 * is left between them, so a late bus moves all that comes after it.
 */
fun laid(legs: List<Leg>, now: Long, current: Int = -1, share: Double = -1.0): List<Timed> {
    val out = ArrayList<Timed>()
    val first = maxOf(current, 0)
    var t = if (current < 0) leaves(legs) else now
    for (i in first until legs.size) {
        val l = legs[i]
        val dep = l.liveDep ?: l.dep
        // A ride with one live time keeps the plan's length: one end late says nothing of the other.
        val long = (if (l.liveDep != null && l.liveArr != null) l.liveArr - l.liveDep else l.arr - l.dep).coerceAtLeast(0)
        val on = i == current
        val timed = when {
            l.kind == "wait" -> {
                val ride = legs.getOrNull(i + 1)
                Timed(l, t, maxOf(t, if (ride != null) ride.liveDep ?: ride.dep else l.arr))
            }
            !on -> maxOf(t, if (l.kind == "ride") dep else t).let { Timed(l, it, it + long) }
            else -> {
                val end = l.liveArr ?: if (share >= 0) now + ((1 - share) * long).toLong() else l.arr
                val left = (end - now).coerceIn(LATE, maxOf(long, LATE))
                Timed(l, now, now + left, if (share >= 0) share.coerceAtMost(0.999) else if (long > 0) (1 - left.toDouble() / long).coerceIn(0.0, 0.999) else 0.0)
            }
        }
        out += timed
        t = timed.to
    }
    return out
}

/**
 * The same legs when Kav counts on getting there at another time, in milliseconds, 0 when it doesn't say: on a later bus than the
 * plan's the rider waits longer for the first ride to come, and on a ride that is late all of it takes longer. least: a smaller
 * difference is none.
 */
fun until(trip: List<Timed>, eta: Long, least: Long = 60_000): List<Timed> {
    val more = if (eta > 0 && trip.isNotEmpty()) eta - trip.last().to else 0
    if (kotlin.math.abs(more) < least) return trip
    val on = trip[0].takeIf { it.leg.kind == "ride" && it.share > 0 }
    val next = trip.indexOfFirst { it.leg.kind == "ride" }
    // Only the ride under way may be sooner than thought: nobody rides a bus before it comes.
    if (next < 0 || on == null && more < 0) return trip
    return trip.mapIndexed { i, t -> when {
        on != null -> if (i == 0) Timed(t.leg, t.from, maxOf(t.to + more, t.from + LATE), t.share) else maxOf(more, trip[0].from + LATE - trip[0].to).let { Timed(t.leg, t.from + it, t.to + it) }
        i == next - 1 && t.leg.kind == "wait" -> Timed(t.leg, t.from, t.to + more)
        i >= next -> Timed(t.leg, t.from + more, t.to + more, t.share)
        else -> t
    } }
}

/**
 * On a ride the time it ends is worked out from where the rider is, and each new place moves it by seconds: a song at the very
 * end would come and go with them. Here it stays as it was until it moves by more.
 */
class Steady {
    private var end = 0L
    fun of(trip: List<Timed>): List<Timed> {
        if (trip.firstOrNull()?.let { it.leg.kind == "ride" && it.share > 0 } != true) return trip
        if (kotlin.math.abs(trip.last().to - end) > 30_000) end = trip.last().to
        return until(trip, end, 0)
    }
}

/** A step of Kav's navigation: its kind, and the first of the trip's legs it is of. */
class Step(val kind: String, val leg: Int)

/**
 * The steps Kav makes of a trip's legs: the start, then one for walks one after another, two for a ride (its wait, then
 * itself), one for a taxi, a bike or a car, then the end.
 */
fun stepsOf(legs: List<Leg>): List<Step> {
    val out = arrayListOf(Step("start", 0))
    var i = 0
    while (i < legs.size) {
        val l = legs[i]
        when (l.kind) {
            "walk" -> {
                var j = i; var metres = 0.0; var ms = 0L
                while (j < legs.size && legs[j].kind == "walk") { metres += legs[j].metres; ms += legs[j].arr - legs[j].dep; j++ }
                if (ms >= 60_000 || metres > 30) out += Step("walk", i)
                i = j - 1
            }
            "wait" -> Unit
            "ride" -> { out += Step("wait", if (legs.getOrNull(i - 1)?.kind == "wait") i - 1 else i); out += Step("ride", i) }
            else -> out += Step(l.kind, i)
        }
        i++
    }
    return out + Step("arrive", legs.size)
}

/** The leg navigation's step is on. index: the leg Kav gave with the step, -1 for none. */
fun legOfStep(legs: List<Leg>, step: Int, kind: String, index: Int): Int = when {
    kind == "wait" && index > 0 && legs.getOrNull(index - 1)?.kind == "wait" -> index - 1
    index >= 0 -> index
    kind == "arrive" -> legs.size
    kind == "start" -> 0
    else -> stepsOf(legs).getOrNull(step)?.takeIf { it.kind == kind }?.leg ?: legs.indexOfFirst { it.kind == "walk" }.coerceAtLeast(0)
}

/** One song's piece of road. */
class Piece(val span: Int, val way: DoubleArray, val walk: Boolean)

/** Where a song begins. wait: at a stop, while the rider waits there. shown: some of the way goes by with it, not only waiting. leg: where that is. */
class Mark(val span: Int, val lat: Double, val lon: Double, val name: String, val wait: Boolean, val shown: Boolean, val leg: Leg? = null)

/** What Kav marks on the way: where the rider sets out from, a stop a ride is boarded or left at, one it only calls at. */
enum class At { START, END, CALL }

/** One of these, and the song on there. */
class Stop(val span: Int, val lat: Double, val lon: Double, val at: At = At.END)

/** end: when the trip gets there. */
class Drawing(val pieces: List<Piece>, val marks: List<Mark>, val stops: List<Stop>, val end: Long)

/** What the songs are on the trip's way: each one's road, where each begins, and the stops their roads go over. */
fun draw(trip: List<Timed>, songs: List<Span>, twice: Twice? = null): Drawing {
    val pieces = ArrayList<Piece>()
    val marks = ArrayList<Mark>()
    // Where the way still to go begins, in meters of the whole trip: a road ridden already hides nothing.
    val here = twice?.let { w -> trip.firstOrNull { it.leg.way.size >= 4 && it.to > it.from }?.let { w.start(it.leg) + it.shareAt(songs.firstOrNull()?.from ?: it.from) * it.leg.metres } } ?: 0.0
    songs.forEachIndexed { n, s ->
        var moves = false
        for (l in trip) {
            val a = maxOf(s.from, l.from); val b = minOf(s.to, l.to)
            if (b <= a || l.leg.kind == "wait") continue
            val from = l.shareAt(a); val to = l.shareAt(b)
            moves = moves || l.leg.way.size >= 4 && to > from
            for ((x, y) in twice?.open(l.leg, from, to, here) ?: listOf(from to to)) {
                val way = l.leg.slice(x, y)
                if (way.size >= 4) pieces += Piece(n, way, l.leg.kind == "walk")
            }
        }
        val l = trip.firstOrNull { s.from < it.to && it.to > it.from } ?: trip.lastOrNull() ?: return@forEachIndexed
        val share = l.shareAt(maxOf(s.from, l.from))
        val wait = l.leg.kind == "wait"
        val (lat, lon) = if (wait) l.leg.at[0] to l.leg.at[1] else l.leg.point(share * l.leg.metres)
        // On a walk with no name of its own, the next stop on the trip, or on its last walk the stop that walk is from.
        val i = trip.indexOf(l)
        val name = l.leg.name(share).ifEmpty { trip.drop(i + 1).firstOrNull { it.leg.from.name.isNotEmpty() }?.leg?.from?.name ?: trip.take(i).lastOrNull { it.leg.to.name.isNotEmpty() }?.leg?.to?.name.orEmpty() }
        marks += Mark(n, lat, lon, name, wait, moves, l.leg)
    }
    return Drawing(pieces, marks, stops(trip, songs), trip.lastOrNull()?.to ?: 0)
}

// Two stops nearer than this are one mark on Kav's map (RouteMap.kt).
private const val SAME_STOP = 15.0

// The marks Kav has on the way still to go (RouteMap.kt, tripStops), a later one over those before it.
private fun stops(trip: List<Timed>, songs: List<Span>): List<Stop> {
    fun stop(t: Long, lat: Double, lon: Double, at: At) = songs.indexOfLast { t >= it.from && t <= it.to }.takeIf { it >= 0 && !lat.isNaN() }?.let { Stop(it, lat, lon, at) }
    // A ring where one ride is left and the next is boarded is there once, in the color of the song that goes on from it.
    val ends = trip.flatMap { l -> l.leg.ends?.let { e -> listOfNotNull(if (l.share == 0.0) stop(l.from, e[0], e[1], At.END) else null, stop(l.to, e[2], e[3], At.END)) }.orEmpty() }
        .reversed().distinctBy { it.lat to it.lon }
    val calls = ArrayList<Stop>()
    val before = ArrayList<Leg>()
    fun taken(lat: Double, lon: Double) = (ends + calls).any { metres(lat, lon, it.lat, it.lon) < SAME_STOP }
    for (l in trip) {
        if (l.leg.kind == "walk" || l.leg.kind == "wait" || l.leg.way.size < 4) continue
        for (p in l.leg.places.drop(1).dropLast(1)) {
            val (lat, lon) = p.on ?: continue
            val share = p.along / l.leg.metres
            if (share <= l.share || taken(lat, lon) || before.any { it.nearest(lat, lon).second < SAME_STOP }) continue
            stop(l.from + ((l.to - l.from) * (share - l.share) / (1 - l.share)).toLong(), lat, lon, At.CALL)?.let { calls += it }
        }
        before += l.leg
    }
    val start = trip.firstOrNull { it.leg.way.size >= 4 }?.takeIf { it.share == 0.0 && !taken(it.leg.way[0], it.leg.way[1]) }?.let { stop(it.from, it.leg.way[0], it.leg.way[1], At.START) }
    return calls.reversed() + listOfNotNull(start) + ends
}

/**
 * The roads a trip goes over twice, there and back. One line would lie on the other there, and which of the two is on top
 * isn't the extension's to say: so the way that comes first has the road until it's behind the rider, then the other.
 */
class Twice(private var legs: List<Leg>) {
    private val starts = DoubleArray(legs.size).also { a -> for (i in 1 until a.size) a[i] = a[i - 1] + legs[i - 1].metres }
    // For each leg by its number, the places along it that lie on a road taken sooner, STEP apart, and where in the trip that was.
    private val under = HashMap<Int, List<DoubleArray>>()

    init {
        // The ways as short pieces, in squares of a net so that only what is near is looked at.
        val kx = 111_320.0 * cos(Math.toRadians(legs.firstOrNull { it.way.size >= 4 }?.way?.get(0) ?: 0.0)); val ky = 110_574.0
        val net = HashMap<Long, ArrayList<DoubleArray>>()
        val found = HashMap<Int, ArrayList<DoubleArray>>()
        fun square(x: Double, y: Double) = Math.floorDiv(x.toLong(), NET) * 4_000_000L + Math.floorDiv(y.toLong(), NET)
        legs.forEachIndexed { k, l ->
            if (l.kind == "wait") return@forEachIndexed
            for (i in 1 until l.along.size) {
                val len = l.along[i] - l.along[i - 1]
                if (len <= 0) continue
                val ax = l.way[2 * i - 1] * kx; val ay = l.way[2 * i - 2] * ky
                val dx = l.way[2 * i + 1] * kx - ax; val dy = l.way[2 * i] * ky - ay
                val parts = Math.ceil(len / STEP).toInt()
                for (j in 0 until parts) {
                    val t = (j + .5) / parts
                    val x = ax + dx * t; val y = ay + dy * t; val s = starts[k] + l.along[i - 1] + len * t
                    var by = -1.0
                    for (u in -1..1) for (v in -1..1) net[square(x + u * NET, y + v * NET)]?.forEach { p ->
                        // How far this place is from the piece of road p, which lies around its middle.
                        if (s - p[2] > TURN) {
                            val e = ((x - p[0]) * p[3] + (y - p[1]) * p[4]).coerceIn(-p[5], p[5])
                            if (hypot(x - p[0] - p[3] * e, y - p[1] - p[4] * e) < SAME_ROAD) by = maxOf(by, p[2])
                        }
                    }
                    if (by >= 0) found.getOrPut(k) { ArrayList() } += doubleArrayOf(s - starts[k], len / parts / 2, by)
                    net.getOrPut(square(x, y)) { ArrayList() } += doubleArrayOf(x, y, s, dx / len, dy / len, len / parts / 2)
                }
            }
        }
        // A road only crossed isn't one ridden twice.
        for ((k, l) in found) under[k] = runs(l).filter { r -> r.sumOf { it[1] * 2 } >= CROSSED }.flatten()
    }

    private fun runs(l: List<DoubleArray>): List<List<DoubleArray>> {
        val out = ArrayList<ArrayList<DoubleArray>>()
        for (p in l) if (out.isNotEmpty() && out.last().last().let { p[0] - p[1] - it[0] - it[1] } < 1) out.last() += p else out += arrayListOf(p)
        return out
    }

    /** The same for the legs told anew, or for others when their ways are different: this takes a while on a long trip. */
    fun of(now: List<Leg>): Twice {
        if (now.size != legs.size || now.indices.any { !now[it].way.contentEquals(legs[it].way) }) return Twice(now)
        legs = now
        return this
    }

    /** How far into the trip a leg begins, in meters. */
    fun start(leg: Leg) = starts.getOrElse(legs.indexOf(leg)) { 0.0 }

    /** The parts of a leg from one share of it to another that aren't on a road still to be taken before. here: how far into the trip the rider is. */
    fun open(leg: Leg, from: Double, to: Double, here: Double): List<Pair<Double, Double>> {
        val hidden = under[legs.indexOf(leg)]?.filter { it[2] >= here }
        if (hidden.isNullOrEmpty()) return listOf(from to to)
        val out = ArrayList<Pair<Double, Double>>()
        var a = from
        for (r in runs(hidden)) {
            val x = r.first().let { it[0] - it[1] } / leg.metres; val y = r.last().let { it[0] + it[1] } / leg.metres
            if (y <= a || x >= to) continue
            if (x > a) out += a to x
            a = y
        }
        if (a < to) out += a to to
        return out
    }

    private companion object { const val STEP = 10.0; const val NET = 15L; const val TURN = 12.0; const val SAME_ROAD = 3.0; const val CROSSED = 20.0 }
}

// The meters of a pixel at the equator at zoom 16, the closest Kav's map comes when it frames a way, and at 18.4 a walk.
private const val CLOSEST = 40_075_017.0 / (256 shl 16)
private const val WALKING = CLOSEST / 5.28

/** The meters of a pixel on Kav's map when it frames these ways in wide by high pixels. far: meters the frame reaches past them. */
fun scale(ways: List<DoubleArray>, wide: Double, high: Double, far: Double = 0.0, walk: Boolean = false): Double {
    var n = -90.0; var s = 90.0; var e = -180.0; var w = 180.0
    for (a in ways) for (i in a.indices step 2) { n = maxOf(n, a[i]); s = minOf(s, a[i]); e = maxOf(e, a[i + 1]); w = minOf(w, a[i + 1]) }
    if (n < s) return 0.0
    val k = cos(Math.toRadians(n))
    return maxOf((if (walk) WALKING else CLOSEST) * k, (n - s) * 110_574 / high, (e - w) * 111_320 * k / wide) + far / wide
}

/**
 * The songs' places that get a cover on the map: the first always, then as many as have room, spread as evenly as that many
 * can be. room: meters no other may be nearer to it than, the less of two that differ. from, to: the way's ends, which have marks of Kav's own.
 */
fun spread(marks: List<Mark>, from: Pair<Double, Double>?, to: Pair<Double, Double>?, room: (Mark) -> Double): List<Mark> {
    fun pick(more: Double): List<Mark> {
        val out = ArrayList<Mark>()
        for (m in marks) {
            val free = listOfNotNull(from, to).all { metres(m.lat, m.lon, it.first, it.second) > room(m) * .6 }
            if (out.isEmpty() || free && out.all { metres(m.lat, m.lon, it.lat, it.lon) >= minOf(room(m), room(it)) * more }) out += m
        }
        return out
    }
    var more = 1.0
    var best = pick(more)
    // Further apart for as long as none is lost to it.
    while (best.size > 1) { more *= 1.05; best = pick(more).takeIf { it.size >= best.size } ?: break }
    return best
}
