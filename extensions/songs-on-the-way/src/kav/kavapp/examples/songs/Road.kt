package kav.kavapp.examples.songs

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import kav.kavapp.api.KavMap
import kotlin.math.abs
import kotlin.math.roundToInt

// The trip's way on Kav's map, song by song: a line in each song's color, and its cover on
// the line where the song before it changes to it. Kav's own way stays under it, and its edge around it. Its stops' rings have
// the line's own color, so each is drawn again over Kav's in the color of the song there. above: whether an extension's lines
// lie over Kav's marks too, which before Kav 6.0 they do. Called on the main thread.
class Road(private val map: KavMap, private val look: Look, private val covers: Covers, private val above: Boolean) {
    private class Line(val way: DoubleArray, val color: Int, val wide: Float)
    private enum class Kind { START, END, /* where the rider stands, their arrow in it */ HERE, CALL, PIN, COVER }
    private class Spot(val kind: Kind, val lat: Double, val lon: Double, val color: Int, val song: Song? = null)

    private var lines = emptyList<Line>()
    private var spots = emptyList<Spot>()
    private var sentLines = 0
    private var sentSpots = 0
    private var seen = 0L
    private var fading = false
    private val main = Handler(Looper.getMainLooper())
    private val pins = HashMap<String, Bitmap>()
    private var owner: Any? = null

    /**
     * The songs drawn for one screen. gap: meters left open at the start, for the rider's own mark, which Kav's map would
     * otherwise have under the line. touch: how near a stop's ring and a cover touch. me: where the rider is, if known. pin:
     * where Kav has its pin. room: how far from others a cover is at the least. In meters all.
     */
    fun show(by: Any, c: Context, d: Drawing, songs: List<Span>, colors: IntArray, gap: Double, touch: Double, me: Pair<Double, Double>?, pin: Pair<Double, Double>?, room: (Mark) -> Double) {
        owner = by
        var left = gap
        val parts = d.pieces.mapNotNull { x ->
            val way = if (left > 0) trim(x.way, left).also { if (it.isEmpty()) left -= length(x.way) else left = 0.0 } else x.way
            way.takeIf { it.size >= 4 }?.let { Line(it, colors[x.span], if (x.walk) 3f else 4f) }
        }
        // An extension is told the road to a meter, so from near Kav's own line would show beside this one: the edge Kav has
        // around it is drawn under this one too. Kav 5.5 has no order of lines.
        val edges = ArrayList<DoubleArray>()
        if (!above) for (l in parts) {
            val last = edges.lastOrNull()
            if (last != null && last[last.size - 2] == l.way[0] && last[last.size - 1] == l.way[1]) edges[edges.size - 1] = last + l.way.copyOfRange(2, l.way.size) else edges += l.way
        }
        val new = edges.map { Line(it, look.color("bg"), EDGE) } + parts
        // Kept off the start of the first song's way, where the rider is, and the pin at the end.
        val from = d.pieces.firstOrNull { it.span == 0 }?.way?.let { it[0] to it[1] }; val to = d.pieces.lastOrNull()?.way?.let { it[it.size - 2] to it[it.size - 1] }
        val put = spread(d.marks.filter { it.shown && it.span > 0 }, from, to, room)
            // Not before its cover is here: then it fades in as it stays.
            .filter { covers.settled(songs[it.span].song) }.map { Spot(Kind.COVER, it.lat, it.lon, colors[it.span], songs[it.span].song) }
        fun Stop.to(p: Pair<Double, Double>?) = if (p == null) Double.MAX_VALUE else metres(lat, lon, p.first, p.second)
        val rings = d.stops.filter { p ->
            // On Kav 5.5 the lower mark on the screen lies over the other, and Kav has no ring beside the rider or the pin.
            if (above) put.none { near(it, p.lat, p.lon, touch * .6) } && p.to(pin) > touch && (gap <= 0 || p.to(from) > gap) else p.at != At.START
        }.map { p ->
            // Where the song changes under the ring itself, it's the color the way goes on in.
            val span = d.marks.firstOrNull { it.span == p.span + 1 && p.to(it.lat to it.lon) < touch * .4 }?.span ?: p.span
            Spot(when (p.at) { At.START -> Kind.START; At.CALL -> Kind.CALL; At.END -> if (p.to(me) < minOf(touch * .3, AT_STOP)) Kind.HERE else Kind.END }, p.lat, p.lon, colors[span])
        }
        // The pin stands over the rings, as on Kav's own map, also where the rider zooms out, and the covers over both.
        val end = if (!above && pin != null && rings.any { near(it, pin.first, pin.second, maxOf(touch * 1.6, 400.0)) }) listOf(Spot(Kind.PIN, pin.first, pin.second, look.accent)) else emptyList()
        val all = rings + end + put
        val now = System.currentTimeMillis()
        val same = new.size == lines.size && new.indices.all { new[it].color == lines[it].color } && all.size == spots.size &&
            all.indices.all { all[it].color == spots[it].color && all[it].kind == spots[it].kind && all[it].song?.id == spots[it].song?.id && near(all[it], spots[it].lat, spots[it].lon, 400.0) }
        // Only the rider moving on, a time a little off or a cover that came: put there with no fade, and not each second.
        if (same) {
            val came = all.any { key(it) !in pins }
            fun still(a: DoubleArray, b: DoubleArray) = abs(a[0] - b[0]) + abs(a[1] - b[1]) < 5e-5 && abs(a[a.size - 2] - b[b.size - 2]) + abs(a[a.size - 1] - b[b.size - 1]) < 5e-5
            if (!came && (fading || now - seen < 2000 || new.indices.all { still(new[it].way, lines[it].way) })) return
            seen = now; lines = new; spots = all
            if (!fading) send(c)
            return
        }
        seen = now
        // Halfway to the new look at once, the rest a moment later: each change is the whole drawing sent to the map
        // again, so there are two and no more.
        val first = lines.isEmpty()
        val half = IntArray(new.size) { i -> if (new[i].wide == EDGE) { if (first) 0 else new[i].color } else colorAt(new[i])?.let { mix(it, new[i].color, .5f) } ?: faint(new[i].color) }
        val was = spots
        fun before(s: Spot) = was.firstOrNull { it.kind == s.kind && it.song?.id == s.song?.id && near(it, s.lat, s.lon, if (s.song == null) 1.0 else 400.0) }
        val halves = all.map { s -> s to (before(s)?.let { o -> if (o.color == s.color) pin(c, s) else draw(c, s, mix(o.color, s.color, .5f)) } ?: faint(pin(c, s))) } +
            was.filter { o -> all.none { it.kind == o.kind && it.song?.id == o.song?.id && near(it, o.lat, o.lon, if (o.song == null) 1.0 else 400.0) } }.map { it to faint(pin(c, it)) }
        lines = new; spots = all
        main.removeCallbacksAndMessages(null)
        if (!ValueAnimator.areAnimatorsEnabled()) { fading = false; send(c); return }
        fading = true
        send(c, half, halves)
        main.postDelayed({ fading = false; send(c) }, 140)
    }

    // Half of a color over Kav's own line under it.
    private fun faint(color: Int) = color and 0xFFFFFF or (0x80 shl 24)
    private fun faint(b: Bitmap) = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888).also { Canvas(it).drawBitmap(b, 0f, 0f, Paint().apply { alpha = 0x80 }) }

    /** c: given while the map is still looked at; then the colors go the way they came. */
    fun hide(by: Any, c: Context? = null) {
        if (owner !== by) return
        owner = null
        main.removeCallbacksAndMessages(null); fading = false
        val seen = c != null && lines.isNotEmpty() && ValueAnimator.areAnimatorsEnabled()
        if (seen) {
            send(c!!, IntArray(lines.size) { if (lines[it].wide == EDGE) 0 else faint(lines[it].color) }, spots.map { it to faint(pin(c, it)) })
            lines = emptyList(); spots = emptyList()
            main.postDelayed(::gone, 140)
        } else gone()
    }

    private fun gone() {
        lines = emptyList(); spots = emptyList(); sentLines = 0; sentSpots = 0; pins.clear()
        map.clear()
    }

    private fun near(s: Spot, lat: Double, lon: Double, by: Double) = metres(s.lat, s.lon, lat, lon) < by

    // The color the way has now where a new line's middle is, for the change to begin from.
    private fun colorAt(l: Line): Int? {
        val i = l.way.size / 4 * 2
        var best = 80.0; var color: Int? = null
        for (o in lines) if (o.wide != EDGE) for (j in o.way.indices step 2) metres(l.way[i], l.way[i + 1], o.way[j], o.way[j + 1]).let { if (it < best) { best = it; color = o.color } }
        return color
    }

    // Kav's map has a later mark over those before it, in the order they were first put there.
    private fun send(c: Context, colors: IntArray = IntArray(lines.size) { lines[it].color }, marks: List<Pair<Spot, Bitmap>> = spots.map { it to pin(c, it) }) {
        lines.forEachIndexed { i, l -> map.line("way$i", "trip", l.way, colors[i], l.wide) }
        for (i in lines.size until sentLines) map.remove("way$i")
        marks.forEachIndexed { i, (s, b) -> map.marker("spot$i", "trip", s.lat, s.lon, 0, b) }
        for (i in marks.size until sentSpots) map.remove("spot$i")
        sentLines = lines.size; sentSpots = marks.size
    }

    private fun key(s: Spot) = "${if (s.song != null && covers.of(s.song) != null) s.song.cover else "${s.kind} ${s.color}"}|${look.light}"

    private fun pin(c: Context, s: Spot): Bitmap = pins.getOrPut(key(s)) { draw(c, s, s.color) }

    private fun draw(c: Context, s: Spot, color: Int): Bitmap {
        val u = look.dp(c, 1f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        fun on(wide: Float, high: Float, draw: Canvas.() -> Unit) = Bitmap.createBitmap((wide * u).roundToInt(), (high * u).roundToInt(), Bitmap.Config.ARGB_8888).also { Canvas(it).draw() }
        if (s.song != null) return on(30f, 30f) { cover(this, covers.of(s.song)?.picture, color, RectF(0f, 0f, 30 * u, 30 * u), 30 * u * .26f, 2 * u, look.color("surfaceRaised"), p, Path()) }
        // Kav's own pin (RouteMap.kt, pinIcon), its point in the middle of the picture.
        if (s.kind == Kind.PIN) return on(25.2f, 58.8f) {
            scale(.8f * u, .8f * u); translate(1.75f, 1.75f)
            val path = Path().apply { moveTo(0f, 14f); cubicTo(0f, 24.5f, 14f, 35f, 14f, 35f); cubicTo(14f, 35f, 28f, 24.5f, 28f, 14f); cubicTo(28f, 6.268f, 21.732f, 0f, 14f, 0f); cubicTo(6.268f, 0f, 0f, 6.268f, 0f, 14f); close() }
            p.style = Paint.Style.STROKE; p.strokeWidth = 3.5f; p.color = look.color("bg"); drawPath(path, p)
            p.style = Paint.Style.FILL; p.color = color; drawPath(path, p)
            p.color = -1; drawCircle(14f, 14f, 5f, p)
        }
        // A stop as Kav has it on its map (RouteMap.kt, boardingDots and tripStops). Kav's ring grows more than an icon does
        // where a tilted map is near, so the ground around this one reaches a little past it.
        return on(24f, 24f) {
            fun disc(r: Float) = drawCircle(width / 2f, height / 2f, r * u, p)
            fun ring(from: Float, wide: Float) { p.style = Paint.Style.STROKE; p.strokeWidth = wide * u; disc(from + wide / 2) }
            p.color = look.color("bg")
            when (s.kind) {
                Kind.START -> { disc(7f); p.color = look.color("text"); ring(5f, 2f) }
                Kind.CALL -> { disc(CALL); p.color = color; ring(3.5f, 2f) }
                // Kav's middle stays, with the arrow over it, which would be under anything drawn there.
                Kind.HERE -> { ring(7f, END - 7f); p.color = color; ring(7f, 2.5f) }
                else -> { disc(END); p.color = color; disc(3.5f); ring(7f, 2.5f) }
            }
        }
    }

    private fun length(way: DoubleArray) = (2 until way.size step 2).sumOf { metres(way[it - 2], way[it - 1], way[it], way[it + 1]) }

    private fun trim(way: DoubleArray, gap: Double): DoubleArray {
        var left = gap
        for (i in 2 until way.size step 2) {
            val d = metres(way[i - 2], way[i - 1], way[i], way[i + 1])
            if (d >= left) { val t = left / d; return doubleArrayOf(way[i - 2] + (way[i] - way[i - 2]) * t, way[i - 1] + (way[i + 1] - way[i - 1]) * t) + way.copyOfRange(i, way.size) }
            left -= d
        }
        return DoubleArray(0)
    }

    private companion object {
        // Meters a rider at a stop can seem to be from it, and dp: the line's edge, a ring and a small one with theirs.
        const val AT_STOP = 12.0; const val EDGE = 7f; const val END = 11.5f; const val CALL = 6.75f
    }
}
