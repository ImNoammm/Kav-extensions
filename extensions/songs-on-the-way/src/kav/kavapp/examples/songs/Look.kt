package kav.kavapp.examples.songs

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kav.kavapp.api.Kav
import kotlin.math.roundToInt

// Kav's own look for views of this extension: its colors, sizes, type and motion, and the few pieces drawn here.
class Look(val kav: Kav) {
    private val ui = kav.ui()
    val he get() = kav.locale() == "he"
    fun words(en: String, he: String) = if (this.he) he else en
    fun color(name: String) = ui.color(name)
    val light get() = Color.luminance(color("bg")) > .5f
    // What a song's color has to be read on: the map's ground, which Kav keeps around the way as an edge, and in the dark
    // looks its streets as well, where a light line has room for both.
    val grounds get() = if (light) intArrayOf(color("bg")) else intArrayOf(color("bg"), color("surface3"))
    /** Kav's accent as its map has it, darker on a light one until it can be seen there (Theme.kt, readable). */
    val accent: Int get() {
        val c = color("accent"); val bg = color("bg")
        return if (!light) c else (0..18).map { mix(c, Color.BLACK, it * .05f) }.let { l -> l.firstOrNull { contrast(it, bg) >= 4.5 } ?: l.last() }
    }
    fun dp(c: Context, v: Float) = v * c.resources.displayMetrics.density
    /** The rider's text is so big that what stands side by side has to stand one under another. */
    fun big(c: Context) = c.resources.configuration.fontScale >= 1.3f
    fun gap(c: Context, name: String) = dp(c, ui.dp(name)).roundToInt()

    private val faces = HashMap<Int, Typeface>()
    // Kav's own font: from Kav where it gives it, else the one Kav is drawn in when it has no theme's.
    private fun face(c: Context, weight: Int) = faces.getOrPut(weight) {
        try { ui.typeface(c, weight) } catch (e: LinkageError) {
            val base = runCatching { c.resources.getFont(c.resources.getIdentifier("open_sans", "font", c.packageName)) }.getOrDefault(Typeface.DEFAULT)
            if (Build.VERSION.SDK_INT >= 28) Typeface.create(base, weight, false) else if (weight >= 600) Typeface.create(base, Typeface.BOLD) else base
        }
    }

    fun text(c: Context, style: String, weight: Int, color: String = "text", lines: Int = 1) = TextView(c).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, ui.textSize(style))
        typeface = face(c, weight)
        fontFeatureSettings = "tnum"
        includeFontPadding = false
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        tag = color
        setTextColor(color(color))
    }

    fun row(c: Context) = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; layoutDirection = if (he) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR }
    fun column(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; layoutDirection = if (he) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR }

    /** Every text in a view in its color of Kav's look now. */
    fun paint(v: View) {
        (v as? TextView)?.let { t -> (t.tag as? String)?.let { color(it).let { c -> if (t.currentTextColor != c) t.setTextColor(c) } } }
        if (v is ViewGroup) for (i in 0 until v.childCount) paint(v.getChildAt(i))
    }

    /** "4 songs"; "5+ songs" when the list known ends before the trip does. */
    fun count(songs: List<Span>, more: Boolean): String {
        val n = songs.size
        val plus = if (more) "+" else ""
        if (songs.all { it.song.episode }) return if (n == 1 && !more) words("1 episode", "פרק אחד") else words("$n$plus episodes", "$n$plus פרקים")
        return if (n == 1 && !more) words("1 song", "שיר אחד") else words("$n$plus songs", "$n$plus שירים")
    }

    fun name(s: Song) = short(s.title).ifEmpty { words("Ad", "פרסומת") }
}

fun LinearLayout.put(v: View, w: Int = ViewGroup.LayoutParams.WRAP_CONTENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f, start: Int = 0, top: Int = 0): View {
    addView(v, LinearLayout.LayoutParams(w, h, weight).apply { marginStart = start; topMargin = top })
    return v
}

const val FILL = ViewGroup.LayoutParams.MATCH_PARENT

// Kav's spring for what opens in place (stiffness 500, no bounce) as a curve of the same length and shape.
val OPENS = PathInterpolator(.2f, .75f, .25f, 1f)

/** Words that change with a short fade, as Kav's own do; the first are simply there, and seconds that count simply go on. */
fun TextView.change(to: String) {
    val was = text.toString()
    val next = getTag(FADING) as? String
    if ((next ?: was) == to) return
    fun counts(a: String) = ':' in to && a.filterNot(Char::isDigit) == to.filterNot(Char::isDigit)
    // On its way out already: what it comes back with is the newest.
    if (next != null && counts(next)) { setTag(FADING, to); return }
    if (was.isEmpty() || !isShown || counts(was) || !ValueAnimator.areAnimatorsEnabled()) { animate().cancel(); setTag(FADING, null); alpha = 1f; text = to; return }
    setTag(FADING, to)
    animate().alpha(0f).setDuration(90).withEndAction {
        text = getTag(FADING) as? String ?: to
        setTag(FADING, null)
        animate().alpha(1f).setDuration(150)
    }
}
private const val FADING = 0x7f000000 + 0xF4D

/** What comes and goes in place: it opens and closes in height with a fade. */
class Unfold(c: Context, private val child: View) : ViewGroup(c) {
    private var share = 0f
    private var goal = 0f
    private var move: ValueAnimator? = null

    init { addView(child); child.alpha = 0f; child.visibility = INVISIBLE }

    /** moves: whether it's seen to; what was there from the start simply is. then: done once it's closed. */
    fun show(on: Boolean, moves: Boolean = isLaidOut, then: () -> Unit = {}) {
        val to = if (on) 1f else 0f
        if (goal == to) return
        goal = to
        move?.cancel()
        if (!moves) { set(to); if (!on) then(); return }
        move = ValueAnimator.ofFloat(share, to).apply {
            duration = 260; interpolator = OPENS
            addUpdateListener { set(it.animatedValue as Float); if (goal == 0f && share == 0f) then() }
            start()
        }
    }

    private fun set(v: Float) { share = v; child.alpha = v; child.visibility = if (v > 0f || goal > 0f) VISIBLE else INVISIBLE; requestLayout() }

    override fun onMeasure(w: Int, h: Int) {
        child.measure(w, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        setMeasuredDimension(MeasureSpec.getSize(w), (child.measuredHeight * share).roundToInt())
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = child.layout(0, 0, child.measuredWidth, child.measuredHeight)
    override fun dispatchDraw(canvas: Canvas) { canvas.clipRect(0, 0, width, height); super.dispatchDraw(canvas) }
}

private fun mirrored(v: View) = v.layoutDirection == View.LAYOUT_DIRECTION_RTL

/** The covers of the first songs, each a little over the one after it. A song that's over leaves them, the rest move up, and the next one comes out from under them. */
private class Pile(c: Context, private val look: Look, private val side: Int) : View(c) {
    private class One(val id: String, var at: Float, var alpha: Float) {
        var from = at; var to = at; var was = alpha; var goal = 1f
        val face = Face()
    }
    private var ones = emptyList<One>()
    private var turn = 1f
    private var move: ValueAnimator? = null
    private val box = RectF()

    fun set(songs: List<Song>, colors: IntArray, covers: Covers) {
        val there = ones.filter { it.goal > 0f }
        val pictures = songs.map { covers.of(it)?.picture }
        if (there.size == songs.size && songs.indices.all { there[it].id == songs[it].id && there[it].face.shows(pictures[it], colors[it]) }) return
        move?.cancel()
        for (o in ones) { o.from = o.at; o.was = o.alpha; o.face.begin() }
        var next = 0
        val now = songs.mapIndexed { i, s ->
            val k = (next until there.size).firstOrNull { there[it].id == s.id }
            val o = if (k != null) there[k].also { next = k + 1 } else One(s.id, i.toFloat(), 0f)
            o.apply { face.set(pictures[i], colors[i]); to = i.toFloat() }
        }
        for (o in ones) if (o !in now) { o.goal = 0f; o.to = o.at }
        ones = ones.filter { it !in now } + now
        requestLayout()
        if (there.isEmpty() || !isShown) { step(1f); return }
        move = ValueAnimator.ofFloat(0f, 1f).apply { duration = 280; interpolator = OPENS; addUpdateListener { step(it.animatedValue as Float) }; start() }
    }

    private fun step(t: Float) {
        turn = t
        for (o in ones) { o.at = o.from + (o.to - o.from) * t; o.alpha = o.was + (o.goal - o.was) * t; o.face.step(t) }
        if (t == 1f) { ones = ones.filter { it.goal > 0f }; requestLayout() }
        invalidate()
    }

    private val step get() = side * .7f
    // The gap a cover leaves around itself: none before the first, whose own edge is on the line of what's over it.
    private val edge get() = look.dp(context, 1.5f)
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(ones.maxOfOrNull { maxOf(it.from.takeIf { turn < 1f } ?: 0f, it.to) }?.let { (side + step * it - edge).roundToInt() } ?: 0, side)

    override fun onDraw(canvas: Canvas) {
        for (o in ones.sortedByDescending { it.at }) {
            // One that leaves gets a little smaller, one that comes grows to its size.
            val less = side * .12f * (1 - o.alpha)
            val x = if (mirrored(this)) width - side - o.at * step + edge else o.at * step - edge
            box.set(x + less, less, x + side - less, side - less)
            o.face.draw(canvas, box, side * .24f, edge, look.color("surface"), o.alpha)
        }
    }
}

/** The next three songs as their covers, and how many more come after them: "+7", with "…" when the list known ends before the trip does. */
class Stack(c: Context, private val look: Look, private val covers: Covers, side: Int, style: String, color: String = "text") : LinearLayout(c) {
    private val pile = Pile(c, look, side)
    private val rest = look.text(c, style, 500, color)

    init {
        gravity = Gravity.CENTER_VERTICAL
        layoutDirection = if (look.he) LAYOUT_DIRECTION_RTL else LAYOUT_DIRECTION_LTR
        put(pile); put(rest, start = look.gap(c, "gap2"))
        pile.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; rest.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    /** says: the same in words, for a screen reader. */
    fun set(songs: List<Span>, more: Boolean, says: String, colors: IntArray) = set(songs, after(songs.size - MOST, more), says, colors)

    /** beside: other words beside the covers than how many more come. */
    fun set(songs: List<Span>, beside: String, says: String, colors: IntArray) {
        pile.set(songs.take(MOST).map { it.song }, colors, covers)
        rest.change(beside)
        contentDescription = says
    }

    // The sign stays before the number in Hebrew too, and what says that it goes on comes after both.
    private fun after(n: Int, more: Boolean) = (if (n > 0) "‎+$n" else "") + if (more) "‎".takeIf { !look.he }.orEmpty() + (if (look.he) "‏" else "") + "…" else ""

    private companion object { const val MOST = 3 }
}

/** Views in one place, of which one is seen at a time; they fade from one to another. */
class Swap(c: Context, vararg of: View) : FrameLayout(c) {
    // Each in a frame of its own: words fade by themselves too as they change.
    private val views = of.map { v -> FrameLayout(c).also { it.addView(v, LayoutParams(FILL, LayoutParams.WRAP_CONTENT)) } }
    private var shown = -1
    init { for (v in views) { addView(v, LayoutParams(FILL, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL)); v.visibility = INVISIBLE; v.alpha = 0f } }

    fun show(i: Int) {
        if (i == shown) return
        val moves = shown >= 0 && isShown && ValueAnimator.areAnimatorsEnabled()
        shown = i
        for ((k, v) in views.withIndex()) {
            v.animate().cancel()
            when {
                !moves -> { v.alpha = if (k == i) 1f else 0f; v.visibility = if (k == i) VISIBLE else INVISIBLE }
                k == i -> { v.visibility = VISIBLE; v.animate().alpha(1f).setStartDelay(90).setDuration(150).withEndAction(null) }
                else -> v.animate().alpha(0f).setStartDelay(0).setDuration(90).withEndAction { v.visibility = INVISIBLE }
            }
        }
    }
}

/** A cover as a rounded square with an edge, or its song's color with a note on it while there's no picture. */
fun cover(canvas: Canvas, picture: Bitmap?, color: Int, box: RectF, corner: Float, edge: Float, edgeColor: Int, p: Paint, clip: Path, alpha: Float = 1f) {
    val a = (alpha * 255).roundToInt()
    if (edge > 0) { p.style = Paint.Style.FILL; p.color = edgeColor; p.alpha = a; canvas.drawRoundRect(box, corner, corner, p) }
    val inner = RectF(box).apply { inset(edge, edge) }
    val r = (corner - edge).coerceAtLeast(0f)
    canvas.save()
    clip.reset(); clip.addRoundRect(inner, r, r, Path.Direction.CW)
    p.color = if (color == 0) 0xFF8A8A93.toInt() else color; p.alpha = a
    // The color never under a picture: it would show through while that fades.
    if (picture != null) { canvas.clipPath(clip); canvas.drawBitmap(picture, null, inner, p) }
    else { canvas.drawPath(clip, p); p.color = if (Color.luminance(color) > .35f) 0xFF16161A.toInt() else Color.WHITE; p.alpha = a; note(canvas, inner, p) }
    canvas.restore()
    // A hair of an edge, or a white cover has none on a white card, nor a black one on a black one.
    p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f; p.color = 0x808080; p.alpha = (a * .35f).roundToInt()
    inner.inset(.75f, .75f); canvas.drawRoundRect(inner, r, r, p)
    p.style = Paint.Style.FILL
}

private fun note(canvas: Canvas, b: RectF, p: Paint) {
    val u = b.width() / 24f
    val x = b.left; val y = b.top
    canvas.drawOval(x + 7.2f * u, y + 13.6f * u, x + 12.2f * u, y + 18f * u, p)
    canvas.drawRect(x + 10.8f * u, y + 6f * u, x + 12.2f * u, y + 16f * u, p)
    canvas.drawRoundRect(x + 10.8f * u, y + 6f * u, x + 16.4f * u, y + 8.8f * u, .8f * u, .8f * u, p)
}

/** A cover's picture, and those it is still fading over: a new one begins on top of whatever is seen at that moment. */
class Face {
    private class Layer(val picture: Bitmap?, val color: Int, var alpha: Float) { var from = alpha }
    private val layers = ArrayList<Layer>()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clip = Path()

    fun shows(picture: Bitmap?, color: Int) = layers.lastOrNull()?.let { it.picture === picture && (picture != null || it.color == color) } == true
    fun set(picture: Bitmap?, color: Int) { if (!shows(picture, color)) layers += Layer(picture, color, if (layers.isEmpty()) 1f else 0f) }
    fun begin() { layers.lastOrNull()?.let { it.from = it.alpha } }
    fun step(t: Float) {
        val top = layers.lastOrNull() ?: return
        top.alpha = top.from + (1 - top.from) * t
        if (t == 1f) while (layers.size > 1) layers.removeAt(0)
    }
    fun draw(canvas: Canvas, box: RectF, corner: Float, edge: Float, edgeColor: Int, alpha: Float = 1f) {
        for (l in layers) cover(canvas, l.picture, l.color, box, corner, edge, edgeColor, p, clip, l.alpha * alpha)
    }
}

/** One cover that fades to the next. */
class Picture(c: Context, private val look: Look, private val corner: Float) : View(c) {
    private val face = Face()
    private var move: ValueAnimator? = null
    private val box = RectF()

    fun set(song: Song, color: Int, covers: Covers) {
        val b = covers.of(song)?.picture
        if (face.shows(b, color)) return
        move?.cancel()
        face.begin(); face.set(b, color)
        if (!isShown) { face.step(1f); invalidate(); return }
        move = ValueAnimator.ofFloat(0f, 1f).apply { duration = 220; addUpdateListener { face.step(it.animatedValue as Float); invalidate() }; start() }
    }

    override fun onDraw(canvas: Canvas) {
        box.set(0f, 0f, width.toFloat(), height.toFloat())
        face.draw(canvas, box, look.dp(context, corner), 0f, 0)
    }
}

/**
 * Kav's small turning arc, on what was tapped while it waits: it fades in and out, and turns only while it is drawn, so
 * never off screen. share: how much of it is seen.
 */
class Arc(private val on: View, private val look: Look) {
    var share = 0f
        private set
    private var goal = 0f
    private var move: ValueAnimator? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

    /** after: how long it waits before it shows, for what is mostly done sooner. */
    fun show(yes: Boolean, after: Long = 0) {
        val to = if (yes) 1f else 0f
        if (goal == to) return
        goal = to
        on.removeCallbacks(turn)
        if (yes && after > 0) on.postDelayed(turn, after) else turn.run()
    }
    private val turn = Runnable {
        move?.cancel()
        if (!on.isShown) { share = goal; on.invalidate() }
        else move = ValueAnimator.ofFloat(share, goal).apply { duration = 180; addUpdateListener { share = it.animatedValue as Float; on.invalidate() }; start() }
    }

    fun draw(canvas: Canvas, x: Float, y: Float, size: Float) {
        if (share <= 0f) return
        val w = look.dp(on.context, 2.5f); val r = (size - w) / 2
        val still = !ValueAnimator.areAnimatorsEnabled()
        p.strokeWidth = w
        p.color = look.color("fill"); p.alpha = (p.alpha * share).roundToInt(); canvas.drawCircle(x, y, r, p)
        p.color = look.color("textSecondary"); p.alpha = (p.alpha * share).roundToInt()
        canvas.drawArc(x - r, y - r, x + r, y + r, if (still) -90f else android.os.SystemClock.uptimeMillis() % 900 * .4f, 100f, false, p)
        if (!still) on.postInvalidateOnAnimation()
    }
}

/** An arc alone, beside what it's about. */
class Waits(c: Context, look: Look) : View(c) {
    private val arc = Arc(this, look)
    fun show(yes: Boolean) = arc.show(yes)
    override fun onDraw(canvas: Canvas) = arc.draw(canvas, width / 2f, height / 2f, minOf(width, height).toFloat())
}

/** The player's buttons, drawn as Material's rounded icons are: a play mark that becomes a pause and back, and skips. */
class Key(c: Context, private val look: Look, private val kind: Press) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND; style = Paint.Style.FILL_AND_STROKE }
    private val path = Path()
    private var pause = 0f
    private var goal = 0f
    private var move: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
        setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) animate().scaleX(.88f).scaleY(.88f).setDuration(90)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) animate().scaleX(1f).scaleY(1f).setDuration(160)
            false
        }
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Button"
            }
        }
    }

    fun on(playing: Boolean) {
        val to = if (playing) 1f else 0f
        if (goal == to) return
        goal = to
        move?.cancel()
        if (!isShown) { pause = to; invalidate(); return }
        move = ValueAnimator.ofFloat(pause, to).apply { duration = 180; interpolator = OPENS; addUpdateListener { pause = it.animatedValue as Float; invalidate() }; start() }
    }

    private val arc = Arc(this, look)
    /** Pressed, and Spotify hasn't said yet that it took it. Most of the time it has before this is seen. */
    fun waits(yes: Boolean) = arc.show(yes, 600)

    fun may(yes: Boolean) { if (isEnabled != yes) { isEnabled = yes; animate().alpha(if (yes) 1f else .3f).setDuration(150) } }

    override fun onDraw(canvas: Canvas) {
        arc.draw(canvas, width / 2f, height / 2f, look.dp(context, 38f))
        val u = look.dp(context, 24f) / 24f
        canvas.save()
        canvas.translate(width / 2f - 12 * u, height / 2f - 12 * u)
        canvas.scale(u, u)
        p.color = look.color("text")
        p.strokeWidth = 1.6f
        fun shape(vararg v: Float) { path.reset(); path.moveTo(v[0], v[1]); for (i in 2 until v.size step 2) path.lineTo(v[i], v[i + 1]); path.close(); canvas.drawPath(path, p) }
        fun m(a: Float, b: Float) = a + (b - a) * pause
        when (kind) {
            // Two halves of a triangle that become two bars.
            Press.PLAY, Press.PAUSE -> {
                shape(m(8.6f, 7.6f), m(6.4f, 6.2f), m(13f, 9.6f), m(9.15f, 6.2f), m(13f, 9.6f), m(14.85f, 17.8f), m(8.6f, 7.6f), m(17.6f, 17.8f))
                shape(m(13f, 14.4f), m(9.15f, 6.2f), m(17.6f, 16.4f), m(12f, 6.2f), m(17.6f, 16.4f), m(12f, 17.8f), m(13f, 14.4f), m(14.85f, 17.8f))
            }
            // A player's buttons point along the song, not along the text: the same way in Hebrew.
            Press.NEXT -> { shape(6.8f, 7.6f, 13.2f, 12f, 6.8f, 16.4f); shape(16.6f, 7f, 17.2f, 7f, 17.2f, 17f, 16.6f, 17f) }
            Press.BACK -> { shape(17.2f, 7.6f, 10.8f, 12f, 17.2f, 16.4f); shape(6.8f, 7f, 7.4f, 7f, 7.4f, 17f, 6.8f, 17f) }
        }
        canvas.restore()
    }
}

/** The mark at a row's end that says it opens something, or, while that is on its way, Kav's turning arc. */
class Chevron(c: Context, private val look: Look, private val color: String = "textTertiary") : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val arc = Arc(this, look)
    fun waits(yes: Boolean) = arc.show(yes)
    override fun onDraw(canvas: Canvas) {
        arc.draw(canvas, width / 2f, height / 2f, look.dp(context, 20f))
        val u = look.dp(context, 20f) / 24f
        canvas.save(); canvas.translate(width / 2f - 12 * u, height / 2f - 12 * u); canvas.scale(u, u)
        if (mirrored(this)) canvas.scale(-1f, 1f, 12f, 12f)
        p.color = look.color(color); p.alpha = (p.alpha * (1 - arc.share)).roundToInt(); p.strokeWidth = 2f
        canvas.drawPath(Path().apply { moveTo(9.7f, 7f); lineTo(14.6f, 12f); lineTo(9.7f, 17f) }, p)
        canvas.restore()
    }
}
