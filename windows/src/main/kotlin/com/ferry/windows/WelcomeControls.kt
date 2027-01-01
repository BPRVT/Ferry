package com.ferry.windows

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import javax.swing.ButtonGroup
import javax.swing.JPanel
import javax.swing.JToggleButton

/** A row of choices of which exactly one is on, such as iPhone or Android. */
internal class Switch<T>(private val choices: List<Pair<T, String>>, font: Font, onChoice: (T) -> Unit) : JPanel(GridLayout(1, 0)) {

    private val buttons = choices.map { (value, label) -> Segment(label, font).apply { addActionListener { onChoice(value) } } }

    init {
        isOpaque = false
        alignmentX = CENTER_ALIGNMENT
        val group = ButtonGroup()
        buttons.forEach { group.add(it); add(it) }
        maximumSize = preferredSize
    }

    /** Shows [value] as chosen, without calling back. */
    fun select(value: T) { buttons[choices.indexOfFirst { it.first == value }].isSelected = true }

    override fun paintComponent(g: Graphics) {
        (g as Graphics2D).setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = TRACK
        g.fillRoundRect(0, 0, width, height, height, height)
    }

    private class Segment(label: String, font: Font) : JToggleButton(label) {
        init {
            this.font = font
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            val text = getFontMetrics(font)
            preferredSize = Dimension(text.stringWidth(label) + 44, text.height + 16)
        }

        override fun paintComponent(graphics: Graphics) {
            val g = graphics.create() as Graphics2D
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            if (isSelected) {
                g.color = MainWindow.ACCENT
                g.fillRoundRect(3, 3, width - 6, height - 6, height - 6, height - 6)
            }
            if (isFocusOwner && !isSelected || model.isRollover && !isSelected) {
                g.color = Color(0x3A3A3A)
                g.drawRoundRect(3, 3, width - 7, height - 7, height - 7, height - 7)
            }
            g.font = font
            g.color = if (isSelected) MainWindow.BACKGROUND else MainWindow.TEXT
            val metrics = g.fontMetrics
            g.drawString(text, (width - metrics.stringWidth(text)) / 2, (height - metrics.height) / 2 + metrics.ascent)
            g.dispose()
        }
    }

    private companion object { val TRACK = Color(0x232323) }
}

/** A QR code, drawn in whole screen pixels so that its edges stay sharp for the phone's camera. */
internal class QrCode(private val side: Int) : JPanel() {

    private var modules: com.google.zxing.common.BitMatrix? = null

    var text: String? = null
        set(value) {
            if (field == value) return
            field = value
            modules = value?.let {
                QRCodeWriter().encode(
                    it, BarcodeFormat.QR_CODE, 0, 0,
                    mapOf(EncodeHintType.MARGIN to QUIET_ZONE, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
                )
            }
            repaint()
        }

    init {
        preferredSize = Dimension(side, side)
        maximumSize = preferredSize
        minimumSize = preferredSize
        alignmentX = CENTER_ALIGNMENT
        isOpaque = false
        getAccessibleContext().accessibleName = "QR code to pair your Android phone"
    }

    override fun paintComponent(graphics: Graphics) {
        val matrix = modules ?: return
        val g = graphics.create() as Graphics2D
        val scale = g.transform.scaleX
        g.transform = AffineTransform.getTranslateInstance(Math.round(g.transform.translateX).toDouble(), Math.round(g.transform.translateY).toDouble())
        val pixels = (side * scale).toInt()
        g.color = Color.WHITE
        g.fillRect(0, 0, pixels, pixels)
        g.color = Color.BLACK
        val module = pixels / matrix.width
        val edge = (pixels - module * matrix.width) / 2
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            if (matrix[x, y]) g.fillRect(edge + x * module, edge + y * module, module, module)
        }
        g.dispose()
    }

    private companion object { const val QUIET_ZONE = 2 }
}
