package com.vapk.desktop

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridLayout
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.ScrollPaneConstants
import javax.swing.border.EmptyBorder
import javax.swing.border.LineBorder

object Ui {
    val BG = Color(0x10, 0x14, 0x18)
    val SIDEBAR = Color(0x0B, 0x11, 0x17)
    val CARD = Color(0x1D, 0x27, 0x32)
    val FIELD = Color(0x0F, 0x17, 0x20)
    val TEXT = Color(0xF2, 0xF5, 0xF8)
    val MUTED = Color(0xAA, 0xB6, 0xC3)
    val ACCENT = Color(0x5B, 0x8D, 0xEF)
    val GREEN = Color(0x7A, 0xDF, 0xA0)
    val DANGER = Color(0xE0, 0x6C, 0x75)
    val BORDER = Color(0x33, 0x41, 0x55)

    fun font(size: Int, bold: Boolean = false): Font =
        Font("Microsoft YaHei UI", if (bold) Font.BOLD else Font.PLAIN, size)

    fun label(text: String, size: Int = 14, color: Color = TEXT, bold: Boolean = false): JLabel = JLabel(text).apply {
        font = Ui.font(size, bold)
        foreground = color
        border = EmptyBorder(3, 0, 3, 0)
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun hint(text: String): JLabel = label(text, 12, MUTED).apply {
        border = EmptyBorder(2, 0, 6, 0)
    }

    fun panel(layout: java.awt.LayoutManager): JPanel = JPanel(layout).apply {
        isOpaque = true
        background = BG
    }

    fun panel(): JPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = true
        background = BG
    }

    fun card(): JPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = true
        background = CARD
        border = BorderFactory.createCompoundBorder(LineBorder(BORDER, 1, true), EmptyBorder(14, 16, 14, 16))
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun button(
        text: String,
        primary: Boolean = false,
        alignLeft: Boolean = false,
        onClick: () -> Unit,
    ): JButton = JButton(text).apply {
        font = Ui.font(14, primary)
        foreground = if (primary) Color.WHITE else TEXT
        background = if (primary) ACCENT else CARD
        isOpaque = true
        isContentAreaFilled = true
        isBorderPainted = true
        border = BorderFactory.createCompoundBorder(LineBorder(if (primary) ACCENT else BORDER, 1, true), EmptyBorder(8, 14, 8, 14))
        isFocusPainted = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        horizontalAlignment = if (alignLeft) JButton.LEFT else JButton.CENTER
        alignmentX = Component.LEFT_ALIGNMENT
        addActionListener { onClick() }
    }

    /** Larger read-only/clickable card for the node list; HTML provides title + detail lines. */
    fun nodeCard(html: String, onClick: (() -> Unit)? = null): JButton =
        JButton(html).apply {
            font = Ui.font(14)
            foreground = TEXT
            background = CARD
            isOpaque = true
            isContentAreaFilled = true
            isBorderPainted = true
            border = BorderFactory.createCompoundBorder(
                LineBorder(if (onClick != null) BORDER else Color(0x2A, 0x36, 0x45), 1, true),
                EmptyBorder(10, 14, 10, 14),
            )
            isFocusPainted = false
            horizontalAlignment = JButton.LEFT
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 92)
            preferredSize = Dimension(0, 92)
            if (onClick != null) {
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                addActionListener { onClick() }
            } else {
                isFocusable = false
                cursor = Cursor.getDefaultCursor()
            }
        }

    fun fullButton(text: String, primary: Boolean = false, onClick: () -> Unit): JButton =
        button(text, primary, true, onClick).apply {
            maximumSize = Dimension(Int.MAX_VALUE, 46)
            preferredSize = Dimension(0, 46)
        }

    fun smallButton(text: String, onClick: () -> Unit): JButton =
        button(text, false, false, onClick).apply {
            font = Ui.font(12)
            border = BorderFactory.createCompoundBorder(LineBorder(BORDER, 1, true), EmptyBorder(5, 10, 5, 10))
        }

    fun field(text: String = "", numeric: Boolean = false): JTextField = JTextField(text).apply {
        font = Ui.font(14)
        foreground = TEXT
        caretColor = TEXT
        background = FIELD
        border = BorderFactory.createCompoundBorder(LineBorder(BORDER, 1), EmptyBorder(6, 8, 6, 8))
        maximumSize = Dimension(Int.MAX_VALUE, 34)
        if (numeric) {
            // Keep free text input; values are validated on save.
        }
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun textArea(hintText: String): JTextArea = JTextArea(hintText).apply {
        font = Ui.font(12)
        foreground = MUTED
        background = BG
        isEditable = false
        isFocusable = false
        lineWrap = true
        wrapStyleWord = true
        border = EmptyBorder(2, 0, 6, 0)
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun toggle(text: String, selected: Boolean, onClick: (Boolean) -> Unit): JToggleButton =
        JToggleButton(text, selected).apply {
            font = Ui.font(14)
            foreground = TEXT
            background = CARD
            isOpaque = true
            isContentAreaFilled = true
            border = BorderFactory.createCompoundBorder(LineBorder(BORDER, 1, true), EmptyBorder(8, 12, 8, 12))
            isFocusPainted = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            alignmentX = Component.LEFT_ALIGNMENT
            addActionListener { onClick(isSelected) }
        }

    fun checkBox(text: String, selected: Boolean = false): javax.swing.JCheckBox =
        javax.swing.JCheckBox(text, selected).apply {
            font = Ui.font(14)
            foreground = TEXT
            background = this@Ui.BG
            isOpaque = false
            isFocusPainted = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = EmptyBorder(3, 0, 3, 0)
        }

    fun combo(items: List<String>, selected: Int = 0): JComboBox<String> = JComboBox(items.toTypedArray()).apply {
        selectedIndex = selected.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        font = Ui.font(14)
        foreground = TEXT
        background = CARD
        maximumSize = Dimension(Int.MAX_VALUE, 36)
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun scroll(content: Component): JScrollPane = JScrollPane(content).apply {
        border = null
        viewport.background = BG
        background = BG
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        verticalScrollBar.unitIncrement = 18
    }

    fun spacer(height: Int): Component = Box.createVerticalStrut(height)

    fun fieldBlock(title: String, input: JComponent, hintText: String? = null): JPanel {
        val p = panel(GridLayout(0, 1))
        p.add(label(title, 13, TEXT, true))
        p.add(input)
        if (!hintText.isNullOrBlank()) p.add(hint(hintText))
        p.maximumSize = Dimension(Int.MAX_VALUE, if (hintText.isNullOrBlank()) 62 else 90)
        p.alignmentX = Component.LEFT_ALIGNMENT
        return p
    }
}
