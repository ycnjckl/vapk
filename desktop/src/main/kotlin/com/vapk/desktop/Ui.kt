package com.vapk.desktop

import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.FlatDarkLaf
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dialog
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Frame
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Image
import java.awt.Insets
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Window
import java.awt.event.ActionListener
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent
import java.awt.font.FontRenderContext
import java.awt.font.LineBreakMeasurer
import java.awt.font.TextAttribute
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.text.AttributedString
import java.text.BreakIterator
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSeparator
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.border.EmptyBorder
import javax.swing.border.LineBorder
import javax.swing.plaf.basic.BasicToggleButtonUI
import java.awt.FontMetrics

private const val DIALOG_WRAP_WIDTH = 560

object Ui {
    // ---------- Semantic palette ----------
    val BG = Color(0x10, 0x14, 0x18)
    val SIDEBAR = Color(0x0B, 0x11, 0x17)
    val CARD = Color(0x1D, 0x27, 0x32)
    val CARD_HOVER = Color(0x26, 0x33, 0x42)
    val CARD_PRESSED = Color(0x14, 0x1D, 0x27)
    val FIELD = Color(0x0F, 0x17, 0x20)
    val FIELD_HOVER = Color(0x13, 0x1D, 0x28)
    val TEXT = Color(0xF2, 0xF5, 0xF8)
    val MUTED = Color(0xAA, 0xB6, 0xC3)
    val MUTED_DISABLED = Color(0x72, 0x7F, 0x8D)
    val ACCENT = Color(0x5B, 0x8D, 0xEF)
    val ACCENT_HOVER = Color(0x6D, 0x9D, 0xF5)
    val ACCENT_PRESSED = Color(0x4A, 0x7A, 0xD8)
    val ACCENT_STRONG = Color(0x2F, 0x6B, 0xE0)
    val ACCENT_SOFT = Color(0x1E, 0x3A, 0x6B)
    val ACCENT_SOFT_HOVER = Color(0x25, 0x48, 0x84)
    val ACCENT_SOFT_PRESSED = Color(0x18, 0x30, 0x5A)
    val GREEN = Color(0x7A, 0xDF, 0xA0)
    val GREEN_SOFT = Color(0x1B, 0x3A, 0x2A)
    val WARNING = Color(0xF0, 0xC0, 0x5A)
    val WARNING_SOFT = Color(0x3D, 0x32, 0x1A)
    val DANGER = Color(0xE0, 0x6C, 0x75)
    val DANGER_BUTTON = Color(0xB8, 0x3A, 0x45)
    val DANGER_BUTTON_HOVER = Color(0xCC, 0x4A, 0x56)
    val DANGER_BUTTON_PRESSED = Color(0x9C, 0x2F, 0x39)
    val DANGER_SOFT = Color(0x3D, 0x1F, 0x25)
    val BORDER = Color(0x33, 0x41, 0x55)
    val BORDER_STRONG = Color(0x4A, 0x5D, 0x78)
    val FOCUS_RING = Color(0x8F, 0xB4, 0xFF)

    // ---------- Spacing scale (multiples of 4) ----------
    const val SPACE_XS = 4
    const val SPACE_SM = 8
    const val SPACE_MD = 12
    const val SPACE_LG = 16
    const val SPACE_XL = 24

    private val themeLock = Any()
    @Volatile
    private var themeInstalled = false

    @Volatile
    private var resolvedFontFamily: String? = null
    @Volatile
    private var resolvedMonoFamily: String? = null

    private val iconLock = Any()
    @Volatile
    private var sourceIconLoaded = false
    @Volatile
    private var sourceIcon: BufferedImage? = null
    private val iconCache = ConcurrentHashMap<Int, BufferedImage>()

    // ---------- Fonts ----------
    private fun availableFamilies(): Set<String> = runCatching {
        GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
    }.getOrDefault(emptySet())

    private fun preferredFamily(candidates: List<String>): String {
        val available = availableFamilies()
        return candidates.firstOrNull { it in available } ?: candidates.last()
    }

    private fun fontFamily(): String = resolvedFontFamily ?: preferredFamily(
        listOf(
            "Microsoft YaHei UI",
            "Microsoft YaHei",
            "PingFang SC",
            "Noto Sans CJK SC",
            "Source Han Sans SC",
            "Segoe UI",
            "Dialog",
        ),
    ).also { resolvedFontFamily = it }

    private fun monoFamily(): String = resolvedMonoFamily ?: preferredFamily(
        listOf(
            "Cascadia Mono",
            "Consolas",
            "JetBrains Mono",
            "Menlo",
            "DejaVu Sans Mono",
            "Monospaced",
        ),
    ).also { resolvedMonoFamily = it }

    fun font(size: Int, bold: Boolean = false): Font =
        Font(fontFamily(), if (bold) Font.BOLD else Font.PLAIN, size)

    fun monoFont(size: Int, bold: Boolean = false): Font =
        Font(monoFamily(), if (bold) Font.BOLD else Font.PLAIN, size)

    // ---------- Theme ----------
    fun installTheme() {
        synchronized(themeLock) {
            if (themeInstalled) return
            runCatching { System.setProperty("flatlaf.useWindowDecorations", "true") }
            val setupOk = runCatching { FlatDarkLaf.setup() }.getOrDefault(false)
            if (!setupOk) {
                runCatching { UIManager.setLookAndFeel(FlatDarkLaf()) }
            }

            val baseFont = font(14)
            val smallFont = font(12)
            UIManager.put("defaultFont", baseFont)

            val fontKeys = listOf(
                "Label.font",
                "Button.font",
                "ToggleButton.font",
                "CheckBox.font",
                "RadioButton.font",
                "ComboBox.font",
                "TextField.font",
                "PasswordField.font",
                "FormattedTextField.font",
                "TextArea.font",
                "TextPane.font",
                "EditorPane.font",
                "List.font",
                "Table.font",
                "TableHeader.font",
                "Menu.font",
                "MenuItem.font",
                "CheckBoxMenuItem.font",
                "RadioButtonMenuItem.font",
                "PopupMenu.font",
                "MenuBar.font",
                "OptionPane.messageFont",
                "OptionPane.buttonFont",
                "TabbedPane.font",
                "TitledBorder.font",
                "Spinner.font",
                "ProgressBar.font",
            )
            fontKeys.forEach { UIManager.put(it, baseFont) }
            UIManager.put("ToolTip.font", smallFont)

            val colors = linkedMapOf<String, Any>(
                "Component.accentColor" to ACCENT_STRONG,
                "Component.focusColor" to ACCENT,
                "Component.focusWidth" to 1,
                "Component.innerFocusWidth" to 0,
                "Component.borderWidth" to 1,
                "Component.arc" to 8,
                "Component.borderColor" to BORDER,
                "Component.disabledBorderColor" to BORDER,
                "Component.focusedBorderColor" to ACCENT,
                "Component.selectionBackground" to ACCENT_SOFT,
                "Component.selectionForeground" to TEXT,

                "Panel.background" to BG,
                "Panel.foreground" to TEXT,
                "Viewport.background" to BG,
                "Viewport.foreground" to TEXT,
                "ScrollPane.background" to BG,
                "ScrollPane.foreground" to TEXT,
                "ScrollPane.borderColor" to BORDER,

                "Label.background" to BG,
                "Label.foreground" to TEXT,
                "Label.disabledForeground" to MUTED,

                "Button.background" to CARD,
                "Button.foreground" to TEXT,
                "Button.hoverBackground" to CARD_HOVER,
                "Button.pressedBackground" to CARD_PRESSED,
                "Button.disabledBackground" to CARD_PRESSED,
                "Button.disabledText" to MUTED_DISABLED,
                "Button.borderColor" to BORDER,
                "Button.hoverBorderColor" to BORDER_STRONG,
                "Button.pressedBorderColor" to ACCENT,
                "Button.focusedBorderColor" to ACCENT,
                "Button.focusColor" to ACCENT,
                "Button.arc" to 8,
                "Button.focusWidth" to 1,
                "Button.margin" to Insets(8, 14, 8, 14),
                "Button.default.background" to ACCENT_STRONG,
                "Button.default.foreground" to Color.WHITE,
                "Button.default.borderColor" to ACCENT_STRONG,
                "Button.default.focusedBorderColor" to FOCUS_RING,

                "ToggleButton.background" to CARD,
                "ToggleButton.foreground" to TEXT,
                "ToggleButton.hoverBackground" to CARD_HOVER,
                "ToggleButton.pressedBackground" to CARD_PRESSED,
                "ToggleButton.selectedBackground" to ACCENT_SOFT,
                "ToggleButton.selectedForeground" to TEXT,
                "ToggleButton.arc" to 10,

                "CheckBox.background" to BG,
                "CheckBox.foreground" to TEXT,
                "CheckBox.disabledText" to MUTED_DISABLED,
                "CheckBox.arc" to 4,
                "RadioButton.background" to BG,
                "RadioButton.foreground" to TEXT,
                "RadioButton.disabledText" to MUTED_DISABLED,

                "ComboBox.background" to FIELD,
                "ComboBox.foreground" to TEXT,
                "ComboBox.disabledBackground" to FIELD,
                "ComboBox.disabledForeground" to MUTED_DISABLED,
                "ComboBox.buttonBackground" to FIELD,
                "ComboBox.buttonArrowColor" to MUTED,
                "ComboBox.buttonHoverArrowColor" to TEXT,
                "ComboBox.buttonPressedArrowColor" to TEXT,
                "ComboBox.selectionBackground" to ACCENT_SOFT,
                "ComboBox.selectionForeground" to TEXT,
                "ComboBox.popupBackground" to CARD,
                "ComboBox.popupBorderColor" to BORDER,
                "ComboBox.arc" to 8,

                "TextField.background" to FIELD,
                "TextField.foreground" to TEXT,
                "TextField.caretForeground" to TEXT,
                "TextField.selectionBackground" to ACCENT_SOFT,
                "TextField.selectionForeground" to TEXT,
                "TextField.borderColor" to BORDER,
                "TextField.focusedBorderColor" to ACCENT,
                "TextField.disabledBackground" to FIELD,
                "TextField.disabledText" to MUTED_DISABLED,
                "TextField.placeholderForeground" to MUTED_DISABLED,
                "TextField.margin" to Insets(7, 10, 7, 10),
                "PasswordField.background" to FIELD,
                "PasswordField.foreground" to TEXT,
                "PasswordField.caretForeground" to TEXT,
                "PasswordField.selectionBackground" to ACCENT_SOFT,
                "PasswordField.selectionForeground" to TEXT,
                "PasswordField.margin" to Insets(7, 10, 7, 10),
                "FormattedTextField.background" to FIELD,
                "FormattedTextField.foreground" to TEXT,
                "FormattedTextField.caretForeground" to TEXT,
                "FormattedTextField.selectionBackground" to ACCENT_SOFT,
                "FormattedTextField.selectionForeground" to TEXT,
                "FormattedTextField.margin" to Insets(7, 10, 7, 10),

                "TextArea.background" to FIELD,
                "TextArea.foreground" to TEXT,
                "TextArea.caretForeground" to TEXT,
                "TextArea.selectionBackground" to ACCENT_SOFT,
                "TextArea.selectionForeground" to TEXT,
                "TextArea.margin" to Insets(8, 10, 8, 10),
                "TextComponent.arc" to 8,

                "List.background" to CARD,
                "List.foreground" to TEXT,
                "List.selectionBackground" to ACCENT_SOFT,
                "List.selectionForeground" to TEXT,
                "List.dropLineColor" to ACCENT,
                "Table.background" to CARD,
                "Table.foreground" to TEXT,
                "Table.gridColor" to BORDER,
                "Table.selectionBackground" to ACCENT_SOFT,
                "Table.selectionForeground" to TEXT,
                "Table.alternateRowColor" to BG,
                "TableHeader.background" to CARD,
                "TableHeader.foreground" to TEXT,
                "TableHeader.separatorColor" to BORDER,

                "ScrollBar.background" to BG,
                "ScrollBar.track" to BG,
                "ScrollBar.thumb" to BORDER_STRONG,
                "ScrollBar.hoverTrack" to BG,
                "ScrollBar.hoverThumb" to MUTED,
                "ScrollBar.pressedThumb" to ACCENT,
                "ScrollBar.thumbArc" to 10,
                "ScrollBar.thumbInsets" to Insets(2, 2, 2, 2),
                "ScrollBar.width" to 12,
                "ScrollBar.showButtons" to false,

                "PopupMenu.background" to CARD,
                "PopupMenu.foreground" to TEXT,
                "PopupMenu.borderColor" to BORDER,
                "Menu.background" to CARD,
                "Menu.foreground" to TEXT,
                "MenuItem.background" to CARD,
                "MenuItem.foreground" to TEXT,
                "MenuItem.selectionBackground" to ACCENT_SOFT,
                "MenuItem.selectionForeground" to TEXT,
                "MenuItem.disabledForeground" to MUTED_DISABLED,
                "CheckBoxMenuItem.background" to CARD,
                "CheckBoxMenuItem.foreground" to TEXT,
                "CheckBoxMenuItem.selectionBackground" to ACCENT_SOFT,
                "CheckBoxMenuItem.selectionForeground" to TEXT,
                "RadioButtonMenuItem.background" to CARD,
                "RadioButtonMenuItem.foreground" to TEXT,
                "RadioButtonMenuItem.selectionBackground" to ACCENT_SOFT,
                "RadioButtonMenuItem.selectionForeground" to TEXT,
                "MenuBar.background" to CARD,
                "MenuBar.foreground" to TEXT,

                "ToolTip.background" to CARD_HOVER,
                "ToolTip.foreground" to TEXT,
                "ToolTip.borderColor" to BORDER_STRONG,

                "OptionPane.background" to BG,
                "OptionPane.messageForeground" to TEXT,
                "OptionPane.messageFont" to baseFont,
                "OptionPane.buttonFont" to baseFont,
                "OptionPane.border" to EmptyBorder(12, 16, 12, 16),

                "TitlePane.background" to SIDEBAR,
                "TitlePane.inactiveBackground" to SIDEBAR,
                "TitlePane.foreground" to TEXT,
                "TitlePane.inactiveForeground" to MUTED,
                "TitlePane.buttonHoverBackground" to CARD_HOVER,
                "TitlePane.buttonPressedBackground" to CARD_PRESSED,

                "Separator.foreground" to BORDER,
                "Separator.background" to BORDER,
                "ProgressBar.foreground" to ACCENT,
                "ProgressBar.background" to FIELD,
                "ProgressBar.selectionForeground" to TEXT,
                "TabbedPane.background" to BG,
                "TabbedPane.foreground" to TEXT,
                "TabbedPane.selectedBackground" to CARD,
                "TabbedPane.underlineColor" to ACCENT,
            )
            colors.forEach { (key, value) -> UIManager.put(key, value) }

            // Unified dark window decorations. Some environments may disallow this; never fail startup.
            runCatching { JFrame.setDefaultLookAndFeelDecorated(true) }
            runCatching { JDialog.setDefaultLookAndFeelDecorated(true) }
            themeInstalled = true
        }
    }

    // ---------- Brand icon ----------
    private fun loadSourceIcon(): BufferedImage? {
        if (sourceIconLoaded) return sourceIcon
        synchronized(iconLock) {
            if (!sourceIconLoaded) {
                sourceIcon = runCatching {
                    Ui::class.java.getResourceAsStream("/vapk-icon.png")?.use { ImageIO.read(it) }
                }.getOrNull()
                sourceIconLoaded = true
            }
        }
        return sourceIcon
    }

    fun brandIconImage(size: Int): BufferedImage {
        val target = size.coerceAtLeast(1)
        iconCache[target]?.let { return it }
        val source = loadSourceIcon()
        val image = if (source != null) {
            scaleSmooth(source, target, target)
        } else {
            drawFallbackIcon(target)
        }
        iconCache[target] = image
        return image
    }

    fun brandIcon(size: Int): Image = brandIconImage(size)

    private fun scaleSmooth(source: BufferedImage, targetWidth: Int, targetHeight: Int): BufferedImage {
        var current = source
        var width = source.width
        var height = source.height
        while (width / 2 >= targetWidth && height / 2 >= targetHeight) {
            width /= 2
            height /= 2
            current = drawScaled(current, width, height)
        }
        return drawScaled(current, targetWidth, targetHeight)
    }

    private fun drawScaled(source: BufferedImage, width: Int, height: Int): BufferedImage {
        val out = BufferedImage(width.coerceAtLeast(1), height.coerceAtLeast(1), BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.drawImage(source, 0, 0, out.width, out.height, null)
        } finally {
            g.dispose()
        }
        return out
    }

    /** Simple geometric fallback used only when the packaged resource is missing. */
    private fun drawFallbackIcon(size: Int): BufferedImage {
        val out = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val pad = size * 0.06f
            val arc = size * 0.24f
            g.paint = GradientPaint(
                pad, pad, Color(0x4A, 0x7A, 0xD8),
                size - pad, size - pad, Color(0x7A, 0x5C, 0xE8),
            )
            g.fill(java.awt.geom.RoundRectangle2D.Float(pad, pad, size - pad * 2, size - pad * 2, arc, arc))

            val stroke = BasicStroke(size * 0.065f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.stroke = stroke
            g.color = Color(0xF2, 0xF5, 0xF8)

            val shield = Path2D.Float()
            shield.moveTo(size * 0.50f, size * 0.18f)
            shield.lineTo(size * 0.77f, size * 0.28f)
            shield.lineTo(size * 0.77f, size * 0.52f)
            shield.quadTo(size * 0.77f, size * 0.74f, size * 0.50f, size * 0.86f)
            shield.quadTo(size * 0.23f, size * 0.74f, size * 0.23f, size * 0.52f)
            shield.lineTo(size * 0.23f, size * 0.28f)
            shield.closePath()
            g.draw(shield)

            val check = Path2D.Float()
            check.moveTo(size * 0.36f, size * 0.50f)
            check.lineTo(size * 0.47f, size * 0.61f)
            check.lineTo(size * 0.66f, size * 0.40f)
            g.draw(check)
        } finally {
            g.dispose()
        }
        return out
    }

    // ---------- Basic components ----------
    fun label(text: String, size: Int = 14, color: Color = TEXT, bold: Boolean = false): JLabel = HeightBoundLabel(text).apply {
        font = Ui.font(size, bold)
        foreground = color
        border = EmptyBorder(2, 0, 2, 0)
        alignmentX = Component.LEFT_ALIGNMENT
        isOpaque = false
    }

    fun hint(text: String): JLabel = label(text, 12, MUTED).apply {
        border = EmptyBorder(2, 0, 5, 0)
    }

    fun hintBlock(text: String): JTextArea = wrapText(text, 12, MUTED, selectable = false)

    fun errorText(text: String = ""): JTextArea = wrapText(text, 13, DANGER, selectable = true)

    fun wrapText(
        text: String,
        size: Int = 13,
        color: Color = TEXT,
        bold: Boolean = false,
        selectable: Boolean = true,
        lineWrap: Boolean = true,
        background: Color? = null,
    ): JTextArea = WrapTextArea(text, lineWrap, selectable).apply {
        font = Ui.font(size, bold)
        foreground = color
        caretColor = color
        this.background = background ?: BG
        isOpaque = background != null
        if (selectable) {
            selectionColor = ACCENT_SOFT
            selectedTextColor = TEXT
        }
    }

    fun panel(layout: LayoutManager): JPanel = JPanel(layout).apply {
        isOpaque = true
        background = BG
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun panel(): JPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = true
        background = BG
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun flowRow(gap: Int = 8, align: Int = FlowLayout.LEFT): JPanel {
        val p = WrapPanel(WrapLayout(align, gap, gap))
        p.isOpaque = false
        p.alignmentX = Component.LEFT_ALIGNMENT
        return p
    }

    fun card(title: String? = null): JPanel {
        val p = StretchPanel()
        p.layout = BoxLayout(p, BoxLayout.Y_AXIS)
        p.isOpaque = true
        p.background = CARD
        p.border = BorderFactory.createCompoundBorder(
            LineBorder(BORDER, 1, true),
            EmptyBorder(14, 16, 14, 16),
        )
        p.alignmentX = Component.LEFT_ALIGNMENT
        if (!title.isNullOrBlank()) {
            p.add(label(title, 16, TEXT, true))
            p.add(Box.createVerticalStrut(SPACE_SM))
            p.add(divider())
            p.add(Box.createVerticalStrut(SPACE_MD))
        }
        return p
    }

    fun sectionTitle(text: String): JLabel = label(text, 16, TEXT, true).apply {
        border = EmptyBorder(4, 0, 6, 0)
    }

    // ---------- Buttons ----------
    private enum class ButtonKind { SECONDARY, PRIMARY, DANGER }

    private fun Color.hex(): String = String.format("#%02X%02X%02X", red, green, blue)

    private fun applyButtonStyle(button: JButton, kind: ButtonKind) {
        val bg: Color
        val fg: Color
        val borderColor: Color
        val hoverBg: Color
        val pressedBg: Color
        val disabledBg: Color
        val disabledFg: Color
        val focusedBorder: Color
        when (kind) {
            ButtonKind.SECONDARY -> {
                bg = CARD
                fg = TEXT
                borderColor = BORDER
                hoverBg = CARD_HOVER
                pressedBg = CARD_PRESSED
                disabledBg = CARD_PRESSED
                disabledFg = MUTED_DISABLED
                focusedBorder = ACCENT
            }
            ButtonKind.PRIMARY -> {
                bg = ACCENT_STRONG
                fg = Color.WHITE
                borderColor = ACCENT_STRONG
                hoverBg = ACCENT_HOVER
                pressedBg = ACCENT_PRESSED
                disabledBg = Color(0x27, 0x36, 0x4D)
                disabledFg = MUTED_DISABLED
                focusedBorder = FOCUS_RING
            }
            ButtonKind.DANGER -> {
                bg = DANGER_BUTTON
                fg = Color.WHITE
                borderColor = DANGER_BUTTON
                hoverBg = DANGER_BUTTON_HOVER
                pressedBg = DANGER_BUTTON_PRESSED
                disabledBg = Color(0x3D, 0x24, 0x28)
                disabledFg = MUTED_DISABLED
                focusedBorder = Color(0xFF, 0xB4, 0xBA)
            }
        }
        button.font = font(14, kind == ButtonKind.PRIMARY)
        button.foreground = fg
        button.background = bg
        button.isOpaque = true
        button.isContentAreaFilled = true
        button.isBorderPainted = true
        button.isFocusPainted = true
        button.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        button.alignmentX = Component.LEFT_ALIGNMENT
        button.margin = Insets(8, 14, 8, 14)
        val style = buildString {
            append("background: ").append(bg.hex()).append("; ")
            append("foreground: ").append(fg.hex()).append("; ")
            append("borderColor: ").append(borderColor.hex()).append("; ")
            append("hoverBackground: ").append(hoverBg.hex()).append("; ")
            append("pressedBackground: ").append(pressedBg.hex()).append("; ")
            append("hoverBorderColor: ").append(borderColor.hex()).append("; ")
            append("pressedBorderColor: ").append(focusedBorder.hex()).append("; ")
            append("disabledBackground: ").append(disabledBg.hex()).append("; ")
            append("disabledText: ").append(disabledFg.hex()).append("; ")
            append("focusedBorderColor: ").append(focusedBorder.hex()).append("; ")
            append("focusWidth: 1; borderWidth: 1; arc: 8;")
        }
        button.putClientProperty(FlatClientProperties.STYLE, style)
    }

    private fun applyButton(
        button: JButton,
        kind: ButtonKind,
        alignLeft: Boolean,
        onClick: () -> Unit,
    ): JButton {
        applyButtonStyle(button, kind)
        button.horizontalAlignment = if (alignLeft) SwingConstants.LEFT else SwingConstants.CENTER
        button.addActionListener { onClick() }
        return button
    }

    fun button(
        text: String,
        primary: Boolean = false,
        alignLeft: Boolean = false,
        onClick: () -> Unit,
    ): JButton = applyButton(
        JButton(text),
        if (primary) ButtonKind.PRIMARY else ButtonKind.SECONDARY,
        alignLeft,
        onClick,
    )

    fun dangerButton(text: String, alignLeft: Boolean = false, onClick: () -> Unit): JButton =
        applyButton(JButton(text), ButtonKind.DANGER, alignLeft, onClick)

    fun fullButton(text: String, primary: Boolean = false, onClick: () -> Unit): JButton =
        applyButton(
            FullWidthButton(text),
            if (primary) ButtonKind.PRIMARY else ButtonKind.SECONDARY,
            alignLeft = true,
            onClick = onClick,
        )

    fun smallButton(text: String, onClick: () -> Unit): JButton =
        button(text, primary = false, alignLeft = false, onClick = onClick).apply {
            font = font(12)
            margin = Insets(5, 10, 5, 10)
        }

    /** Legacy node card helper kept source-compatible; new pages should use semantic panels. */
    fun nodeCard(html: String, onClick: (() -> Unit)? = null): JButton {
        val button = JButton(html)
        applyButtonStyle(button, ButtonKind.SECONDARY)
        button.horizontalAlignment = SwingConstants.LEFT
        button.margin = Insets(10, 14, 10, 14)
        if (onClick != null) {
            button.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            button.addActionListener { onClick() }
        } else {
            button.isFocusable = false
            button.cursor = Cursor.getDefaultCursor()
        }
        return button
    }

    // ---------- Toggle / checkbox ----------
    fun toggle(text: String, selected: Boolean, onClick: (Boolean) -> Unit): JToggleButton =
        StyledToggleButton(text, selected).apply {
            font = font(14)
            foreground = TEXT
            alignmentX = Component.LEFT_ALIGNMENT
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addActionListener { onClick(isSelected) }
        }

    fun checkBox(text: String, selected: Boolean = false): JCheckBox = HeightBoundCheckBox(text, selected).apply {
        font = font(14)
        foreground = TEXT
        background = BG
        isOpaque = false
        isFocusPainted = true
        alignmentX = Component.LEFT_ALIGNMENT
        margin = Insets(4, 0, 4, 0)
    }

    // ---------- Inputs ----------
    fun field(text: String = "", numeric: Boolean = false, placeholder: String? = null): JTextField =
        HeightBoundTextField(text).apply {
            font = font(14)
            foreground = TEXT
            caretColor = TEXT
            background = FIELD
            selectionColor = ACCENT_SOFT
            selectedTextColor = TEXT
            alignmentX = Component.LEFT_ALIGNMENT
            if (!placeholder.isNullOrBlank()) {
                putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, placeholder)
            }
            // Keep free text input; numeric values are validated by callers on save.
            if (numeric) {
                toolTipText = toolTipText ?: "请输入数字"
            }
        }

    fun textArea(text: String = "", size: Int = 12, color: Color = MUTED, selectable: Boolean = false): JTextArea =
        wrapText(text, size = size, color = color, selectable = selectable)

    fun readOnlyTextArea(
        text: String = "",
        lineWrap: Boolean = false,
        fontSize: Int = 13,
        monospace: Boolean = true,
    ): JTextArea = JTextArea(text).apply {
        font = if (monospace) monoFont(fontSize) else font(fontSize)
        foreground = TEXT
        background = FIELD
        caretColor = TEXT
        selectionColor = ACCENT_SOFT
        selectedTextColor = TEXT
        isEditable = false
        isFocusable = true
        this.lineWrap = lineWrap
        wrapStyleWord = lineWrap
        border = EmptyBorder(10, 12, 10, 12)
        alignmentX = Component.LEFT_ALIGNMENT
        caretPosition = 0
    }

    /** Scrollable read-only text content suitable for dialogs (logs, about/license text). */
    fun textAreaReadOnly(
        text: String = "",
        lineWrap: Boolean = false,
        fontSize: Int = 13,
        monospace: Boolean = true,
    ): JScrollPane {
        val area = readOnlyTextArea(text, lineWrap, fontSize, monospace)
        return JScrollPane(area).apply {
            border = LineBorder(BORDER, 1, true)
            viewport.background = FIELD
            background = BG
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            horizontalScrollBarPolicy = if (lineWrap) {
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            } else {
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
            }
            verticalScrollBar.unitIncrement = 16
            horizontalScrollBar.unitIncrement = 16
            alignmentX = Component.LEFT_ALIGNMENT
        }
    }

    fun combo(items: List<String>, selected: Int = 0): JComboBox<String> =
        HeightBoundCombo(items.toTypedArray()).apply {
            selectedIndex = selected.coerceIn(0, (items.size - 1).coerceAtLeast(0))
            font = font(14)
            foreground = TEXT
            background = FIELD
            maximumRowCount = 15
            alignmentX = Component.LEFT_ALIGNMENT
        }

    fun fieldBlock(title: String, input: JComponent, hintText: String? = null): JPanel {
        val p = StretchPanel()
        p.layout = BoxLayout(p, BoxLayout.Y_AXIS)
        p.isOpaque = false
        p.alignmentX = Component.LEFT_ALIGNMENT
        p.add(label(title, 13, TEXT, true))
        p.add(Box.createVerticalStrut(SPACE_XS))
        input.alignmentX = Component.LEFT_ALIGNMENT
        p.add(input)
        if (!hintText.isNullOrBlank()) {
            p.add(Box.createVerticalStrut(SPACE_XS))
            p.add(wrapText(hintText, 12, MUTED, selectable = false))
        }
        return p
    }

    // ---------- Misc components ----------
    fun spacer(height: Int): Component = Box.createVerticalStrut(height)

    fun divider(): JSeparator = JSeparator(SwingConstants.HORIZONTAL).apply {
        foreground = BORDER
        background = BORDER
        preferredSize = Dimension(1, 1)
        maximumSize = Dimension(Int.MAX_VALUE, 1)
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun badge(text: String, color: Color = ACCENT, filled: Boolean = false): JLabel {
        val label = object : JLabel(text) {
            override fun getMaximumSize(): Dimension = preferredSize

            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    val w = width
                    val h = height
                    if (w > 0 && h > 0) {
                        val arc = h - 1
                        g2.color = if (filled) {
                            color
                        } else {
                            Color(color.red, color.green, color.blue, 42)
                        }
                        g2.fillRoundRect(0, 0, w - 1, h - 1, arc, arc)
                        g2.color = Color(color.red, color.green, color.blue, if (filled) 255 else 130)
                        g2.stroke = BasicStroke(1f)
                        g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc)
                    }
                } finally {
                    g2.dispose()
                }
                super.paintComponent(g)
            }
        }
        label.font = font(11, true)
        label.foreground = if (filled) readableOn(color) else color
        label.isOpaque = false
        label.border = EmptyBorder(2, 8, 2, 8)
        label.alignmentX = Component.LEFT_ALIGNMENT
        return label
    }

    private fun readableOn(background: Color): Color {
        val lum = (0.2126 * background.red + 0.7152 * background.green + 0.0722 * background.blue) / 255.0
        return if (lum > 0.62) Color(0x0B, 0x11, 0x17) else Color.WHITE
    }

    // ---------- Scrolling ----------
    fun paddedScroll(
        content: JComponent,
        padding: Insets = Insets(20, 24, 24, 24),
    ): JScrollPane {
        val wrapper = ScrollablePanel(BorderLayout()).apply {
            background = BG
            isOpaque = true
            border = EmptyBorder(padding)
            add(content, BorderLayout.CENTER)
        }
        return JScrollPane(wrapper).apply {
            border = null
            viewport.background = BG
            viewport.isOpaque = true
            viewport.border = null
            background = BG
            isOpaque = true
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            verticalScrollBar.unitIncrement = 18
            horizontalScrollBar.unitIncrement = 18
        }
    }

    fun scroll(content: JComponent): JScrollPane = paddedScroll(content, Insets(0, 0, 0, 0))

    fun scroll(content: Component): JScrollPane = when (content) {
        is JScrollPane -> content
        is JComponent -> scroll(content)
        else -> JScrollPane(content).apply {
            border = null
            viewport.background = BG
            background = BG
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBar.unitIncrement = 18
        }
    }

    // ---------- Dialogs ----------
    fun responsiveDialog(
        owner: Component,
        title: String,
        content: JComponent,
        resizable: Boolean = true,
        scrollable: Boolean = true,
    ): JDialog = createDialog(
        owner = owner,
        title = title,
        content = content,
        resizable = resizable,
        scrollable = scrollable,
        minWidth = 420,
        minHeight = 320,
    )

    private fun createDialog(
        owner: Component,
        title: String,
        content: JComponent,
        resizable: Boolean,
        scrollable: Boolean,
        minWidth: Int,
        minHeight: Int,
    ): JDialog {
        val ownerWin = ownerWindow(owner)
        val dialog = if (ownerWin != null) {
            JDialog(ownerWin, title, Dialog.ModalityType.APPLICATION_MODAL)
        } else {
            JDialog(null as Frame?, title, true)
        }
        dialog.defaultCloseOperation = JDialog.DISPOSE_ON_CLOSE
        dialog.isResizable = resizable
        dialog.background = BG

        val root = JPanel(BorderLayout()).apply {
            background = BG
            isOpaque = true
        }
        val body: JComponent = when {
            !scrollable -> content
            content is JScrollPane -> content
            else -> paddedScroll(content, Insets(16, 18, 16, 18))
        }
        root.add(body, BorderLayout.CENTER)
        dialog.contentPane = root
        sizeDialog(dialog, root, ownerWin, minWidth, minHeight)
        dialog.setLocationRelativeTo(ownerWin ?: owner)
        return dialog
    }

    private fun ownerWindow(owner: Component): Window? = when (owner) {
        is Window -> owner
        else -> SwingUtilities.getWindowAncestor(owner)
    }

    private fun sizeDialog(
        dialog: JDialog,
        root: JComponent,
        ownerWindow: Window?,
        minWidth: Int,
        minHeight: Int,
    ) {
        val screen = runCatching {
            (ownerWindow?.graphicsConfiguration
                ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration).bounds
        }.getOrElse { Rectangle(0, 0, 1280, 800) }
        val maxW = (screen.width * 0.85).toInt().coerceAtLeast(minWidth)
        val maxH = (screen.height * 0.85).toInt().coerceAtLeast(minHeight)
        val parentW = ownerWindow?.width?.takeIf { it > 0 } ?: maxW
        val parentH = ownerWindow?.height?.takeIf { it > 0 } ?: maxH
        val widthCap = if (ownerWindow != null) {
            minOf(maxW, (parentW * 0.95).toInt().coerceAtLeast(minOf(minWidth, maxW)))
        } else {
            maxW
        }
        val heightCap = if (ownerWindow != null) {
            minOf(maxH, (parentH * 0.9).toInt().coerceAtLeast(minOf(minHeight, maxH)))
        } else {
            maxH
        }
        val minW = minOf(minWidth, widthCap)
        val minH = minOf(minHeight, heightCap)
        val pref = runCatching { root.preferredSize }.getOrElse { Dimension(minW, minH) }
        dialog.setSize(
            pref.width.coerceIn(minW, widthCap),
            pref.height.coerceIn(minH, heightCap),
        )
    }

    fun showMessage(
        owner: Component,
        message: String,
        title: String = "提示",
        type: Int = JOptionPane.INFORMATION_MESSAGE,
    ) {
        val color = when (type) {
            JOptionPane.ERROR_MESSAGE -> DANGER
            JOptionPane.WARNING_MESSAGE -> WARNING
            else -> TEXT
        }
        val content = JPanel(BorderLayout()).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        content.add(wrapText(message, 14, color, selectable = true), BorderLayout.CENTER)
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, SPACE_SM, 0)).apply {
            isOpaque = false
            border = EmptyBorder(SPACE_LG, 0, 0, 0)
        }
        var dialogRef: JDialog? = null
        val ok = button("确定", primary = true) { dialogRef?.dispose() }
        buttons.add(ok)
        content.add(buttons, BorderLayout.SOUTH)
        val dialog = createDialog(
            owner = owner,
            title = title,
            content = content,
            resizable = false,
            scrollable = true,
            minWidth = 360,
            minHeight = 150,
        )
        dialogRef = dialog
        dialog.rootPane.defaultButton = ok
        dialog.rootPane.registerKeyboardAction(
            ActionListener { dialog.dispose() },
            KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
            JComponent.WHEN_IN_FOCUSED_WINDOW,
        )
        dialog.isVisible = true
    }

    fun showConfirm(
        owner: Component,
        message: String,
        title: String = "确认",
    ): Boolean {
        var result = false
        val content = JPanel(BorderLayout()).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        content.add(wrapText(message, 14, TEXT, selectable = true), BorderLayout.CENTER)
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, SPACE_SM, 0)).apply {
            isOpaque = false
            border = EmptyBorder(SPACE_LG, 0, 0, 0)
        }
        var dialogRef: JDialog? = null
        val cancel = button("取消") {
            result = false
            dialogRef?.dispose()
        }
        val ok = button("确定", primary = true) {
            result = true
            dialogRef?.dispose()
        }
        buttons.add(cancel)
        buttons.add(ok)
        content.add(buttons, BorderLayout.SOUTH)
        val dialog = createDialog(
            owner = owner,
            title = title,
            content = content,
            resizable = false,
            scrollable = true,
            minWidth = 360,
            minHeight = 160,
        )
        dialogRef = dialog
        dialog.rootPane.defaultButton = ok
        dialog.rootPane.registerKeyboardAction(
            ActionListener {
                result = false
                dialog.dispose()
            },
            KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
            JComponent.WHEN_IN_FOCUSED_WINDOW,
        )
        dialog.isVisible = true
        return result
    }

    // ---------- Text / tooltip helpers ----------
    fun truncateMiddle(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        if (maxChars == 1) return "…"
        val keep = maxChars - 1
        val headCount = (keep + 1) / 2
        val tailCount = keep - headCount
        return text.take(headCount) + "…" + text.takeLast(tailCount)
    }

    fun ellipsizeMiddle(text: String, maxChars: Int): String = truncateMiddle(text, maxChars)

    fun tooltipText(text: String, maxChars: Int = 120): String {
        val cleaned = text.trim()
        if (cleaned.length <= maxChars) return cleaned
        return cleaned.chunked(maxChars.coerceAtLeast(1)).joinToString("\n")
    }

    fun <T : JComponent> withTooltip(component: T, text: String): T {
        component.toolTipText = text.ifBlank { null }
        return component
    }

    // ---------- Private implementation classes ----------
    private class StretchPanel : JPanel() {
        init {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
        }

        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private class FullWidthButton(text: String) : JButton(text) {
        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private class HeightBoundLabel(text: String) : JLabel(text) {
        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private class HeightBoundCheckBox(text: String, selected: Boolean) : JCheckBox(text, selected) {
        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private class HeightBoundTextField(text: String) : JTextField(text) {
        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private class HeightBoundCombo(items: Array<String>) : JComboBox<String>(items) {
        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private class StyledToggleButton(text: String, selected: Boolean) : JToggleButton(text, selected) {
        init {
            setUI(StyledToggleButtonUI())
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = true
            border = EmptyBorder(8, 14, 8, 14)
            alignmentX = Component.LEFT_ALIGNMENT
        }

        override fun getPreferredSize(): Dimension {
            val fm = getFontMetrics(font)
            val ins = insets
            return Dimension(
                fm.stringWidth(text ?: "") + ins.left + ins.right,
                fm.height + ins.top + ins.bottom,
            )
        }

        override fun getMaximumSize(): Dimension = preferredSize
    }

    private class StyledToggleButtonUI : BasicToggleButtonUI() {
        override fun paint(g: Graphics, c: JComponent) {
            val button = c as? javax.swing.AbstractButton ?: return
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                val w = button.width
                val h = button.height
                if (w <= 0 || h <= 0) return
                val arc = 10
                val enabled = button.isEnabled
                val selected = button.isSelected
                val model = button.model
                val rollover = model.isRollover
                val pressed = model.isArmed && model.isPressed
                val bg = when {
                    !enabled -> Ui.CARD_PRESSED
                    pressed -> if (selected) Ui.ACCENT_SOFT_PRESSED else Ui.CARD_PRESSED
                    selected -> if (rollover) Ui.ACCENT_SOFT_HOVER else Ui.ACCENT_SOFT
                    rollover -> Ui.CARD_HOVER
                    else -> Ui.CARD
                }
                val borderColor = when {
                    !enabled -> Ui.BORDER
                    selected -> Ui.ACCENT
                    rollover -> Ui.BORDER_STRONG
                    else -> Ui.BORDER
                }
                val fg = if (!enabled) Ui.MUTED_DISABLED else Ui.TEXT
                g2.color = bg
                g2.fillRoundRect(0, 0, w - 1, h - 1, arc, arc)
                g2.color = borderColor
                g2.stroke = BasicStroke(if (selected) 1.6f else 1f)
                g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc)
                if (button.hasFocus() || button.isFocusOwner) {
                    g2.color = Ui.FOCUS_RING
                    g2.stroke = BasicStroke(1.5f)
                    g2.drawRoundRect(2, 2, w - 5, h - 5, arc - 2, arc - 2)
                }
                val label = button.text ?: ""
                g2.font = button.font
                g2.color = fg
                val fm = g2.fontMetrics
                val tx = ((w - fm.stringWidth(label)) / 2).coerceAtLeast(button.insets?.left ?: 0)
                val ty = (h - fm.height) / 2 + fm.ascent
                g2.drawString(label, tx, ty)
            } finally {
                g2.dispose()
            }
        }
    }
}

/**
 * Auto-height, width-tracking text area used by wrapText/hintBlock.
 * It computes an explicit wrapped height because plain JTextArea does not participate in
 * BoxLayout height negotiation when lineWrap is enabled.
 */
private class WrapTextArea(
    text: String,
    lineWrapEnabled: Boolean,
    selectable: Boolean,
) : JTextArea(text) {
    private var lastLayoutWidth = -1

    init {
        font = Ui.font(13)
        lineWrap = lineWrapEnabled
        wrapStyleWord = lineWrapEnabled
        isEditable = false
        isOpaque = false
        border = EmptyBorder(0, 0, 0, 0)
        isFocusable = selectable
        if (!selectable) {
            highlighter = null
            cursor = Cursor.getDefaultCursor()
        } else {
            cursor = Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
        }
        alignmentX = Component.LEFT_ALIGNMENT
    }

    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        val changed = width != lastLayoutWidth
        super.setBounds(x, y, width, height)
        if (changed && width > 0) {
            lastLayoutWidth = width
            SwingUtilities.invokeLater {
                val p = parent
                if (p != null) p.revalidate()
            }
        }
    }

    override fun getPreferredSize(): Dimension {
        val fm = getFontMetrics(font)
        val ins = insets
        val naturalWidth = naturalTextWidth(fm)
        if (lineWrap) {
            val available = resolveAvailableContentWidth(ins)
            val contentWidth: Int
            val totalWidth: Int
            if (available > 0) {
                contentWidth = available
                totalWidth = available + ins.left + ins.right
            } else {
                contentWidth = naturalWidth.coerceAtMost(DIALOG_WRAP_WIDTH).coerceAtLeast(1)
                totalWidth = contentWidth + ins.left + ins.right
            }
            val height = wrappedTextHeight(text ?: "", font, fm, contentWidth)
            return Dimension(totalWidth, height + ins.top + ins.bottom)
        }
        val lineCount = maxOf(1, (text ?: "").count { it == '\n' } + 1)
        return Dimension(
            naturalWidth + ins.left + ins.right,
            lineCount * fm.height + ins.top + ins.bottom,
        )
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)

    private fun naturalTextWidth(fm: FontMetrics): Int {
        val lines = (text ?: "").split('\n')
        return lines.maxOfOrNull { fm.stringWidth(it) }?.coerceAtLeast(1) ?: 1
    }

    private fun resolveAvailableContentWidth(insets: Insets): Int {
        var p: Container? = parent
        while (p != null) {
            if (p.width > 0) {
                val pi = p.insets
                return (p.width - pi.left - pi.right - insets.left - insets.right).coerceAtLeast(1)
            }
            p = p.parent
        }
        if (width > 0) {
            return (width - insets.left - insets.right).coerceAtLeast(1)
        }
        return 0
    }

    private fun wrappedTextHeight(text: String, font: Font, fm: FontMetrics, maxWidth: Int): Int {
        if (maxWidth <= 0) return fm.height
        val paragraphs = if (text.isEmpty()) listOf("") else text.split('\n')
        var totalLines = 0
        val frc = FontRenderContext(null, true, true)
        for (paragraph in paragraphs) {
            if (paragraph.isEmpty()) {
                totalLines += 1
                continue
            }
            val attributed = AttributedString(paragraph)
            attributed.addAttribute(TextAttribute.FONT, font)
            val iterator = attributed.iterator
            val measurer = LineBreakMeasurer(iterator, BreakIterator.getLineInstance(), frc)
            var lines = 0
            while (measurer.position < iterator.endIndex) {
                val start = measurer.position
                val layout = measurer.nextLayout(maxWidth.toFloat()) ?: break
                val end = measurer.position
                lines += 1
                if (layout.advance > maxWidth + 0.5f && end > start) {
                    val token = paragraph.substring(start, end)
                    lines += charWrapLineCount(token, fm, maxWidth) - 1
                }
                if (end <= start) break
            }
            totalLines += maxOf(1, lines)
        }
        return totalLines * fm.height
    }

    private fun charWrapLineCount(text: String, fm: FontMetrics, maxWidth: Int): Int {
        if (text.isEmpty()) return 1
        var lines = 1
        var lineWidth = 0
        for (ch in text) {
            val cw = fm.charWidth(ch)
            if (lineWidth > 0 && lineWidth + cw > maxWidth) {
                lines++
                lineWidth = 0
            }
            lineWidth += cw
        }
        return lines
    }
}
