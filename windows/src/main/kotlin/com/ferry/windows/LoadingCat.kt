package com.ferry.windows

import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.swing.JComponent
import javax.swing.Timer

/**
 * Ferry's icon, which becomes a cat while something is loading. It turns round and round, waking up as
 * it goes, and when loading is done it finishes its turn and is happy about it for a moment.
 */
internal class LoadingCat(private val icon: BufferedImage?, private val colour: Color) : JComponent() {

    private enum class Mood { RESTING, LOADING, HAPPY }

    private var mood = Mood.RESTING
    private var done = false
    private var step = 0
    private val timer = Timer(FRAME_MS) { advance() }

    init {
        alignmentX = CENTER_ALIGNMENT
        preferredSize = Dimension(130, 112)
        maximumSize = preferredSize
    }

    /** True: start turning. False: finish the turn, be happy, then go back to the icon. */
    fun setLoading(loading: Boolean) {
        done = !loading
        if (loading && mood != Mood.LOADING) enter(Mood.LOADING)
    }

    /** Straight back to the icon, for when there is nothing to be happy about. */
    fun rest() = enter(Mood.RESTING)

    private fun enter(next: Mood) {
        mood = next
        step = 0
        if (next == Mood.RESTING) timer.stop() else timer.start()
        repaint()
    }

    private fun advance() {
        step++
        when {
            mood == Mood.LOADING && done && step % TURN.size == 0 -> enter(Mood.HAPPY)
            mood == Mood.HAPPY && step >= HAPPY_FRAMES -> enter(Mood.RESTING)
            else -> repaint()
        }
    }

    /** What to draw now; null for the icon. */
    internal fun art(): String? = when (mood) {
        Mood.RESTING -> null
        Mood.LOADING -> TURN[step % TURN.size].replace("@.@", EYES[(step / TURN.size).coerceAtMost(EYES.lastIndex)])
        Mood.HAPPY -> HAPPY[step / 3 % HAPPY.size]
    }

    override fun paintComponent(g: Graphics) {
        g as Graphics2D
        val art = art()
        if (art == null) {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            icon?.let { g.drawImage(it, (width - height) / 2, 0, height, height, null) }
            return
        }
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.font = Font(if (isWindows) "Consolas" else Font.MONOSPACED, Font.BOLD, 17)
        g.color = colour
        val lines = art.lines()
        val metrics = g.fontMetrics
        val left = (width - COLUMNS * metrics.charWidth('M')) / 2
        val top = (height - lines.size * metrics.height) / 2 + metrics.ascent
        lines.forEachIndexed { i, line -> g.drawString(line, left, top + i * metrics.height) }
    }

    internal companion object {
        private const val FRAME_MS = 130
        private const val HAPPY_FRAMES = 18
        const val COLUMNS = 11

        /** Asleep, then awake, then hopeful: one more step each time round. */
        private val EYES = listOf("-.-", "o.o", "O.O")

        private fun art(vararg lines: String) = lines.joinToString("\n") { it.padEnd(COLUMNS) }

        private fun mirrored(art: String) = art.lines().joinToString("\n") { line ->
            line.reversed().map { MIRROR[it] ?: it }.joinToString("")
        }
        private val MIRROR = "/\\()<>".let { pairs -> pairs.chunked(2).flatMap { listOf(it[0] to it[1], it[1] to it[0]) }.toMap() }

        private val FRONT = art("""   /\_/\ """, """  ( @.@ )""", """  /  v  \""", """ (  | |  )""", """  "-" "-" """)
        private val BEHIND = art("""   /\_/\ """, """  (     )""", """  /  ~  \""", """ (  (    )""", """  "-~"-" """)
        /** From facing half right, through its right side, to facing half away. */
        private val TURNING = listOf(
            art("""    /\_/\ """, """   (  @.@)""", """  /    v \""", """~(    | |)""", """  "--"-"-" """),
            art("""     /|_ """, """    (  o>""", """   /   |""", """~~(  | |""", """   "-"-" """),
            art("""    /\_/\ """, """   (     )""", """  / ~    \""", """ ( (     )""", """  "~-"--" """),
        )

        /** One full turn. */
        val TURN = listOf(FRONT) + TURNING + BEHIND + TURNING.reversed().map(::mirrored)

        val HAPPY = listOf(
            art("""   /\_/\  """, """  ( ^.^ )""", """  /  v  \ ~""", """ (  | |  )/""", """  "-" "-" """),
            art(""" * /\_/\ *""", """  ( ^w^ )""", """~ /  v  \""", """\(  | |  )""", """  "-" "-" """),
        )
    }
}
