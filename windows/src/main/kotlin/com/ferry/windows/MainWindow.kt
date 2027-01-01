package com.ferry.windows

import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.AffineTransform
import javax.imageio.ImageIO
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

/**
 * The one window: a short "how to connect" page, which becomes the phone's screen while mirroring.
 *
 * All sizes that concern the video are in real screen pixels, not Java's scaled ones, so that on a
 * laptop set to 125% or 150% the picture is still mapped pixel for pixel.
 */
class MainWindow(private val surface: VideoSurface) : JFrame("Ferry") {

    /** Supplied by the app; F12. */
    var toggleDebug: () -> Unit = {}

    /** Supplied by the app; S. */
    var toggleStretch: () -> Unit = {}

    /** Supplied by the app; opened by the Options button and by right-clicking the picture. */
    var showOptions: (Component, Int, Int) -> Unit = { _, _, _ -> }

    /** Supplied by the app; the iPhone/Android switch on the start page. */
    var chooseSource: (Source) -> Unit = {}

    private val cards = CardLayout()
    private val content = JPanel(cards)
    private val status = text("Starting…", 15, Font.BOLD, ACCENT)
    private val instructions = text("", 15, Font.PLAIN, TEXT)
    private val cat = LoadingCat(ACCENT)
    private val sourceSwitch = Switch(Source.entries.map { it to it.label }, font(14, Font.BOLD)) { chooseSource(it) }
    private val qrCode = QrCode(QR_SIDE)
    private val actions = JPanel()
    private var shownActions: List<String> = emptyList()
    /** The start page's size, which grows a little when it holds a QR code or buttons. */
    private var welcomeSize = WELCOME_SIZE
    private val video = VideoPanel()

    private var videoWidth = 0
    private var videoHeight = 0
    val isMirroring: Boolean get() = videoWidth > 0

    /** Where the window was before fullscreen; null when not fullscreen. */
    private var windowedBounds: Rectangle? = null
    val isFullScreen: Boolean get() = windowedBounds != null

    /** Live details drawn over whatever the window shows, or null for none. */
    var debugText: String? = null
        set(value) {
            field = value
            debugPanel.isVisible = value != null
            debugPanel.repaint()
        }

    /** Lies over the whole window but takes no clicks. */
    private val debugPanel = object : JComponent() {
        override fun contains(x: Int, y: Int) = false
        override fun paintComponent(g: Graphics) {
            val lines = debugText?.lines() ?: return
            (g as Graphics2D).setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.font = Font(Font.MONOSPACED, Font.PLAIN, 12)
            val metrics = g.fontMetrics
            g.color = Color(0, 0, 0, 190)
            g.fillRect(6, 6, lines.maxOf(metrics::stringWidth) + 16, lines.size * metrics.height + 12)
            g.color = ACCENT
            lines.forEachIndexed { i, line -> g.drawString(line, 14, 12 + metrics.ascent + i * metrics.height) }
        }
    }

    init {
        glassPane = debugPanel
        iconImages = listOfNotNull(ICON)
        content.background = BACKGROUND
        content.add(welcomePage(), WELCOME)
        content.add(video, VIDEO)
        contentPane = content
        minimumSize = Dimension(240, 240)
        pack()
        setLocationRelativeTo(null)

        surface.onFrame = { video.repaint() }
        surface.onSizeChanged = { width, height -> SwingUtilities.invokeLater { showVideo(width, height) } }

        key(KeyEvent.VK_F11) { toggleFullScreen() }
        key(KeyEvent.VK_F) { toggleFullScreen() }
        key(KeyEvent.VK_ESCAPE) { if (isFullScreen) toggleFullScreen() }
        key(KeyEvent.VK_1) { actualSize() }
        key(KeyEvent.VK_S) { toggleStretch() }
        key(KeyEvent.VK_F12) { toggleDebug() }
    }

    /** What the start page shows. */
    class Welcome(
        val source: Source,
        val status: String,
        /** HTML. */
        val instructions: String,
        /** Null if something is wrong. */
        val loading: Boolean? = null,
        /** What a QR code beside the cat should say. */
        val qrText: String? = null,
        /** Buttons, the first being what Enter does. */
        val actions: List<Pair<String, () -> Unit>> = emptyList(),
    )

    fun show(page: Welcome) {
        sourceSwitch.select(page.source)
        status.text = page.status
        if (page.loading == null) cat.beSad() else cat.setLoading(page.loading)
        instructions.text = "<html><div style='text-align:center'>${page.instructions}</div></html>"
        qrCode.text = page.qrText
        qrCode.isVisible = page.qrText != null
        showActions(page.actions)
        val wanted = Dimension(
            if (page.qrText != null) WIDE_WELCOME else WELCOME_SIZE.width,
            WELCOME_SIZE.height + if (page.source == Source.ANDROID) ANDROID_EXTRA_HEIGHT else 0,
        )
        if (wanted == welcomeSize) return
        welcomeSize = wanted
        if (!isMirroring && !isFullScreen && extendedState and MAXIMIZED_BOTH == 0) resizeAroundCentre(wanted.width, wanted.height)
    }

    private fun showActions(wanted: List<Pair<String, () -> Unit>>) {
        // Left alone when unchanged, as a phone appearing elsewhere must not take a button from under the mouse.
        if (wanted.map { it.first } == shownActions) return
        shownActions = wanted.map { it.first }
        actions.removeAll()
        rootPane.defaultButton = null
        wanted.forEachIndexed { i, (label, action) ->
            val button = JButton(label).apply {
                alignmentX = CENTER_ALIGNMENT
                font = font(if (i == 0) 15 else 13, if (i == 0) Font.BOLD else Font.PLAIN)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                addActionListener { action() }
            }
            if (i == 0) rootPane.defaultButton = button
            actions.add(button)
            actions.add(Box.createVerticalStrut(8))
        }
        actions.isVisible = wanted.isNotEmpty()
        actions.revalidate()
        actions.repaint()
    }

    /**
     * Whether a phone is connected. Pictures are shown only while one is: the decoder can still
     * deliver a last frame just after the phone has gone, which would otherwise leave it on screen.
     */
    var isConnected = false
        set(value) {
            field = value
            if (value) surface.videoSize?.let { (width, height) -> showVideo(width, height) } else showWelcome()
        }

    /** Back to the welcome page. */
    fun showWelcome() {
        surface.clear()
        cards.show(content, WELCOME)
        if (!isMirroring) return
        videoWidth = 0
        videoHeight = 0
        if (isFullScreen) toggleFullScreen()
        title = "Ferry"
        if (extendedState and MAXIMIZED_BOTH == 0) resizeAroundCentre(welcomeSize.width, welcomeSize.height)
    }

    /** A picture of this size is arriving: show it and give the window its shape. */
    private fun showVideo(width: Int, height: Int) {
        if (!isConnected || (width == videoWidth && height == videoHeight)) return
        val scale = if (isMirroring) video.scaleFor(videoWidth, videoHeight) else 1.0
        videoWidth = width
        videoHeight = height
        title = "Ferry – mirroring"
        cards.show(content, VIDEO)
        shapeWindow(scale)
    }

    /** One video pixel to one screen pixel, or as large as fits if the screen is too small for that. */
    fun actualSize() {
        if (!isMirroring) return
        if (isFullScreen) toggleFullScreen()
        extendedState = NORMAL
        shapeWindow(1.0)
    }

    private fun shapeWindow(scale: Double) {
        if (isFullScreen || extendedState and MAXIMIZED_BOTH != 0) return
        val display = displayScale()
        val available = usableScreen()
        val maxWidth = ((available.width - insets.left - insets.right) * display).toInt()
        val maxHeight = ((available.height - insets.top - insets.bottom) * display).toInt()
        val (width, height) = VideoSurface.fit(
            videoWidth, videoHeight,
            minOf(maxWidth, Math.round(videoWidth * scale).toInt()),
            minOf(maxHeight, Math.round(videoHeight * scale).toInt()),
        )
        // Rounded up: a spare half pixel is an invisible black edge, a missing one means rescaling.
        resizeAroundCentre(Math.ceil(width / display).toInt(), Math.ceil(height / display).toInt())
    }

    /** Resizes the area inside the title bar and borders, keeping the window centred and on screen. */
    private fun resizeAroundCentre(contentWidth: Int, contentHeight: Int) {
        val available = usableScreen()
        val newWidth = (contentWidth + insets.left + insets.right).coerceAtMost(available.width)
        val newHeight = (contentHeight + insets.top + insets.bottom).coerceAtMost(available.height)
        val newX = (x + (width - newWidth) / 2).coerceIn(available.x, available.x + available.width - newWidth)
        val newY = (y + (height - newHeight) / 2).coerceIn(available.y, available.y + available.height - newHeight)
        setBounds(newX, newY, newWidth, newHeight)
        validate()
    }

    fun toggleFullScreen() {
        if (!isMirroring && !isFullScreen) return
        val back = windowedBounds
        // Java can only add or remove the title bar while the window is closed.
        dispose()
        if (back == null) {
            windowedBounds = bounds
            isUndecorated = true
            bounds = graphicsConfiguration.bounds
        } else {
            windowedBounds = null
            isUndecorated = false
            bounds = back
        }
        isVisible = true
        toFront()
        // The phone may have been turned while fullscreen, leaving the old window shape wrong.
        if (back != null && isMirroring) shapeWindow(video.scaleFor(videoWidth, videoHeight))
    }

    private fun displayScale(): Double = graphicsConfiguration.defaultTransform.scaleX

    private fun usableScreen(): Rectangle {
        val screen = graphicsConfiguration.bounds
        val taskbar: Insets = Toolkit.getDefaultToolkit().getScreenInsets(graphicsConfiguration)
        return Rectangle(
            screen.x + taskbar.left, screen.y + taskbar.top,
            screen.width - taskbar.left - taskbar.right, screen.height - taskbar.top - taskbar.bottom,
        )
    }

    private fun key(code: Int, action: () -> Unit) {
        val id = "key$code"
        rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(code, 0), id)
        rootPane.actionMap.put(id, object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) = action()
        })
    }

    private inner class VideoPanel : JPanel() {
        init {
            background = Color.BLACK
            isOpaque = true
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) = updateBounds()
            })
            addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = menu(e)
                override fun mouseReleased(e: MouseEvent) = menu(e)
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) toggleFullScreen()
                }
                private fun menu(e: MouseEvent) { if (e.isPopupTrigger) showOptions(e.component, e.x, e.y) }
            })
        }

        private fun pixelWidth() = (width * displayScale()).toInt()
        private fun pixelHeight() = (height * displayScale()).toInt()
        private fun updateBounds() = surface.setBounds(pixelWidth(), pixelHeight())

        /** How large a video of this size is being shown, 1.0 being actual size. */
        fun scaleFor(videoWidth: Int, videoHeight: Int): Double =
            VideoSurface.fit(videoWidth, videoHeight, pixelWidth(), pixelHeight()).first.toDouble() / videoWidth

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            updateBounds()   // also covers dragging the window to a screen with a different scale
            val g2 = g.create() as Graphics2D
            val current = g2.transform
            g2.transform = AffineTransform.getTranslateInstance(
                Math.round(current.translateX).toDouble(), Math.round(current.translateY).toDouble()
            )
            surface.draw(g2, pixelWidth(), pixelHeight())
            g2.dispose()
        }
    }

    private fun welcomePage(): JPanel {
        val page = JPanel()
        page.layout = BoxLayout(page, BoxLayout.Y_AXIS)
        page.background = BACKGROUND
        page.border = BorderFactory.createEmptyBorder(28, 28, 28, 28)
        page.preferredSize = WELCOME_SIZE
        val options = JButton("Options").apply {
            alignmentX = CENTER_ALIGNMENT
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addActionListener { showOptions(this, 0, height) }
        }
        // Side by side and centred; whichever is hidden takes no room.
        val picture = JPanel(GridBagLayout()).apply {
            isOpaque = false
            alignmentX = CENTER_ALIGNMENT
            cat.minimumSize = cat.preferredSize
            qrCode.isVisible = false
            add(cat)
            add(qrCode)
        }
        actions.layout = BoxLayout(actions, BoxLayout.Y_AXIS)
        actions.isOpaque = false
        actions.alignmentX = CENTER_ALIGNMENT
        actions.isVisible = false
        page.add(sourceSwitch)
        page.add(Box.createVerticalGlue())
        page.add(picture)
        page.add(Box.createVerticalStrut(18))
        page.add(status)
        page.add(Box.createVerticalStrut(14))
        page.add(instructions)
        page.add(Box.createVerticalStrut(18))
        page.add(actions)
        page.add(Box.createVerticalStrut(6))
        page.add(options)
        page.add(Box.createVerticalGlue())
        return page
    }

    private fun text(value: String, size: Int, style: Int, colour: Color) = JLabel(value).apply {
        font = font(size, style)
        foreground = colour
        alignmentX = CENTER_ALIGNMENT
        horizontalAlignment = JLabel.CENTER
    }

    private fun font(size: Int, style: Int) = Font(if (isWindows) "Segoe UI" else Font.SANS_SERIF, style, size)

    internal companion object {
        private const val WELCOME = "welcome"
        private const val VIDEO = "video"
        private val WELCOME_SIZE = Dimension(460, 440)
        private const val WIDE_WELCOME = 540
        private const val ANDROID_EXTRA_HEIGHT = 110
        private const val QR_SIDE = 190
        val BACKGROUND = Color(0x0B0B0B)
        val TEXT = Color(0xE8E8E8)
        val ACCENT = Color(0x00E5A0)   // the green in Ferry's icon
        private val ICON = MainWindow::class.java.getResource("/ferry-icon.png")?.let { ImageIO.read(it) }
    }
}
