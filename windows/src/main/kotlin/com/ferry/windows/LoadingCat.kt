package com.ferry.windows

import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.MouseInfo
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.AffineTransform
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin

/**
 * The cat on the start page, and Ferry's loading indicator.
 *
 * While something is loading it turns round and round, waking up as it goes; when that is done it
 * finishes its turn and is happy. The rest of the time it watches the mouse, likes to be stroked, hops
 * when clicked (and spins when clicked in mid-air), and falls asleep if nobody plays with it.
 *
 * The cat is text, but it is drawn as outlines so that it can move by fractions of a pixel. Everything
 * moves by elapsed time, in [advance], so a slow PC shows fewer frames rather than a slower cat.
 */
internal class LoadingCat(private val colour: Color) : JComponent() {

    private class Floating(val text: Shape, var x: Double, var y: Double, val drift: Double, var age: Double = 0.0)

    private val textFont = Font(if (isWindows) "Consolas" else Font.MONOSPACED, Font.BOLD, 17)
    private val cellWidth = getFontMetrics(textFont).charWidth('M').toDouble()
    private val lineHeight = getFontMetrics(textFont).height.toDouble()
    private val outlines = HashMap<String, Shape>()

    private val clock = Timer(AWAKE_MS) { tick() }
    private var lastTick = 0L
    private var time = 0.0

    private var loading = false
    private var sad = false
    /** In turns. A whole number is facing forwards. */
    private var turned = 0.0
    private var turnsThisLoad = 0.0
    private var turnSpeed = 0.0
    private var spinTo = 0.0

    private var lift = 0.0          // above the ground, in pixels
    private var climbing = 0.0        // pixels a second
    private var squash = 0.0          // 1 is flat; settles like a spring
    private var squashing = 0.0
    private var lookX = 0.0           // -1 to 1
    private var lookY = 0.0
    private var love = 0.0
    private var happyFor = 0.0
    private var aloneFor = 0.0
    private var nextBlink = 2.0
    private var nextHeart = 0.0
    private var side = 1
    private val floating = ArrayList<Floating>()

    private var stroke: java.awt.Point? = null

    internal val isAsleep get() = aloneFor > SLEEP_AFTER_S && !loading && !sad
    internal val isFacingForwards get() = turnSpeed == 0.0
    internal val isOnTheGround get() = lift == 0.0 && climbing == 0.0
    internal val isHappy get() = love > 0.25 || happyFor > 0

    init {
        alignmentX = CENTER_ALIGNMENT
        preferredSize = Dimension(220, 172)
        maximumSize = preferredSize
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = poke()
            override fun mouseMoved(e: MouseEvent) {
                stroke?.let { stroke(it.distance(e.point)) }
                stroke = e.point
            }
            override fun mouseDragged(e: MouseEvent) = mouseMoved(e)
            override fun mouseExited(e: MouseEvent) { stroke = null }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        // No work at all while the phone's screen is showing instead.
        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                lastTick = System.nanoTime()
                if (isShowing) clock.start() else clock.stop()
            }
        }
    }

    // ─── What happens to it ──────────────────────────────────────────────────

    /** True: start turning. False: finish the turn and be happy. */
    fun setLoading(now: Boolean) {
        sad = false
        if (now == loading) return
        loading = now
        attend()
        if (now) turnsThisLoad = 0.0 else spinTo = Math.ceil(turned + 0.15)
    }

    /** Something is wrong, such as having no network. */
    fun beSad() {
        if (loading) setLoading(false)
        sad = true
        happyFor = 0.0
    }

    /** Clicked: hop, or in mid-air, spin. */
    fun poke() {
        attend()
        if (isOnTheGround) {
            climbing = HOP
            say("mew!")
        } else if (!loading && turnSpeed == 0.0) {
            spinTo = turned + 1
            turnSpeed = 0.01
            say("wheee")
        }
    }

    /** The mouse moved this many pixels across it. */
    fun stroke(pixels: Double) {
        attend()
        love = (love + pixels / 400).coerceAtMost(1.0)
        if (love > 0.25 && time > nextHeart) {
            nextHeart = time + 0.28
            side = -side
            say("<3", side * (12 + Math.random() * 40) - cellWidth)
        }
    }

    private fun attend() {
        aloneFor = 0.0
        clock.delay = AWAKE_MS
    }

    /** Text that rises from above its head, [x] pixels to the right of the middle, and fades. */
    private fun say(text: String, x: Double = 2 * cellWidth) {
        floating += Floating(outline(text), x, -lift - 4.7 * lineHeight, (Math.random() - 0.5) * 14)
    }

    // ─── Time ────────────────────────────────────────────────────────────────

    private fun tick() {
        val now = System.nanoTime()
        val passed = (now - lastTick) / 1e9
        lastTick = now
        lookAtMouse()
        // After a pause, such as the PC sleeping, carry on rather than leap ahead.
        advance(passed.coerceIn(0.0, 0.1))
        repaint()
    }

    private fun lookAtMouse() {
        val pointer = runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull() ?: return
        SwingUtilities.convertPointFromScreen(pointer, this)
        val dx = pointer.x - width / 2.0
        val dy = pointer.y - getHeight() / 2.0
        val distance = hypot(dx, dy)
        targetX = if (distance < 1) 0.0 else dx / distance * (distance / 120).coerceAtMost(1.0)
        targetY = if (distance < 1) 0.0 else dy / distance * (distance / 120).coerceAtMost(1.0)
        if (abs(pointer.x - lastPointerX) + abs(pointer.y - lastPointerY) > 3 && distance < 300) attend()
        lastPointerX = pointer.x
        lastPointerY = pointer.y
    }
    private var targetX = 0.0
    private var targetY = 0.0
    private var lastPointerX = 0
    private var lastPointerY = 0

    /** Moves everything on by [seconds]. */
    internal fun advance(seconds: Double) {
        time += seconds
        aloneFor += seconds
        if (isAsleep) {
            clock.delay = ASLEEP_MS
            if (floating.isEmpty()) say("z")
        }

        turn(seconds)

        if (!isOnTheGround) {
            lift += climbing * seconds
            climbing -= GRAVITY * seconds
            if (lift <= 0) {
                squashing += -climbing / 60   // the harder it lands the flatter it gets
                lift = 0.0
                climbing = 0.0
            }
        }
        // A damped spring, in small steps so that it stays steady at any frame rate.
        repeat(4) {
            squashing += (-320 * squash - 16 * squashing) * seconds / 4
            squash = (squash + squashing * seconds / 4).coerceIn(-0.25, 0.35)
        }

        val follow = 1 - exp(-seconds * 9)
        lookX += (targetX - lookX) * follow
        lookY += (targetY - lookY) * follow
        love = (love - seconds * 0.18).coerceAtLeast(0.0)
        happyFor = (happyFor - seconds).coerceAtLeast(0.0)
        if (time > nextBlink + BLINK_S) nextBlink = time + 1.5 + Math.random() * 3.5

        floating.forEach { it.age += seconds; it.y -= 24 * seconds; it.x += it.drift * seconds }
        floating.removeIf { it.age > FLOAT_S }
    }

    private fun turn(seconds: Double) {
        if (loading) {
            turnSpeed += (TURN_SPEED - turnSpeed) * (1 - exp(-seconds * 6))
            turned += turnSpeed * seconds
            turnsThisLoad += turnSpeed * seconds
            return
        }
        if (turned >= spinTo) return
        // Slows as it comes round to face forwards, and stops exactly there.
        val left = spinTo - turned
        val wanted = (left * 5).coerceIn(0.12, TURN_SPEED * 1.3)
        turnSpeed += (wanted - turnSpeed) * (1 - exp(-seconds * 14))
        turned += turnSpeed * seconds
        if (turned >= spinTo) {
            turned = 0.0
            spinTo = 0.0
            turnSpeed = 0.0
            squashing += 2.5
            if (!sad) happyFor = HAPPY_S
        }
    }

    internal fun eyes(): String = when {
        loading -> EYES[turnsThisLoad.toInt().coerceAtMost(EYES.lastIndex)]
        sad -> "u.u"
        isAsleep -> "-.-"
        !isOnTheGround -> "^o^"
        love > 0.25 -> "^w^"
        happyFor > 0 -> "^.^"
        time > nextBlink -> "-.-"
        else -> "o.o"
    }

    // ─── Drawing ─────────────────────────────────────────────────────────────

    override fun paintComponent(graphics: Graphics) {
        val g = graphics.create() as Graphics2D
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
        g.color = colour
        // From here on, 0,0 is the middle of the cat's feet.
        g.translate(width / 2.0, getHeight() - 8.0)

        g.fade(1.0)
        floating.forEach {
            g.fade(1 - it.age / FLOAT_S)
            g.at(it.x, it.y) { fill(it.text) }
        }

        val breath = sin(time * if (isAsleep) 1.6 else 2.6) * 0.012
        val purr = if (love > 0.5) sin(time * 70) * 0.5 else 0.0
        val tall = 1 - squash + breath
        g.translate(purr, -lift)
        g.scale(1 / tall, tall)   // the same amount of cat, whatever its shape

        // Each pose melts into the next, sliding the way it is turning.
        val position = (turned % 1) * POSES.size
        val pose = position.toInt() % POSES.size
        val into = position - position.toInt()
        val blend = ((into - 0.55) / 0.45).coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
        val facing = position / POSES.size * 2 * PI
        drawPose(g, pose, 1 - blend, cos(facing) * into * SLIDE)
        if (blend > 0) drawPose(g, (pose + 1) % POSES.size, blend, cos(facing) * (into - 1) * SLIDE)
        g.dispose()
    }

    private fun drawPose(g: Graphics2D, pose: Int, strength: Double, slide: Double) {
        g.fade(strength)
        val lines = POSES[pose].lines()
        val left = -COLUMNS / 2.0 * cellWidth + slide
        lines.forEachIndexed { row, line ->
            val y = (row - lines.size + 1) * lineHeight
            if (pose != 0) {
                g.at(left, y) { fill(outline(line.replace(FACE, eyes()))) }
                return@forEachIndexed
            }
            // Facing forwards: the head leans, and the face moves within it, towards the mouse.
            val awake = if (isAsleep || loading) 0.0 else 1.0
            val lean = if (row < 2) lookX * 2.0 * awake else 0.0
            g.at(left + lean, y) { fill(outline(line.replace(FACE, "   "))) }
            if (FACE in line) {
                val x = left + line.indexOf(FACE) * cellWidth + lookX * 5 * awake
                g.at(x, y + lookY * 3 * awake) { fill(outline(eyes())) }
            }
        }
        if (pose == 0) {
            val eager = if (isHappy) 9.0 else if (isAsleep) 0.8 else 2.2
            val tail = AffineTransform.getTranslateInstance(left + 10.3 * cellWidth, -lineHeight * 0.6)
            tail.rotate(-0.75 + sin(time * eager) * if (isHappy) 0.5 else 0.25)
            g.fill(tail.createTransformedShape(outline("~~")))
        }
    }

    private fun outline(text: String): Shape = outlines.getOrPut(text) {
        val context = java.awt.font.FontRenderContext(null, true, true)
        // One character at a time, each in its own cell, or spaces and letters would not line up.
        java.awt.geom.Path2D.Double().apply {
            text.forEachIndexed { i, c ->
                append(textFont.createGlyphVector(context, c.toString()).getOutline((i * cellWidth).toFloat(), 0f), false)
            }
        }
    }

    private inline fun Graphics2D.at(x: Double, y: Double, draw: Graphics2D.() -> Unit) {
        val before = transform
        translate(x, y)
        draw()
        transform = before
    }

    private fun Graphics2D.fade(strength: Double) {
        composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, strength.coerceIn(0.0, 1.0).toFloat())
    }

    internal companion object {
        private const val AWAKE_MS = 15
        private const val ASLEEP_MS = 60
        private const val TURN_SPEED = 0.85      // turns a second
        private const val SLIDE = 9.0            // pixels
        private const val HOP = 210.0
        private const val GRAVITY = 900.0
        private const val HAPPY_S = 2.5
        private const val BLINK_S = 0.13
        private const val FLOAT_S = 1.6
        const val SLEEP_AFTER_S = 25.0

        const val COLUMNS = 11
        private const val FACE = "@.@"

        /** Asleep, then awake, then hopeful: one more step each time round. */
        private val EYES = listOf("-.-", "o.o", "O.O")

        private fun art(vararg lines: String) = lines.joinToString("\n") { it.padEnd(COLUMNS) }

        private val MIRROR = "/\\()<>".chunked(2).flatMap { listOf(it[0] to it[1], it[1] to it[0]) }.toMap()
        private fun mirrored(art: String) = art.lines().joinToString("\n") { line ->
            line.reversed().map { MIRROR[it] ?: it }.joinToString("")
        }

        private val FRONT = art("""   /\_/\ """, """  ( @.@ )""", """  /  v  \""", """ (  | |  )""", """  "-" "-" """)
        private val BEHIND = art("""   /\_/\ """, """  (     )""", """  /  ~  \""", """ (  (    )""", """  "-~"-" """)
        /** From facing half right, through its right side, to facing half away. */
        private val TURNING = listOf(
            art("""    /\_/\ """, """   (  @.@)""", """  /    v \""", """~(    | |)""", """  "--"-"-" """),
            art("""     /|_ """, """    (  o>""", """   /   |""", """~~(  | |""", """   "-"-" """),
            art("""    /\_/\ """, """   (     )""", """  / ~    \""", """ ( (     )""", """  "~-"--" """),
        )

        /** One full turn. */
        val POSES = listOf(FRONT) + TURNING + BEHIND + TURNING.reversed().map(::mirrored)
    }
}
