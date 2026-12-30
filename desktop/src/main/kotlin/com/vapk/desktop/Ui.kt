package com.vapk.desktop

import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.FlatDarkLaf
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dialog
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Insets
import java.awt.LayoutManager
import java.awt.RenderingHints
import java.awt.Window
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.font.FontRenderContext
import java.awt.font.LineBreakMeasurer
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.text.AttributedString
import java.text.BreakIterator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonModel
import javax.swing.Icon
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSeparator
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.border.EmptyBorder
import javax.swing.text.JTextComponent

/**
 * Windows design system per docs/WINDOWS_UI_DESIGN_SPEC_2026-12-30.md.
 * All pages share these tokens and components; pages must not define their own palette.
 */
object Ui {
    // ---------- Color tokens (spec §6.1) ----------
    val BG = Color(0x10, 0x14, 0x18)            // Canvas
    val SIDEBAR = Color(0x0B, 0x10, 0x16)
    val SURFACE = Color(0x17, 0x20, 0x2B)
    val SURFACE_ALT = Color(0x1D, 0x28, 0x36)
    val SURFACE_HOVER = Color(0x24, 0x31, 0x40)
    val SURFACE_PRESSED = Color(0x12, 0x1A, 0x24)
    val FIELD = Color(0x0D, 0x15, 0x1E)
    val BORDER = Color(0x2C, 0x3A, 0x4B)
    val BORDER_STRONG = Color(0x40, 0x54, 0x6B)
    val TEXT = Color(0xF2, 0xF5, 0xF8)
    val TEXT_SECONDARY = Color(0xB8, 0xC3, 0xD0)
    val TEXT_TERTIARY = Color(0x88, 0x96, 0xA6)
    val DISABLED = Color(0x5F, 0x6B, 0x79)
    val ACCENT = Color(0x5B, 0x8D, 0xEF)
    val ACCENT_STRONG = Color(0x3E, 0x76, 0xE0)
    val ACCENT_SOFT = Color(0x1E, 0x35, 0x58)
    val SUCCESS = Color(0x4E, 0xC9, 0x8B)
    val SUCCESS_SOFT = Color(0x17, 0x33, 0x26)
    val WARNING = Color(0xE8, 0xBC, 0x5B)
    val WARNING_SOFT = Color(0x3A, 0x2F, 0x18)
    val DANGER = Color(0xE5, 0x64, 0x6C)
    val DANGER_SOFT = Color(0x3B, 0x1D, 0x22)
    val FOCUS_RING = Color(0x9C, 0xBC, 0xFF)

    // Compatibility aliases used in a few tests/helpers
    val CARD get() = SURFACE
    val MUTED get() = TEXT_TERTIARY
    val GREEN get() = SUCCESS

    // ---------- Spacing (spec §6.3) ----------
    const val SPACE_4 = 4
    const val SPACE_8 = 8
    const val SPACE_12 = 12
    const val SPACE_16 = 16
    const val SPACE_24 = 24
    const val SPACE_32 = 32
    const val CONTENT_MAX_WIDTH = 1200

    // ---------- Fonts (spec §6.2) ----------
    @Volatile private var resolvedFontFamily: String? = null
    @Volatile private var resolvedMonoFamily: String? = null

    private fun availableFamilies(): Set<String> = runCatching {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
    }.getOrDefault(emptySet())

    private fun preferredFamily(candidates: List<String>): String {
        val available = availableFamilies()
        return candidates.firstOrNull { it in available } ?: candidates.last()
    }

    private fun fontFamily(): String = resolvedFontFamily ?: preferredFamily(
        listOf("Microsoft YaHei UI", "Microsoft YaHei", "Noto Sans CJK SC", "PingFang SC", "Segoe UI", "Dialog")
    ).also { resolvedFontFamily = it }

    private fun monoFamily(): String = resolvedMonoFamily ?: preferredFamily(
        listOf("Cascadia Mono", "Consolas", "JetBrains Mono", "DejaVu Sans Mono", "Monospaced")
    ).also { resolvedMonoFamily = it }

    fun font(size: Int, bold: Boolean = false): Font =
        Font(fontFamily(), if (bold) Font.BOLD else Font.PLAIN, size)

    fun monoFont(size: Int = 12, bold: Boolean = false): Font =
        Font(monoFamily(), if (bold) Font.BOLD else Font.PLAIN, size)

    // Semantic typography helpers
    fun metricFont(): Font = font(28, true)
    fun h1Font(): Font = font(22, true)
    fun h2Font(): Font = font(15, true)
    fun metricMFont(): Font = font(18, true)
    fun bodyFont(bold: Boolean = false): Font = font(13, bold)
    fun smallFont(bold: Boolean = false): Font = font(12, bold)

    // ---------- Theme install ----------
    @Volatile private var themeInstalled = false

    fun installTheme() {
        if (themeInstalled) return
        synchronized(this) {
            if (themeInstalled) return
            runCatching { FlatDarkLaf.setup() }
            runCatching {
                JFrame.setDefaultLookAndFeelDecorated(true)
                JDialog.setDefaultLookAndFeelDecorated(true)
            }
            fun put(key: String, value: Any) {
                runCatching { UIManager.put(key, value) }
            }
            val defaults = linkedMapOf(
                "Panel.background" to BG,
                "Panel.foreground" to TEXT,
                "Viewport.background" to BG,
                "ScrollPane.background" to BG,
                "Label.foreground" to TEXT,
                "Label.disabledForeground" to DISABLED,
                "TextField.background" to FIELD,
                "TextField.foreground" to TEXT,
                "TextField.caretForeground" to TEXT,
                "TextField.inactiveForeground" to TEXT_TERTIARY,
                "TextField.selectionBackground" to ACCENT_SOFT,
                "TextField.selectionForeground" to TEXT,
                "FormattedTextField.background" to FIELD,
                "FormattedTextField.foreground" to TEXT,
                "PasswordField.background" to FIELD,
                "PasswordField.foreground" to TEXT,
                "TextArea.background" to FIELD,
                "TextArea.foreground" to TEXT,
                "TextPane.background" to FIELD,
                "TextPane.foreground" to TEXT,
                "List.background" to BG,
                "List.foreground" to TEXT,
                "List.selectionBackground" to SURFACE_HOVER,
                "List.selectionForeground" to TEXT,
                "ComboBox.background" to FIELD,
                "ComboBox.foreground" to TEXT,
                "ComboBox.selectionBackground" to ACCENT_SOFT,
                "ComboBox.selectionForeground" to TEXT,
                "Button.background" to SURFACE,
                "Button.foreground" to TEXT,
                "Button.disabledBackground" to SURFACE,
                "Button.disabledText" to DISABLED,
                "ToggleButton.background" to SURFACE,
                "ToggleButton.foreground" to TEXT,
                "ToggleButton.disabledText" to DISABLED,
                "CheckBox.background" to BG,
                "CheckBox.foreground" to TEXT,
                "CheckBox.disabledText" to DISABLED,
                "RadioButton.background" to BG,
                "RadioButton.foreground" to TEXT,
                "PopupMenu.background" to SURFACE_ALT,
                "PopupMenu.foreground" to TEXT,
                "MenuItem.background" to SURFACE_ALT,
                "MenuItem.foreground" to TEXT,
                "MenuItem.selectionBackground" to SURFACE_HOVER,
                "MenuItem.selectionForeground" to TEXT,
                "ToolTip.background" to SURFACE_ALT,
                "ToolTip.foreground" to TEXT,
                "OptionPane.background" to BG,
                "OptionPane.messageForeground" to TEXT,
                "ScrollBar.background" to BG,
                "ScrollBar.thumb" to BORDER_STRONG,
                "ScrollBar.track" to BG,
                "Component.arc" to 6,
                "Button.arc" to 6,
                "TextComponent.arc" to 6,
                "CheckBox.arc" to 4,
                "Component.focusWidth" to 1,
                "Component.innerFocusWidth" to 1,
                "Component.focusColor" to FOCUS_RING,
                "Button.focusedBorderColor" to FOCUS_RING,
                "Component.borderColor" to BORDER,
                "Component.disabledBorderColor" to BORDER,
                "Component.focusedBorderColor" to FOCUS_RING,
                "ScrollBar.showButtons" to false,
                "ScrollBar.width" to 10,
                "ScrollBar.thumbArc" to 10,
                "TitlePane.background" to SIDEBAR,
                "TitlePane.foreground" to TEXT,
                "TitlePane.inactiveBackground" to SIDEBAR,
                "TitlePane.inactiveForeground" to TEXT_TERTIARY,
                "TitlePane.unifiedBackground" to false,
            )
            defaults.forEach { (k, v) -> put(k, v) }
            put("defaultFont", font(13))
            put("Button.font", font(13))
            put("Label.font", font(13))
            put("TextField.font", font(13))
            put("TextArea.font", font(13))
            put("ComboBox.font", font(13))
            put("CheckBox.font", font(13))
            put("MenuItem.font", font(13))
            put("PopupMenu.font", font(13))
            put("ToolTip.font", font(12))
            put("OptionPane.messageFont", font(13))
            themeInstalled = true
        }
    }

    // ---------- Icons (real PNG assets/tinted) ----------
    private val iconCache = ConcurrentHashMap<String, ImageIcon>()
    private val sourceIconCache = ConcurrentHashMap<String, BufferedImage>()

    fun icon(name: String, size: Int = 20, color: Color = TEXT): Icon {
        val key = "$name|$size|${color.rgb}"
        return iconCache.getOrPut(key) {
            val source = loadIconSource(name, size)
            if (source == null) {
                ImageIcon()
            } else {
                val out = BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_ARGB)
                val g = out.createGraphics()
                g.composite = AlphaComposite.SrcOver
                g.drawImage(source, 0, 0, null)
                g.composite = AlphaComposite.SrcIn
                g.color = color
                g.fillRect(0, 0, out.width, out.height)
                g.dispose()
                ImageIcon(out)
            }
        }
    }

    private fun loadIconSource(name: String, size: Int): BufferedImage? {
        val actual = if (size <= 16) 16 else 20
        val key = "$name-$actual"
        sourceIconCache[key]?.let { return it }
        val stream = Ui::class.java.getResourceAsStream("/icons/$key.png") ?: return null
        val loaded = runCatching { ImageIO.read(stream) }.getOrNull() ?: return null
        val normalized = if (size == actual) loaded else {
            val scaled = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
            val g = scaled.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(loaded, 0, 0, size, size, null)
            g.dispose()
            scaled
        }
        sourceIconCache[key] = normalized
        return normalized
    }

    fun brandIconImage(size: Int): BufferedImage {
        val out = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        val loaded = runCatching {
            Ui::class.java.getResourceAsStream("/vapk-icon.png")?.use { ImageIO.read(it) }
        }.getOrNull()
        if (loaded != null) {
            g.drawImage(loaded, 0, 0, size, size, null)
        } else {
            g.color = ACCENT_STRONG
            g.fillRoundRect(0, 0, size, size, size / 4, size / 4)
            g.color = Color.WHITE
            g.font = font((size * 0.55).toInt(), true)
            val fm = g.fontMetrics
            g.drawString("V", (size - fm.stringWidth("V")) / 2, (size + fm.ascent - fm.descent) / 2)
        }
        g.dispose()
        return out
    }

    fun brandIcon(size: Int): java.awt.Image = brandIconImage(size)

    fun dotIcon(color: Color, diameter: Int): Icon = object : Icon {
        override fun getIconWidth(): Int = diameter
        override fun getIconHeight(): Int = diameter
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = color
            g2.fillOval(x, y, diameter, diameter)
            g2.dispose()
        }
    }

    fun dot(color: Color, diameter: Int = 8): JLabel = JLabel(dotIcon(color, diameter)).apply {
        isOpaque = false
        verticalAlignment = SwingConstants.CENTER
    }

    // ---------- Text components (automatic wrapping, selectable when needed) ----------
    fun label(text: String, size: Int = 13, color: Color = TEXT, bold: Boolean = false): JLabel =
        JLabel(text).apply {
            font = font(size, bold)
            foreground = color
            alignmentX = Component.LEFT_ALIGNMENT
            isOpaque = false
        }

    fun wrapText(
        text: String = "",
        size: Int = 13,
        color: Color = TEXT_SECONDARY,
        bold: Boolean = false,
        selectable: Boolean = false,
    ): JTextArea = WrapTextArea(text, size, color, bold, selectable)

    fun hintBlock(text: String = ""): JTextArea = wrapText(text, 12, TEXT_TERTIARY)

    fun hint(text: String): JLabel = label(text, 12, TEXT_TERTIARY)

    fun errorText(text: String = ""): JTextArea = wrapText(text, 12, DANGER, selectable = true)

    /** Read-only code/log/protocol text area with selectable text. */
    fun readOnlyTextArea(
        text: String = "",
        lineWrap: Boolean = false,
        fontSize: Int = 12,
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

    // ---------- Layout containers ----------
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

    /** Stretching row container for BoxLayout columns (height stays content-driven). */
    fun row(layout: LayoutManager = BorderLayout()): JPanel = object : JPanel(layout) {
        init {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    fun flowRow(hgap: Int = SPACE_8, vgap: Int = SPACE_8, align: Int = FlowLayout.LEFT): JPanel =
        WrapPanel(WrapLayout(align, hgap, vgap)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }

    /**
     * Single-row container that centers its children vertically (and optionally horizontally).
     * Swing's FlowLayout pins children to the top when the row is taller than its content, which
     * makes nav items / toolbar buttons look off-center in fixed-height rows.
     */
    private class CenterRowLayout(
        private val hgap: Int,
        private val center: Boolean,
    ) : LayoutManager {
        override fun addLayoutComponent(name: String?, comp: Component?) {}
        override fun removeLayoutComponent(comp: Component?) {}

        private fun visible(parent: java.awt.Container): List<Component> =
            (0 until parent.componentCount).map { parent.getComponent(it) }.filter { it.isVisible }

        override fun preferredLayoutSize(parent: java.awt.Container): Dimension {
            val insets = parent.insets
            val kids = visible(parent)
            val contentW = kids.sumOf { it.preferredSize.width } + hgap * (kids.size - 1).coerceAtLeast(0)
            val contentH = kids.maxOfOrNull { it.preferredSize.height } ?: 0
            return Dimension(contentW + insets.left + insets.right, contentH + insets.top + insets.bottom)
        }

        override fun minimumLayoutSize(parent: java.awt.Container): Dimension = preferredLayoutSize(parent)

        override fun layoutContainer(parent: java.awt.Container) {
            val insets = parent.insets
            val kids = visible(parent)
            if (kids.isEmpty()) return
            val dims = kids.map { it.preferredSize }
            val totalW = dims.sumOf { it.width } + hgap * (kids.size - 1).coerceAtLeast(0)
            val maxH = dims.maxOf { it.height }
            val availW = (parent.width - insets.left - insets.right).coerceAtLeast(0)
            var x = if (center) insets.left + (availW - totalW) / 2 else insets.left
            val availH = (parent.height - insets.top - insets.bottom).coerceAtLeast(0)
            val top = insets.top + (availH - maxH) / 2
            for (i in kids.indices) {
                val d = dims[i]
                kids[i].setBounds(x, top + (maxH - d.height) / 2, d.width, d.height)
                x += d.width + hgap
            }
        }
    }

    fun centerRowLayout(hgap: Int = SPACE_8, center: Boolean = false): LayoutManager =
        CenterRowLayout(hgap, center)

    /** Stretching single-row container with vertical centering; [center] also centers horizontally. */
    fun centerRow(hgap: Int = SPACE_8, center: Boolean = false): JPanel =
        object : JPanel(CenterRowLayout(hgap, center)) {
            override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
        }.apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }

    /** Rounded surface container with configurable layout (Surface + 1px Border + radius 10). */
    fun surfacePanel(layout: LayoutManager): JPanel = SurfacePanel().apply {
        this.layout = layout
    }

    /** Standard surface card (Surface + 1px Border + radius 10 + padding 16). */
    fun card(title: String? = null): JPanel = SurfacePanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        if (!title.isNullOrBlank()) {
            add(label(title, 15, TEXT, true))
            add(spacer(12))
        }
    }

    fun card(title: String? = null, build: (JPanel) -> Unit): JPanel {
        val c = card(title)
        build(c)
        return c
    }

    fun spacer(height: Int): Component = Box.createVerticalStrut(height)

    fun hspacer(width: Int): Component = Box.createHorizontalStrut(width)

    fun divider(): JSeparator = JSeparator(SwingConstants.HORIZONTAL).apply {
        foreground = BORDER
        background = BORDER
        maximumSize = Dimension(Int.MAX_VALUE, 1)
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun paddedScroll(
        content: JComponent,
        padding: Insets = Insets(0, 24, 24, 24),
    ): JScrollPane {
        val wrapper = ScrollablePanel(BorderLayout()).apply {
            background = BG
            border = EmptyBorder(padding)
            add(content, BorderLayout.NORTH)
        }
        return JScrollPane(wrapper).apply {
            border = null
            viewport.background = BG
            background = BG
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            verticalScrollBar.unitIncrement = 16
            viewport.isOpaque = true
        }
    }

    fun scroll(content: JComponent): JScrollPane = paddedScroll(content, Insets(0, 0, 0, 0))

    // ---------- Buttons / controls ----------
    fun button(
        text: String,
        primary: Boolean = false,
        ghost: Boolean = false,
        danger: Boolean = false,
        iconName: String? = null,
        onClick: () -> Unit,
    ): JButton = JButton(text).apply {
        font = font(13, primary || danger)
        isFocusPainted = true
        isFocusable = true
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        alignmentX = Component.LEFT_ALIGNMENT
        when {
            primary -> {
                background = ACCENT_STRONG
                foreground = Color.WHITE
            }
            danger -> {
                background = DANGER_SOFT
                foreground = DANGER
            }
            ghost -> {
                background = Color(0, 0, 0, 0)
                foreground = TEXT_SECONDARY
                isContentAreaFilled = false
                isBorderPainted = false
            }
            else -> {
                background = SURFACE
                foreground = TEXT
            }
        }
        if (!iconName.isNullOrBlank()) {
            icon = icon(iconName, 16, if (primary) Color.WHITE else if (danger) DANGER else TEXT_SECONDARY)
            iconTextGap = 6
        }
        border = if (ghost) EmptyBorder(8, 10, 8, 10) else BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(if (primary) ACCENT_STRONG else if (danger) DANGER else BORDER, 1, true),
            EmptyBorder(8, 14, 8, 14),
        )
        addActionListener { onClick() }
    }

    fun iconButton(
        iconName: String,
        tooltip: String,
        size: Int = 32,
        color: Color = TEXT_SECONDARY,
        ghost: Boolean = true,
        onClick: () -> Unit,
    ): JButton = JButton(icon(iconName, if (size <= 32) 16 else 20, color)).apply {
        this.toolTipText = tooltip
        runCatching { accessibleContext.accessibleName = tooltip }
        preferredSize = Dimension(size, size)
        minimumSize = Dimension(size, size)
        maximumSize = Dimension(size, size)
        isFocusPainted = true
        isFocusable = true
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        isContentAreaFilled = !ghost
        isBorderPainted = !ghost
        if (!ghost) {
            background = SURFACE
            border = BorderFactory.createLineBorder(BORDER, 1, true)
        }
        addActionListener { onClick() }
    }

    fun fullButton(text: String, primary: Boolean = false, onClick: () -> Unit): JButton =
        button(text, primary = primary, onClick = onClick).apply {
            horizontalAlignment = SwingConstants.LEFT
            maximumSize = Dimension(Int.MAX_VALUE, 36)
        }

    fun smallButton(text: String, ghost: Boolean = false, onClick: () -> Unit): JButton =
        button(text, ghost = ghost, onClick = onClick).apply {
            font = font(12)
            border = if (ghost) EmptyBorder(6, 8, 6, 8) else BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER, 1, true),
                EmptyBorder(6, 10, 6, 10),
            )
        }

    fun dangerButton(text: String, onClick: () -> Unit): JButton = button(text, danger = true, onClick = onClick)

    fun field(value: String = "", placeholder: String? = null, monospace: Boolean = false): JTextField =
        JTextField(value).apply {
            font = if (monospace) monoFont(12) else font(13)
            foreground = TEXT
            background = FIELD
            caretColor = TEXT
            selectionColor = ACCENT_SOFT
            selectedTextColor = TEXT
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER, 1, true),
                EmptyBorder(8, 10, 8, 10),
            )
            maximumSize = Dimension(Int.MAX_VALUE, 36)
            minimumSize = Dimension(120, 36)
            preferredSize = Dimension(200, 36)
            alignmentX = Component.LEFT_ALIGNMENT
            if (!placeholder.isNullOrBlank()) {
                putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, placeholder)
            }
        }

    fun combo(items: List<String>, selected: Int = 0): JComboBox<String> =
        JComboBox(items.toTypedArray()).apply {
            selectedIndex = selected.coerceIn(0, (items.size - 1).coerceAtLeast(0))
            font = font(13)
            foreground = TEXT
            background = FIELD
            maximumSize = Dimension(Int.MAX_VALUE, 36)
            preferredSize = Dimension(200, 36)
            alignmentX = Component.LEFT_ALIGNMENT
        }

    fun fieldBlock(title: String, input: JComponent, hintText: String? = null, error: JTextArea? = null): JPanel {
        val p = object : JPanel() {
            init {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                isOpaque = false
                alignmentX = Component.LEFT_ALIGNMENT
            }
            override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
        }
        val titleLabel = label(title, 13, TEXT, true)
        titleLabel.border = EmptyBorder(0, 0, 6, 0)
        p.add(titleLabel)
        input.alignmentX = Component.LEFT_ALIGNMENT
        p.add(input)
        if (!hintText.isNullOrBlank()) {
            p.add(spacer(6))
            p.add(hintBlock(hintText))
        }
        if (error != null) {
            p.add(spacer(4))
            p.add(error)
            error.isVisible = false
        }
        return p
    }

    fun badge(text: String, tone: Tone = Tone.NEUTRAL): BadgeLabel = BadgeLabel(text, tone)

    enum class Tone(val fg: Color, val bg: Color) {
        NEUTRAL(TEXT_TERTIARY, SURFACE_ALT),
        ACCENT(Ui.ACCENT, Ui.ACCENT_SOFT),
        SUCCESS(Ui.SUCCESS, Ui.SUCCESS_SOFT),
        WARNING(Ui.WARNING, Ui.WARNING_SOFT),
        DANGER(Ui.DANGER, Ui.DANGER_SOFT),
    }

    class BadgeLabel(text: String, var tone: Tone = Tone.NEUTRAL) : JLabel(text) {
        init {
            font = Ui.font(11, true)
            isOpaque = false
            border = EmptyBorder(2, 8, 2, 8)
            alignmentX = Component.LEFT_ALIGNMENT
            updateColors()
        }

        fun setBadge(text: String, tone: Tone = this.tone) {
            this.text = text
            this.tone = tone
            updateColors()
        }

        private fun updateColors() {
            foreground = tone.fg
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = tone.bg
            g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), height.toFloat(), height.toFloat()))
            g2.dispose()
            super.paintComponent(g)
        }
    }

    /** Real switch control (40x22) with keyboard/focus support. */
    class Switch(selected: Boolean = false) : JComponent() {
        var selected: Boolean = selected
            set(value) {
                if (field != value) {
                    field = value
                    repaint()
                    onChanged?.invoke(value)
                }
            }
        var onChanged: ((Boolean) -> Unit)? = null
        var enabledColor: Color = ACCENT
        var disabledColor: Color = BORDER_STRONG
        private var hovered = false

        init {
            preferredSize = Dimension(40, 22)
            minimumSize = Dimension(40, 22)
            maximumSize = Dimension(40, 22)
            isOpaque = false
            isFocusable = true
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent?) {
                    if (isEnabled) toggle()
                }
                override fun mouseEntered(e: MouseEvent?) { hovered = true; repaint() }
                override fun mouseExited(e: MouseEvent?) { hovered = false; repaint() }
            })
        }

        fun toggle() {
            selected = !selected
            requestFocusInWindow()
        }

        override fun getPreferredSize(): Dimension = Dimension(40, 22)

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val trackColor = when {
                !isEnabled -> SURFACE_ALT
                selected -> if (hovered) ACCENT else enabledColor
                else -> if (hovered) BORDER_STRONG else disabledColor
            }
            g2.color = trackColor
            g2.fillRoundRect(0, 1, 40, 20, 20, 20)
            val knobX = if (selected) 20 else 2
            g2.color = if (isEnabled) Color.WHITE else DISABLED
            g2.fillOval(knobX + 2, 3, 16, 16)
            if (hasFocus()) {
                g2.color = FOCUS_RING
                g2.stroke = BasicStroke(2f)
                g2.drawRoundRect(1, 1, 38, 19, 19, 19)
            }
            g2.dispose()
        }
    }

    fun switch(selected: Boolean, onChanged: ((Boolean) -> Unit)? = null): Switch =
        Switch(selected).apply { this.onChanged = onChanged }

    /** Simple setting row: title + description on the left, switch on the right. */
    fun switchRow(
        title: String,
        description: String = "",
        selected: Boolean,
        onChanged: (Boolean) -> Unit,
    ): Pair<JPanel, Switch> {
        val row = object : JPanel(BorderLayout(16, 0)) {
            init {
                isOpaque = false
                border = EmptyBorder(12, 0, 12, 0)
                alignmentX = Component.LEFT_ALIGNMENT
            }
            override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
        }
        val text = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(label(title, 13, TEXT, true))
            if (description.isNotBlank()) {
                add(spacer(2))
                add(hintBlock(description))
            }
        }
        val sw = switch(selected, onChanged)
        val swWrap = JPanel(java.awt.GridBagLayout()).apply {
            isOpaque = false
            add(sw)
        }
        row.add(text, BorderLayout.CENTER)
        row.add(swWrap, BorderLayout.EAST)
        return row to sw
    }

    // ---------- Dialogs ----------
    data class DialogButton(
        val text: String,
        val primary: Boolean = false,
        val danger: Boolean = false,
        val onClick: (() -> Unit)? = null,
    )

    fun dialog(
        owner: Component?,
        title: String,
        content: JComponent,
        buttons: List<DialogButton> = listOf(DialogButton("关闭")),
        width: Int = 520,
        scrollable: Boolean = true,
        resizable: Boolean = false,
    ): JDialog {
        val ownerWindow = ownerWindow(owner)
        val dlg = JDialog(ownerWindow, title, Dialog.ModalityType.APPLICATION_MODAL)
        dlg.isUndecorated = true
        dlg.defaultCloseOperation = JDialog.DISPOSE_ON_CLOSE
        val root = JPanel(BorderLayout()).apply {
            background = BG
            border = BorderFactory.createLineBorder(BORDER, 1)
        }
        val header = JPanel(BorderLayout()).apply {
            background = SURFACE_ALT
            border = EmptyBorder(12, 16, 12, 10)
        }
        val titleLabel = label(title, 16, TEXT, true)
        header.add(titleLabel, BorderLayout.CENTER)
        val close = iconButton("close", "关闭", size = 28) { dlg.dispose() }
        header.add(close, BorderLayout.EAST)
        // Drag support for custom undecorated dialog
        var dragOffset: java.awt.Point? = null
        header.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) { dragOffset = e.point }
            override fun mouseReleased(e: MouseEvent) { dragOffset = null }
        })
        header.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseDragged(e: MouseEvent) {
                val off = dragOffset
                if (off != null) {
                    val onScreen = e.locationOnScreen
                    dlg.setLocation(onScreen.x - off.x, onScreen.y - off.y)
                }
            }
        })
        root.add(header, BorderLayout.NORTH)
        val body: JComponent = if (scrollable) paddedScroll(content, Insets(16, 20, 12, 20)) else content
        root.add(body, BorderLayout.CENTER)
        val footer = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
            background = BG
            border = EmptyBorder(10, 16, 14, 16)
        }
        var primaryButton: JButton? = null
        var firstSafeButton: JButton? = null
        val hasDanger = buttons.any { it.danger }
        buttons.forEach { spec ->
            val action = { if (spec.onClick != null) spec.onClick.invoke() else dlg.dispose() }
            val btn = if (spec.primary || spec.danger) {
                button(spec.text, primary = spec.primary, danger = spec.danger && !spec.primary) { action() }
            } else {
                button(spec.text) { action() }
            }
            if (spec.primary && !spec.danger) primaryButton = btn
            if (!spec.danger && !spec.primary && firstSafeButton == null) firstSafeButton = btn
            footer.add(btn)
        }
        root.add(footer, BorderLayout.SOUTH)
        dlg.contentPane = root
        dlg.rootPane.defaultButton = if (!hasDanger) primaryButton else null
        dlg.rootPane.putClientProperty("JRootPane.defaultButton", if (!hasDanger) primaryButton else null)
        val esc = object : AbstractAction() { override fun actionPerformed(e: ActionEvent?) { dlg.dispose() } }
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "esc")
        root.actionMap.put("esc", esc)
        val screen = runCatching {
            java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        }.getOrNull() ?: java.awt.Rectangle(0, 0, 1280, 800)
        val parentBounds = ownerWindow?.bounds
        val maxW = minOf(
            (screen.width * 0.85).toInt(),
            parentBounds?.let { (it.width * 0.9).toInt() } ?: (screen.width * 0.85).toInt(),
        ).coerceAtLeast(360)
        val targetW = width.coerceIn(360, maxW)
        // Compute preferred height with a provisional width so wrapped content measures correctly.
        root.setSize(targetW, 300)
        body.preferredSize = Dimension(targetW, body.preferredSize.height)
        val natural = root.preferredSize
        val maxH = minOf(
            (screen.height * 0.85).toInt(),
            parentBounds?.let { (it.height * 0.9).toInt() } ?: (screen.height * 0.85).toInt(),
        ).coerceAtLeast(320)
        val targetH = natural.height.coerceIn(220, maxH)
        dlg.setSize(targetW, targetH)
        dlg.minimumSize = Dimension(minOf(360, targetW), minOf(220, targetH))
        if (resizable) dlg.isResizable = true
        dlg.setLocationRelativeTo(ownerWindow)
        val focusTarget = if (hasDanger) firstSafeButton else primaryButton
        if (focusTarget != null) {
            dlg.addWindowListener(object : WindowAdapter() {
                override fun windowOpened(e: WindowEvent?) { focusTarget.requestFocusInWindow() }
            })
        }
        return dlg
    }

    private fun ownerWindow(owner: Component?): Window? = when (owner) {
        null -> null
        is Window -> owner
        else -> SwingUtilities.getWindowAncestor(owner)
    }

    fun showMessage(owner: Component?, message: String, title: String = "提示") {
        val body = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(wrapText(message, 13, TEXT, selectable = true))
        }
        val dlg = dialog(owner, title, body, listOf(DialogButton("知道了", primary = true)), width = 440)
        dlg.isVisible = true
    }

    fun showConfirm(
        owner: Component?,
        message: String,
        title: String = "确认",
        confirmText: String = "确认",
        danger: Boolean = false,
    ): Boolean {
        var confirmed = false
        val body = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(wrapText(message, 13, TEXT, selectable = true))
        }
        var dlgRef: JDialog? = null
        val cancel = DialogButton("取消", onClick = { dlgRef?.dispose() })
        val ok = DialogButton(confirmText, primary = !danger, danger = danger, onClick = {
            confirmed = true
            dlgRef?.dispose()
        })
        val dlg = dialog(owner, title, body, listOf(cancel, ok), width = 440)
        dlgRef = dlg
        dlg.isVisible = true
        return confirmed
    }

    // ---------- Text helpers ----------
    fun truncateMiddle(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        if (maxChars == 1) return "…"
        val available = maxChars - 1
        val head = (available + 1) / 2
        val tail = available - head
        return text.take(head) + "…" + if (tail > 0) text.takeLast(tail) else ""
    }

    fun ellipsizeMiddle(text: String, maxChars: Int): String = truncateMiddle(text, maxChars)

    fun ellipsizeToWidth(text: String, fm: FontMetrics, width: Int, middle: Boolean = false): String {
        if (width <= 0 || text.isEmpty()) return ""
        if (fm.stringWidth(text) <= width) return text
        val ell = "…"
        val ew = fm.stringWidth(ell)
        if (ew >= width) return ell
        if (!middle) {
            var lo = 0
            var hi = text.length
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                if (fm.stringWidth(text.substring(0, mid)) + ew <= width) lo = mid else hi = mid - 1
            }
            return text.substring(0, lo) + ell
        }
        var left = (text.length - 1) / 2
        var right = text.length - 1 - left
        while (left > 0 && right > 0) {
            val s = text.substring(0, left) + ell + text.takeLast(right)
            if (fm.stringWidth(s) <= width) return s
            if (left >= right) left-- else right--
        }
        return ell
    }

    fun tooltipText(text: String, maxChars: Int = 160): String =
        if (text.length <= maxChars) text else truncateMiddle(text, maxChars)

    fun <T : JComponent> withTooltip(component: T, text: String): T {
        component.toolTipText = text
        return component
    }

    fun copyToClipboard(text: String) {
        runCatching {
            java.awt.Toolkit.getDefaultToolkit().systemClipboard
                .setContents(java.awt.datatransfer.StringSelection(text), null)
        }
    }
}

private open class SurfacePanel : JPanel() {
    init {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        border = EmptyBorder(Ui.SPACE_16, Ui.SPACE_16, Ui.SPACE_16, Ui.SPACE_16)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = Ui.SURFACE
        g2.fill(RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, 20f, 20f))
        g2.color = Ui.BORDER
        g2.stroke = BasicStroke(1f)
        g2.draw(RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, 20f, 20f))
        g2.dispose()
        super.paintComponent(g)
    }

    override fun getMaximumSize(): Dimension =
        Dimension(Int.MAX_VALUE, super.getPreferredSize().height)
}

/** JTextArea that measures wrapped height using LineBreakMeasurer and follows parent width. */
private class WrapTextArea(
    text: String,
    size: Int,
    color: Color,
    bold: Boolean,
    selectable: Boolean,
) : JTextArea(text) {
    private var lastWidth = -1

    init {
        font = Ui.font(size, bold)
        foreground = color
        isOpaque = false
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        border = null
        margin = Insets(0, 0, 0, 0)
        alignmentX = Component.LEFT_ALIGNMENT
        isFocusable = selectable
        cursor = if (selectable) Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR) else Cursor.getDefaultCursor()
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                if (width != lastWidth) {
                    lastWidth = width
                    revalidate()
                }
            }
        })
    }

    override fun getPreferredSize(): Dimension {
        val avail = resolveWidth()
        val fm = getFontMetrics(font)
        val wrapped = wrapHeight(text, font, avail)
        val h = (wrapped + fm.descent + 2).coerceAtLeast(fm.height)
        return Dimension(avail.coerceAtMost(MAX_TEXT_WIDTH), h)
    }

    override fun getMaximumSize(): Dimension =
        Dimension(Int.MAX_VALUE, getPreferredSize().height)

    override fun getMinimumSize(): Dimension = Dimension(60, getPreferredSize().height)

    private fun resolveWidth(): Int {
        var p = parent
        while (p != null) {
            if (p.width > 0) {
                val insets = if (p is JComponent) p.insets else Insets(0, 0, 0, 0)
                val w = p.width - insets.left - insets.right
                if (w > 0) return w.coerceIn(60, MAX_TEXT_WIDTH)
            }
            p = p.parent
        }
        return 560
    }

    private fun wrapHeight(text: String, font: Font, width: Int): Int {
        if (text.isEmpty()) return font.size + 4
        val frc = FontRenderContext(null, true, true)
        val attr = AttributedString(text)
        attr.addAttribute(TextAttribute.FONT, font)
        val measurer = LineBreakMeasurer(attr.iterator, BreakIterator.getLineInstance(Locale.CHINA), frc)
        var total = 0f
        var lines = 0
        while (measurer.position < text.length && lines < 200) {
            val layout = measurer.nextLayout(width.coerceAtLeast(20).toFloat()) ?: break
            total += layout.ascent + layout.descent + layout.leading
            lines++
        }
        return total.toInt().coerceAtLeast(font.size + 4)
    }

    companion object {
        private const val MAX_TEXT_WIDTH = 680
    }
}

