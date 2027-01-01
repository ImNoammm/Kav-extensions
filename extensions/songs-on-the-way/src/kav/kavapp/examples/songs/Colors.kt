package kav.kavapp.examples.songs

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// A song's color out of its cover. Plain Kotlin, colors as 0xAARRGGBB. Lightness, chroma and hue are OKLab's, where equal
// steps look equal, so a color can be made lighter or darker and stay the cover's own.

private class Ok(val l: Double, val a: Double, val b: Double) {
    val c get() = hypot(a, b)
    val h get() = atan2(b, a)
    fun light(l: Double) = Ok(l, a, b)
    fun far(o: Ok) = sqrt((l - o.l).pow(2) + (a - o.a).pow(2) + (b - o.b).pow(2))
}

private fun linear(v: Int) = (v / 255.0).let { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }

private fun ok(c: Int): Ok {
    val r = linear(c shr 16 and 255); val g = linear(c shr 8 and 255); val b = linear(c and 255)
    val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
    val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
    val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
    return Ok(0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s, 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
        0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s)
}

// Its color on a screen, with less chroma when the screen has none that strong at that lightness.
private fun rgb(o: Ok): Int {
    for (k in 20 downTo 0) {
        val a = o.a * k / 20; val b = o.b * k / 20
        val l = (o.l + 0.3963377774 * a + 0.2158037573 * b).pow(3)
        val m = (o.l - 0.1055613458 * a - 0.0638541728 * b).pow(3)
        val s = (o.l - 0.0894841775 * a - 1.2914855480 * b).pow(3)
        val lin = doubleArrayOf(4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
            -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s, -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s)
        if (k > 0 && lin.any { it < -0.002 || it > 1.002 }) continue
        val v = lin.map { x -> x.coerceIn(0.0, 1.0).let { if (it <= 0.0031308) it * 12.92 else 1.055 * it.pow(1 / 2.4) - 0.055 } }
        return (255 shl 24) or ((v[0] * 255 + .5).toInt() shl 16) or ((v[1] * 255 + .5).toInt() shl 8) or (v[2] * 255 + .5).toInt()
    }
    return 0
}

fun contrast(a: Int, b: Int): Double {
    fun y(c: Int) = 0.2126 * linear(c shr 16 and 255) + 0.7152 * linear(c shr 8 and 255) + 0.0722 * linear(c and 255)
    val hi = maxOf(y(a), y(b)); val lo = minOf(y(a), y(b))
    return (hi + 0.05) / (lo + 0.05)
}

fun apart(a: Int, b: Int) = ok(a).far(ok(b))

/**
 * The colors a cover is remembered by, the strongest first: its pixels in twelve hues, each counted by how much of the
 * cover it takes and how strong it is there. A cover with next to no color gives one, its shade of gray, in which the
 * tint of an old photograph is still there.
 */
fun coverColors(pixels: IntArray): List<Int> {
    val n = 13
    val w = DoubleArray(n); val l = DoubleArray(n); val a = DoubleArray(n); val b = DoubleArray(n)
    for (p in pixels) {
        val o = ok(p)
        val i = if (o.c < 0.045) 12 else (((o.h + Math.PI) / (2 * Math.PI) * 12).toInt()) % 12
        val k = if (i == 12) 1e-6 else o.c * o.c
        w[i] += k; l[i] += o.l * k; a[i] += o.a * k; b[i] += o.b * k
    }
    // A few stray pixels of color aren't the cover's.
    val hues = (0 until 12).filter { w[it] > pixels.size * 0.00012 }.ifEmpty { listOf(12) }
    val best = hues.maxOf { w[it] }
    return hues.filter { w[it] > best * 0.2 }.sortedByDescending { w[it] }.take(4).map { rgb(Ok(l[it] / w[it], a[it] / w[it], b[it] / w[it])) }
}

// How far apart the colors of two songs in a row are at the least: told apart on a 4 dp line at a glance. And of two with one
// between them, which may play while the rider waits and have no way of its own.
const val APART = 0.15
const val NEAR = 0.1

// The least contrast with the map's ground: what Kav's own colors on it keep.
const val READS = 3.0

// How strong a color is on the map at the least, so that it isn't taken for a street. A cover without one stays quieter than
// the others, though never as gray as a street or the line Kav draws for a road not taken.
private const val STRONG = 0.16
private const val QUIET = 0.08
private const val GRAY = 0.045
// Less than this is no tint of an old photograph, only noise: such a cover is a slate blue, as is one that isn't here.
private const val TINT = 0.012
private const val SLATE = -1.75

/** What a cover without a color of its own begins from. */
private fun quiet(o: Ok) = if (o.c >= GRAY) o else (if (o.c >= TINT) o.h else SLATE).let { h -> Ok(o.l, QUIET * cos(h), QUIET * sin(h)) }

private fun turned(o: Ok, by: Double) = Ok(o.l, o.c * cos(o.h + by), o.c * sin(o.h + by))

/**
 * A cover's color as a line on the map: its own hue, strong, and as near its own lightness as reads on every ground. The
 * lightness may move to where the hue has more strength: a dark orange is a brown.
 */
fun readable(color: Int, light: Boolean, grounds: IntArray, by: Double = 0.0, turn: Double = 0.0, strong: Boolean = false): Int {
    val own = ok(color)
    val o = turned(quiet(own), turn)
    val want = if (own.c < GRAY && !strong) QUIET else maxOf(o.c, STRONG)
    val at = o.l.coerceIn(if (light) 0.54 else 0.7, if (light) 0.66 else 0.8) + by
    var best = 0; var most = -9.0
    for (step in if (light) 38..70 else 62..83) {
        val c = rgb(Ok(step / 100.0, o.a / o.c * want, o.b / o.c * want))
        if (grounds.any { contrast(c, it) < READS }) continue
        val worth = minOf(ok(c).c, want) - (if (by == 0.0) 0.25 else 0.8) * abs(step / 100.0 - at)
        if (worth > most) { most = worth; best = c }
    }
    return if (best != 0) best else if (light) 0xFF1D1D21.toInt() else 0xFFF4F4F6.toInt()
}

/**
 * The colors of a list of songs in order, each its cover's own as far as it can be told from the songs before it. A song's
 * color comes only from its cover and the ones before, so it's the same in every view and stays while the list moves on.
 */
class Colors {
    private var list = emptyList<Song>()
    private var given = IntArray(0)
    // The colors of the last two songs that left the front of the list: the first one goes on being told from them.
    private var gone = IntArray(2)
    private var look = 0
    private val made = HashMap<List<Any>, Int>()

    /** The first n songs' colors. More than there are: the last one again and again. */
    fun of(songs: List<Song>, n: Int, light: Boolean, grounds: IntArray, cover: (Song) -> List<Int>?): IntArray {
        if (n <= 0 || songs.isEmpty()) return IntArray(0)
        (grounds.contentHashCode() * 2 + if (light) 1 else 0).let { if (it != look) { look = it; made.clear(); gone = IntArray(2) } }
        if (songs !== list) {
            // The same list moved on when more than one song of it goes on: any other list can hold one song of this.
            val left = list.indices.firstOrNull { k -> (k == 0 || minOf(list.size - k, songs.size) > 1) && (k until minOf(list.size, k + songs.size)).all { list[it].id == songs[it - k].id } }
            gone = if (left == null) IntArray(2) else if (left == 0) gone else IntArray(2) { given.getOrElse(left - 1 - it) { 0 } }
            list = songs
        }
        val out = IntArray(n)
        for (i in 0 until n) {
            val last = if (i > 0) out[i - 1] else gone[0]
            // A song that repeats goes back and forth between two.
            val before = if (i >= songs.size) 0 else if (i > 1) out[i - 2] else gone[1 - i]
            out[i] = pick(cover(songs[minOf(i, songs.size - 1)]) ?: NONE, last, before, light, grounds)
        }
        if (n >= given.size) given = out
        return out
    }

    private fun pick(from: List<Int>, last: Int, before: Int, light: Boolean, grounds: IntArray): Int = made.getOrPut(listOf(from, last, before)) {
        fun off(c: Int, o: Int) = if (o == 0) 9.0 else apart(c, o)
        val tries = from.asSequence().map { readable(it, light, grounds) } + WAYS.asSequence().map { (turn, by, strong) -> readable(from[0], light, grounds, by, turn, strong) }
        var most = 0; var far = -1.0
        // The nearest to its own that is told from both, else from the last one.
        for (c in tries) {
            if (off(c, last) >= APART && off(c, before) >= NEAR) return@getOrPut c
            (minOf(off(c, last), APART) + minOf(off(c, before), NEAR) * .1).let { if (it > far) { far = it; most = c } }
        }
        most
    }

    private companion object {
        val NONE = listOf(0xFF8A8A8A.toInt())
        // Away from a color in small steps, the least first: a little lighter or darker, a little around, both, then farther.
        val WAYS = (0..6).flatMap { t -> listOf(0.0, .08, -.08, .14, -.14).flatMap { by -> (if (t == 0) listOf(0.0) else listOf(t * .4, -t * .4)).map { Triple(it, by, false) } } }
            .sortedBy { (t, by, _) -> abs(t) + abs(by) * 4 } + (0..15).map { Triple(it * .4, 0.0, true) }
    }
}

/** Partway from one color to another. */
fun mix(a: Int, b: Int, t: Float): Int {
    fun ch(s: Int) = ((a ushr s and 255) + ((b ushr s and 255) - (a ushr s and 255)) * t + .5f).toInt() shl s
    return ch(24) or ch(16) or ch(8) or ch(0)
}
