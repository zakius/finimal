package com.zakius.finimal.desktop

import com.zakius.finimal.Account
import com.zakius.finimal.App
import com.zakius.finimal.AppCache
import com.zakius.finimal.LibraryEntry
import com.zakius.finimal.ListSnapshots
import com.zakius.finimal.Screen
import com.zakius.finimal.loadError
import com.zakius.finimal.seedLibrariesLastGood
import com.zakius.finimal.unreachable
import finimal.core.catching
import finimal.core.defaultPortFor
import finimal.core.isValidPort
import finimal.core.serverCandidates
import finimal.core.splitServerAddress
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.geom.Arc2D
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.util.UUID
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JPopupMenu
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.AbstractDocument
import javax.swing.text.AttributeSet
import javax.swing.text.DocumentFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind

internal class FastColors(
    val dark: Boolean,
    val surface: Color,
    val onSurface: Color,
    val onSurfaceVariant: Color,
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val outline: Color,
    val outlineVariant: Color,
    val surfaceVariant: Color,
    val error: Color,
    val hoverOverlay: Color,
    val disabledBg: Color,
    val disabledFg: Color,
) {
    companion object {
        fun of(dark: Boolean): FastColors = if (dark) {
            FastColors(
                dark = true,
                surface = Color(0x14, 0x12, 0x18),
                onSurface = Color(0xE6, 0xE0, 0xE9),
                onSurfaceVariant = Color(0xCA, 0xC4, 0xD0),
                primary = Color(0xD0, 0xBC, 0xFF),
                onPrimary = Color(0x38, 0x1E, 0x72),
                primaryContainer = Color(0x4F, 0x37, 0x8B),
                onPrimaryContainer = Color(0xEA, 0xDD, 0xFF),
                outline = Color(0x93, 0x8F, 0x99),
                outlineVariant = Color(0x49, 0x45, 0x4F),
                surfaceVariant = Color(0x49, 0x45, 0x4F),
                error = Color(0xF2, 0xB8, 0xB5),
                hoverOverlay = Color(0xE6, 0xE0, 0xE9, 0x14),
                disabledBg = Color(0xE6, 0xE0, 0xE9, 0x1F),
                disabledFg = Color(0xE6, 0xE0, 0xE9, 0x61),
            )
        } else {
            FastColors(
                dark = false,
                surface = Color(0xFE, 0xF7, 0xFF),
                onSurface = Color(0x1D, 0x1B, 0x20),
                onSurfaceVariant = Color(0x49, 0x45, 0x4F),
                primary = Color(0x67, 0x50, 0xA4),
                onPrimary = Color(0xFF, 0xFF, 0xFF),
                primaryContainer = Color(0xEA, 0xDD, 0xFF),
                onPrimaryContainer = Color(0x21, 0x00, 0x5D),
                outline = Color(0x79, 0x74, 0x7E),
                outlineVariant = Color(0xCA, 0xC4, 0xD0),
                surfaceVariant = Color(0xE7, 0xE0, 0xEC),
                error = Color(0xB3, 0x26, 0x1E),
                hoverOverlay = Color(0x1D, 0x1B, 0x20, 0x14),
                disabledBg = Color(0x1D, 0x1B, 0x20, 0x1F),
                disabledFg = Color(0x1D, 0x1B, 0x20, 0x61),
            )
        }
    }
}

internal object FastFonts {
    val sans28 = Font(Font.SANS_SERIF, Font.PLAIN, 28)
    val sans22 = Font(Font.SANS_SERIF, Font.PLAIN, 22)
    val sans16 = Font(Font.SANS_SERIF, Font.PLAIN, 16)
    val sans14 = Font(Font.SANS_SERIF, Font.PLAIN, 14)
    val sans14Bold = Font(Font.SANS_SERIF, Font.BOLD, 14)
    val sans12 = Font(Font.SANS_SERIF, Font.PLAIN, 12)

    /**
     * Pre-warms `libfontmanager`, FontConfig, Marlin shape rasterizer, and the primary text strikes off the EDT
     * after `sun.java2d.uiScale` is locked in, overlapping init with `JFrame` creation and X11 window mapping.
     */
    fun warm(uiScale: Double = 1.0) {
        val img = java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            if (uiScale > 1.0) g.scale(uiScale, uiScale)
            g.enableAntialiasing()
            g.font = sans22
            g.drawString("finimal", 0, 0)
            g.font = sans14Bold
            g.drawString("T", 0, 0)
            g.fill(Ellipse2D.Float(0f, 0f, 10f, 10f))
            g.stroke = BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.draw(Line2D.Float(0f, 0f, 5f, 5f))
        } finally {
            g.dispose()
        }
    }
}

private fun Graphics2D.enableAntialiasing() {
    setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
}

/**
 * Draws the 3 TopAppBar Material icons directly via Java2D geometry so cold start never calls
 * `Font.createFont(TRUETYPE_FONT, InputStream)` (which writes a temp file to `/tmp` and parses a TTF).
 */
private object FastVectorIcons {
    fun drawSearch(g: Graphics2D, cx: Float, cy: Float, color: Color) {
        g.color = color
        g.stroke = BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.draw(Ellipse2D.Float(cx - 8f, cy - 8f, 12.5f, 12.5f))
        g.draw(Line2D.Float(cx + 2.8f, cy + 2.8f, cx + 8f, cy + 8f))
    }

    fun drawSettings(g: Graphics2D, cx: Float, cy: Float, color: Color) {
        g.color = color
        val outer = Path2D.Float(Path2D.WIND_EVEN_ODD)
        val teeth = 8
        val step = (Math.PI * 2.0) / teeth
        val rOut = 9.4
        val rIn = 6.7
        for (i in 0 until teeth) {
            val a0 = i * step - 0.16
            val a1 = i * step + 0.16
            val a2 = i * step + 0.30
            val a3 = (i + 1) * step - 0.30
            val x0 = cx + (rOut * Math.cos(a0)).toFloat()
            val y0 = cy + (rOut * Math.sin(a0)).toFloat()
            if (i == 0) outer.moveTo(x0, y0) else outer.lineTo(x0, y0)
            outer.lineTo(cx + (rOut * Math.cos(a1)).toFloat(), cy + (rOut * Math.sin(a1)).toFloat())
            outer.lineTo(cx + (rIn * Math.cos(a2)).toFloat(), cy + (rIn * Math.sin(a2)).toFloat())
            outer.lineTo(cx + (rIn * Math.cos(a3)).toFloat(), cy + (rIn * Math.sin(a3)).toFloat())
        }
        outer.closePath()
        outer.append(Ellipse2D.Float(cx - 3.3f, cy - 3.3f, 6.6f, 6.6f), false)
        g.fill(outer)
    }

    fun drawMoreVert(g: Graphics2D, cx: Float, cy: Float, color: Color) {
        g.color = color
        val r = 2f
        g.fill(Ellipse2D.Float(cx - r, cy - 6f - r, r * 2f, r * 2f))
        g.fill(Ellipse2D.Float(cx - r, cy - r, r * 2f, r * 2f))
        g.fill(Ellipse2D.Float(cx - r, cy + 6f - r, r * 2f, r * 2f))
    }
}

/**
 * Single-component Java2D implementation of the Libraries screen rendered on cold start with zero Swing child widgets
 * (`JLabel`, `JScrollPane`, `MetalScrollBarUI`), zero `Font.createFont`, and zero Compose/Skiko/Coil/OkHttp/JSON.
 * Hands off to [ComposeHost] in the same [JFrame] on click.
 */
internal class LibrariesFastPanel(
    private var colors: FastColors,
    initialEntries: List<LibraryEntry>?,
    initialUserName: String?,
    private val onFirstPaint: () -> Unit,
    private val onNavigate: (Screen) -> Unit,
    private val onSessionExpired: () -> Unit,
) : JComponent() {

    private companion object {
        const val TOP_BAR_H = 64
        const val ROW_H = 68
        const val BTN_SIZE = 48
        const val RIGHT_PAD = 4
        const val ERROR_BAR_H = 44
    }

    private var entries: List<LibraryEntry>? = initialEntries
    private var avatarInitial: String = initialUserName.orEmpty().firstOrNull()?.uppercase() ?: "?"
    private var refreshErrorText: String? = null
    private var fullErrorTitle: String? = null
    private var fullErrorRaw: String? = null
    private var scrollY = 0
    private var hoverZone = -1 // -1=none, 0..3=top actions (search,settings,avatar,more), 100+i=row i, 200=retry
    private var spinnerAngle = 0.0
    private var spinnerTimer: Timer? = null
    private var retryRect = Rectangle()
    private var shortcutsAttached = false

    private var refreshJob: Job? = null
    private var firstPaintFired = false
    @Volatile private var disposed = false

    init {
        isOpaque = true
        background = colors.surface
        isFocusable = true

        if (entries == null) startSpinner()

        addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val next = hitTest(e.x, e.y)
                if (next != hoverZone) {
                    hoverZone = next
                    cursor = Cursor.getPredefinedCursor(if (next >= 0) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
                    repaint()
                }
            }
        })
        addMouseListener(object : MouseAdapter() {
            override fun mouseExited(e: MouseEvent) {
                if (hoverZone != -1) {
                    hoverZone = -1
                    cursor = Cursor.getDefaultCursor()
                    repaint()
                }
            }
            override fun mouseReleased(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                when (val hit = hitTest(e.x, e.y)) {
                    0 -> onNavigate(Screen.Library(null, "Search"))
                    1 -> onNavigate(Screen.Settings)
                    2 -> onNavigate(Screen.Accounts)
                    3 -> {
                        val menu = JPopupMenu().apply {
                            background = colors.surfaceVariant
                            border = BorderFactory.createLineBorder(colors.outlineVariant)
                        }
                        val refreshItem = JMenuItem("Refresh").apply {
                            background = colors.surfaceVariant
                            foreground = colors.onSurface
                            font = FastFonts.sans14
                            addActionListener { startRefresh() }
                        }
                        menu.add(refreshItem)
                        menu.show(this@LibrariesFastPanel, width - RIGHT_PAD - BTN_SIZE, TOP_BAR_H - 8)
                    }
                    200 -> {
                        refreshErrorText = null
                        if (entries == null) {
                            fullErrorTitle = null
                            fullErrorRaw = null
                            startSpinner()
                        }
                        repaint()
                        startRefresh()
                    }
                    else -> if (hit >= 100) {
                        val entry = entries?.getOrNull(hit - 100) ?: return
                        onNavigate(Screen.Library(entry.id, entry.name))
                    }
                }
            }
        })
        addMouseWheelListener { e ->
            val list = entries ?: return@addMouseWheelListener
            val contentH = height - TOP_BAR_H - (if (refreshErrorText != null) ERROR_BAR_H else 0)
            val maxScroll = maxOf(0, list.size * ROW_H - contentH)
            if (maxScroll > 0) {
                val next = (scrollY + e.wheelRotation * 48).coerceIn(0, maxScroll)
                if (next != scrollY) {
                    scrollY = next
                    repaint()
                }
            }
        }
    }

    /** Registers keyboard shortcuts (F5/Ctrl+R refresh, Ctrl+F/'/' search) after Frame 1 paints. */
    fun attachShortcuts() {
        if (shortcutsAttached) return
        shortcutsAttached = true
        bindShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), "refresh") { startRefresh() }
        bindShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_R, InputEvent.CTRL_DOWN_MASK), "refreshCtrl") { startRefresh() }
        bindShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_F, InputEvent.CTRL_DOWN_MASK), "searchCtrl") {
            onNavigate(Screen.Library(null, "Search"))
        }
        bindShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_SLASH, 0), "searchSlash") {
            onNavigate(Screen.Library(null, "Search"))
        }
    }

    fun updateColors(next: FastColors) {
        if (colors.dark == next.dark) return
        colors = next
        background = next.surface
        repaint()
    }

    private fun actionX(index: Int): Int = width - RIGHT_PAD - BTN_SIZE * (4 - index)

    private fun hitTest(x: Int, y: Int): Int {
        if (y in 8 until (8 + BTN_SIZE)) {
            for (i in 0..3) {
                val bx = actionX(i)
                if (x in bx until (bx + BTN_SIZE)) return i
            }
            return -1
        }
        if (retryRect.width > 0 && retryRect.contains(x, y)) return 200
        val list = entries
        val bottom = height - (if (refreshErrorText != null) ERROR_BAR_H else 0)
        if (list != null && list.isNotEmpty() && y in TOP_BAR_H until bottom) {
            val idx = (y - TOP_BAR_H + scrollY) / ROW_H
            if (idx in list.indices) return 100 + idx
        }
        return -1
    }

    private fun startSpinner() {
        if (spinnerTimer != null) return
        spinnerTimer = Timer(16) {
            spinnerAngle = (spinnerAngle + 6.0) % 360.0
            repaint()
        }.apply { start() }
    }

    private fun stopSpinner() {
        spinnerTimer?.stop()
        spinnerTimer = null
    }

    private fun bindShortcut(stroke: KeyStroke, name: String, action: () -> Unit) {
        getInputMap(WHEN_IN_FOCUSED_WINDOW).put(stroke, name)
        actionMap.put(name, object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = action()
        })
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g as Graphics2D
        g2.enableAntialiasing()
        val w = width
        val h = height

        g2.color = colors.surface
        g2.fillRect(0, 0, w, h)

        g2.font = FastFonts.sans22
        g2.color = colors.onSurface
        val titleFm = g2.fontMetrics
        g2.drawString("finimal", 16, (TOP_BAR_H - titleFm.height) / 2 + titleFm.ascent)

        for (i in 0..3) {
            val bx = actionX(i)
            val by = 8
            if (hoverZone == i) {
                g2.color = colors.hoverOverlay
                g2.fillOval(bx + 4, by + 4, BTN_SIZE - 8, BTN_SIZE - 8)
            }
            val cx = bx + BTN_SIZE / 2f
            val cy = by + BTN_SIZE / 2f
            when (i) {
                0 -> FastVectorIcons.drawSearch(g2, cx, cy, colors.onSurfaceVariant)
                1 -> FastVectorIcons.drawSettings(g2, cx, cy, colors.onSurfaceVariant)
                2 -> {
                    val d = 32
                    g2.color = colors.primaryContainer
                    g2.fillOval(bx + (BTN_SIZE - d) / 2, by + (BTN_SIZE - d) / 2, d, d)
                    g2.font = FastFonts.sans14Bold
                    g2.color = colors.onPrimaryContainer
                    val afm = g2.fontMetrics
                    g2.drawString(avatarInitial, bx + (BTN_SIZE - afm.stringWidth(avatarInitial)) / 2, by + (BTN_SIZE - afm.height) / 2 + afm.ascent)
                }
                3 -> FastVectorIcons.drawMoreVert(g2, cx, cy, colors.onSurfaceVariant)
            }
        }

        retryRect = Rectangle()
        val errBanner = refreshErrorText
        val contentBottom = h - (if (errBanner != null) ERROR_BAR_H else 0)
        val list = entries
        val fullErr = fullErrorTitle

        when {
            list != null -> {
                val maxScroll = maxOf(0, list.size * ROW_H - maxOf(0, contentBottom - TOP_BAR_H))
                if (scrollY > maxScroll) scrollY = maxScroll
                if (list.isEmpty()) {
                    g2.font = FastFonts.sans16
                    g2.color = colors.onSurface
                    val msg = "No movie or TV libraries on this server"
                    val fm = g2.fontMetrics
                    g2.drawString(msg, (w - fm.stringWidth(msg)) / 2, TOP_BAR_H + (contentBottom - TOP_BAR_H - fm.height) / 2 + fm.ascent)
                } else {
                    val clip = g2.clip
                    g2.clipRect(0, TOP_BAR_H, w, maxOf(0, contentBottom - TOP_BAR_H))
                    g2.font = FastFonts.sans22
                    val fm = g2.fontMetrics
                    val textOffset = (ROW_H - fm.height) / 2 + fm.ascent
                    for (i in list.indices) {
                        val y = TOP_BAR_H + i * ROW_H - scrollY
                        if (y + ROW_H < TOP_BAR_H) continue
                        if (y > contentBottom) break
                        if (hoverZone == 100 + i) {
                            g2.color = colors.hoverOverlay
                            g2.fillRect(0, y, w, ROW_H)
                        }
                        g2.color = colors.onSurface
                        g2.drawString(list[i].name, 20, y + textOffset)
                        g2.color = colors.outlineVariant
                        g2.fillRect(0, y + ROW_H - 1, w, 1)
                    }
                    g2.clip = clip
                }
            }
            fullErr != null -> {
                val centerY = TOP_BAR_H + (h - TOP_BAR_H) / 2
                g2.font = FastFonts.sans16
                g2.color = colors.onSurface
                val fm1 = g2.fontMetrics
                g2.drawString(fullErr, (w - fm1.stringWidth(fullErr)) / 2, centerY - 24)
                val raw = fullErrorRaw
                if (raw != null) {
                    g2.font = FastFonts.sans12
                    val fm2 = g2.fontMetrics
                    g2.drawString(raw, (w - fm2.stringWidth(raw)) / 2, centerY - 4)
                }
                val bw = 104
                val bh = 40
                val rx = (w - bw) / 2
                val ry = centerY + 14
                retryRect = Rectangle(rx, ry, bw, bh)
                g2.color = colors.primary
                g2.fill(RoundRectangle2D.Float(rx.toFloat(), ry.toFloat(), bw.toFloat(), bh.toFloat(), bh.toFloat(), bh.toFloat()))
                g2.font = FastFonts.sans14Bold
                g2.color = colors.onPrimary
                val bfm = g2.fontMetrics
                g2.drawString("Retry", rx + (bw - bfm.stringWidth("Retry")) / 2, ry + (bh - bfm.height) / 2 + bfm.ascent)
            }
            else -> {
                val size = 36.0
                val sx = (w - size) / 2.0
                val sy = TOP_BAR_H + (h - TOP_BAR_H - size) / 2.0
                g2.color = colors.primary
                g2.stroke = BasicStroke(3.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.draw(Arc2D.Double(sx, sy, size, size, -spinnerAngle, 270.0, Arc2D.OPEN))
            }
        }

        if (errBanner != null) {
            val by = h - ERROR_BAR_H
            g2.color = colors.surfaceVariant
            g2.fillRect(0, by, w, ERROR_BAR_H)
            g2.font = FastFonts.sans12
            g2.color = colors.onSurface
            val efm = g2.fontMetrics
            g2.drawString(errBanner, 16, by + (ERROR_BAR_H - efm.height) / 2 + efm.ascent)
            val bw = 72
            val bh = 36
            val rx = w - bw - 8
            val ry = by + (ERROR_BAR_H - bh) / 2
            retryRect = Rectangle(rx, ry, bw, bh)
            if (hoverZone == 200) {
                g2.color = colors.hoverOverlay
                g2.fill(RoundRectangle2D.Float(rx.toFloat(), ry.toFloat(), bw.toFloat(), bh.toFloat(), 18f, 18f))
            }
            g2.font = FastFonts.sans14Bold
            g2.color = colors.primary
            val rfm = g2.fontMetrics
            g2.drawString("Retry", rx + (bw - rfm.stringWidth("Retry")) / 2, ry + (bh - rfm.height) / 2 + rfm.ascent)
        }

        if (!firstPaintFired) {
            firstPaintFired = true
            SwingUtilities.invokeLater { if (!disposed) onFirstPaint() }
        }
    }

    fun startRefresh() {
        if (disposed) return
        refreshJob?.cancel()
        refreshErrorText = null
        // Run entirely on Dispatchers.IO so lazy App.server / OkHttpClient construction never freezes the EDT.
        refreshJob = App.platform.scope.launch(Dispatchers.IO) {
            val key = listOf(App.prefs.baseUrl, App.prefs.userId)
            val currentEntries = entries
            if (currentEntries != null) {
                val placeholders = currentEntries.map { e ->
                    BaseItemDto(id = UUID.fromString(e.id), type = BaseItemKind.COLLECTION_FOLDER, name = e.name)
                }
                seedLibrariesLastGood(placeholders, fromNetwork = false)
                AppCache.prefetchLibrariesFromDisk(currentEntries.map { it.id })
            } else {
                val disk = ListSnapshots.readLibraries(key)
                if (disk != null && !disposed) {
                    seedLibrariesLastGood(disk, fromNetwork = false)
                    val mapped = disk.map { LibraryEntry(it.id.toString(), it.name.orEmpty()) }
                    SwingUtilities.invokeLater {
                        if (!disposed) {
                            entries = mapped
                            stopSpinner()
                            repaint()
                        }
                    }
                    AppCache.prefetchLibrariesFromDisk(mapped.map { it.id })
                }
            }
            val uid = App.prefs.userId
            if (uid != null && App.prefs.currentUserName().isNullOrEmpty()) {
                launch(Dispatchers.IO) {
                    val name = catching { App.server.userName() }.getOrNull()
                    if (!name.isNullOrEmpty()) {
                        App.prefs.setName(uid, name)
                        SwingUtilities.invokeLater {
                            if (!disposed) {
                                avatarInitial = name.first().uppercase()
                                repaint()
                            }
                        }
                    }
                }
            }
            val pushed = App.server.flush()
            val result = if (pushed != null && unreachable(pushed)) {
                Result.failure(pushed)
            } else {
                catching { App.server.libraries() }.onFailure { e ->
                    if (e is InvalidStatusException && e.status == 401) App.server.expire()
                }
            }
            if (disposed) return@launch
            if (App.sessionExpired) {
                SwingUtilities.invokeLater { if (!disposed) onSessionExpired() }
                return@launch
            }
            result.onSuccess { list ->
                val prev = AppCache.getList(key)?.items
                seedLibrariesLastGood(list, fromNetwork = true)
                launch(Dispatchers.IO) { ListSnapshots.writeLibrariesIfChanged(key, list, prev) }
                val mapped = list.map { LibraryEntry(it.id.toString(), it.name.orEmpty()) }
                SwingUtilities.invokeLater {
                    if (!disposed) {
                        val changed = mapped != entries
                        entries = mapped
                        fullErrorTitle = null
                        fullErrorRaw = null
                        refreshErrorText = null
                        stopSpinner()
                        if (changed) repaint()
                    }
                }
                val ids = mapped.map { it.id }
                AppCache.prefetchLibrariesFromDisk(ids)
                AppCache.prefetchLibrariesNetwork(ids)
            }.onFailure { e ->
                SwingUtilities.invokeLater {
                    if (!disposed) {
                        stopSpinner()
                        if (entries != null) {
                            refreshErrorText = "${loadError(e)}. Showing the last list."
                        } else {
                            fullErrorTitle = loadError(e)
                            fullErrorRaw = e.message ?: e.javaClass.simpleName
                        }
                        repaint()
                    }
                }
            }
        }
    }

    fun dispose() {
        disposed = true
        stopSpinner()
        refreshJob?.cancel()
    }
}

/**
 * Lightweight Swing implementation of the Login screen rendered on cold start with zero accounts.
 * Clicking a field's label focuses its input so both mouse clicks and automated OCR tests work seamlessly.
 */
internal class LoginFastPanel(
    private val colors: FastColors,
    private val onFirstPaint: () -> Unit,
    private val onLoggedIn: () -> Unit,
) : JPanel(BorderLayout()) {

    private val urlField: JTextField
    private val portField: JTextField
    private val portBox: OutlinedFieldBox
    private val portErrorLabel: WrappedText
    private val userField: JTextField
    private val passField: JPasswordField
    private val showPassBtn: FlatTextButton
    private val errorTitle: WrappedText
    private val errorRaw: WrappedText
    private val submitBtn: PillButton

    private var portEdited = false
    private var showPass = false
    private var busy = false
    private var settingPort = false
    private var loginJob: Job? = null
    private var firstPaintFired = false
    @Volatile private var disposed = false

    init {
        background = colors.surface
        isOpaque = true

        val saved = splitServerAddress(App.prefs.baseUrl)

        val col = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = colors.surface
            isOpaque = true
            border = BorderFactory.createEmptyBorder(24, 24, 24, 24)
            maximumSize = Dimension(560, Int.MAX_VALUE)
            preferredSize = Dimension(560, 520)
        }

        val header = JLabel("finimal").apply {
            font = FastFonts.sans28
            foreground = colors.onSurface
            alignmentX = Component.LEFT_ALIGNMENT
        }
        col.add(header)
        col.add(Box.createVerticalStrut(12))

        if (App.sessionExpired) {
            val expiredNote = WrappedText(FastFonts.sans14, colors.onSurface).apply {
                text = "The server ended this session. Log in again; unsynced progress is kept."
                alignmentX = Component.LEFT_ALIGNMENT
            }
            col.add(expiredNote)
            col.add(Box.createVerticalStrut(12))
        }

        urlField = makeTextField(saved.first)
        val urlBox = OutlinedFieldBox("Server", urlField, colors)
        portField = makeTextField(saved.second).apply {
            (document as AbstractDocument).documentFilter = object : DocumentFilter() {
                override fun insertString(fb: FilterBypass, offset: Int, string: String?, attr: AttributeSet?) {
                    replace(fb, offset, 0, string, attr)
                }
                override fun replace(fb: FilterBypass, offset: Int, length: Int, text: String?, attrs: AttributeSet?) {
                    val digits = text.orEmpty().filter(Char::isDigit)
                    val remaining = (5 - (fb.document.length - length)).coerceAtLeast(0)
                    val clipped = digits.take(remaining)
                    if (clipped.isNotEmpty() || length > 0) fb.replace(offset, length, clipped, attrs)
                }
            }
        }
        portBox = OutlinedFieldBox("Port", portField, colors).apply {
            preferredSize = Dimension(112, 62)
            minimumSize = Dimension(112, 62)
            maximumSize = Dimension(112, 62)
        }

        val serverRow = JPanel(BorderLayout(12, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(512, 62)
            preferredSize = Dimension(512, 62)
            add(urlBox, BorderLayout.CENTER)
            add(portBox, BorderLayout.EAST)
        }
        col.add(serverRow)
        col.add(Box.createVerticalStrut(8))

        portErrorLabel = WrappedText(FastFonts.sans12, colors.error).apply {
            text = "The port is a number from 1 to 65535, or empty for the default of https or http."
            alignmentX = Component.LEFT_ALIGNMENT
            isVisible = false
        }
        col.add(portErrorLabel)
        col.add(Box.createVerticalStrut(4))

        userField = makeTextField("")
        val userBox = OutlinedFieldBox("Username", userField, colors).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(512, 62)
            preferredSize = Dimension(512, 62)
        }
        col.add(userBox)
        col.add(Box.createVerticalStrut(12))

        passField = JPasswordField().apply {
            font = FastFonts.sans16
            foreground = colors.onSurface
            disabledTextColor = colors.onSurfaceVariant
            caretColor = colors.primary
            isOpaque = false
            border = BorderFactory.createEmptyBorder(2, 0, 2, 0)
            echoChar = '\u2022'
            addActionListener { submit() }
        }
        showPassBtn = FlatTextButton("Show", colors) {
            showPass = !showPass
            passField.echoChar = if (showPass) 0.toChar() else '\u2022'
            showPassBtn.setLabel(if (showPass) "Hide" else "Show")
        }
        val passBox = OutlinedFieldBox("Password", passField, colors, trailing = showPassBtn).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(512, 62)
            preferredSize = Dimension(512, 62)
        }
        col.add(passBox)
        col.add(Box.createVerticalStrut(12))

        errorTitle = WrappedText(FastFonts.sans14, colors.error).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            isVisible = false
        }
        errorRaw = WrappedText(FastFonts.sans12, colors.error).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            isVisible = false
        }
        col.add(errorTitle)
        col.add(errorRaw)
        col.add(Box.createVerticalStrut(8))

        submitBtn = PillButton("Log in", colors) { submit() }.apply {
            alignmentX = Component.LEFT_ALIGNMENT
        }
        col.add(submitBtn)
        col.add(Box.createVerticalGlue())

        val outer = JPanel(GridBagLayout()).apply {
            background = colors.surface
            isOpaque = true
            val gbc = GridBagConstraints().apply {
                gridx = 0
                gridy = 0
                weightx = 1.0
                weighty = 1.0
                anchor = GridBagConstraints.NORTH
                fill = GridBagConstraints.NONE
            }
            add(col, gbc)
        }
        add(outer, BorderLayout.CENTER)

        urlField.addActionListener { userField.requestFocusInWindow() }
        portField.addActionListener { userField.requestFocusInWindow() }
        userField.addActionListener { passField.requestFocusInWindow() }

        urlField.document.addDocumentListener(docListener {
            clearError()
            if (!portEdited) {
                val guess = defaultPortFor(urlField.text)
                if (guess != null) {
                    settingPort = true
                    portField.text = guess
                    settingPort = false
                }
            }
            updateState()
        })
        portField.document.addDocumentListener(docListener {
            if (!settingPort) portEdited = true
            clearError()
            updateState()
        })
        userField.document.addDocumentListener(docListener { clearError(); updateState() })
        passField.document.addDocumentListener(docListener { clearError(); updateState() })

        updateState()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        if (!firstPaintFired) {
            firstPaintFired = true
            SwingUtilities.invokeLater { if (!disposed) onFirstPaint() }
        }
    }

    private fun makeTextField(initial: String): JTextField = JTextField(initial).apply {
        font = FastFonts.sans16
        foreground = colors.onSurface
        disabledTextColor = colors.onSurfaceVariant
        caretColor = colors.primary
        isOpaque = false
        border = BorderFactory.createEmptyBorder(2, 0, 2, 0)
    }

    private fun docListener(onChange: () -> Unit) = object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = onChange()
        override fun removeUpdate(e: DocumentEvent) = onChange()
        override fun changedUpdate(e: DocumentEvent) = onChange()
    }

    private fun clearError() {
        errorTitle.isVisible = false
        errorRaw.isVisible = false
    }

    private fun updateState() {
        val portOk = isValidPort(portField.text.trim())
        portBox.setFieldError(!portOk)
        portErrorLabel.isVisible = !portOk
        val canSubmit = !busy && portOk && urlField.text.isNotBlank() && userField.text.isNotBlank()
        submitBtn.setButtonEnabled(canSubmit)
        submitBtn.setLabel(if (busy) "Logging in…" else "Log in")
        urlField.isEnabled = !busy
        portField.isEnabled = !busy
        userField.isEnabled = !busy
        passField.isEnabled = !busy
    }

    private fun submit() {
        val url = urlField.text
        val port = portField.text
        val user = userField.text
        val pass = String(passField.password)
        if (busy || !isValidPort(port.trim()) || url.isBlank() || user.isBlank()) return
        busy = true
        clearError()
        updateState()
        // Run on Dispatchers.IO so lazy App.server / OkHttpClient init never blocks the Swing EDT.
        loginJob = App.platform.scope.launch(Dispatchers.IO) {
            catching { App.server.login(url, port, user, pass) }
                .onSuccess {
                    SwingUtilities.invokeLater { if (!disposed) onLoggedIn() }
                }
                .onFailure { e ->
                    SwingUtilities.invokeLater {
                        if (!disposed) {
                            busy = false
                            updateState()
                            if (e is InvalidStatusException && e.status == 401) {
                                errorTitle.text = "Wrong username or password"
                                errorTitle.isVisible = true
                                errorRaw.isVisible = false
                            } else {
                                val where = if (unreachable(e)) " at ${serverCandidates(url, port).joinToString(" or ")}" else ""
                                errorTitle.text = loadError(e) + where
                                errorTitle.isVisible = true
                                errorRaw.text = e.message ?: e.javaClass.simpleName
                                errorRaw.isVisible = true
                            }
                            revalidate()
                            repaint()
                        }
                    }
                }
        }
    }

    fun dispose() {
        disposed = true
        loginJob?.cancel()
    }
}

/**
 * Single-component Java2D implementation of "Who's watching?" rendered on cold start when multiple accounts exist
 * (or logged out with saved accounts), avoiding `JScrollPane`/`JLabel`/`BoxLayout` overhead on startup.
 */
internal class AccountsFastPanel(
    private var colors: FastColors,
    private val onFirstPaint: () -> Unit,
    private val onPickedUnpinned: (Account) -> Unit,
    private val onOpenCompose: (List<Screen>) -> Unit,
) : JComponent() {

    private companion object {
        const val TOP_BAR_H = 64
        const val ROW_H = 68
    }

    private val accounts: List<Account> = App.prefs.accounts()
    private var scrollY = 0
    private var hoverZone = -1 // 0..accounts.lastIndex = account row, 999 = Add account
    private var addRect = Rectangle()
    private var firstPaintFired = false
    @Volatile private var disposed = false

    init {
        isOpaque = true
        background = colors.surface
        addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val next = hitTest(e.x, e.y)
                if (next != hoverZone) {
                    hoverZone = next
                    cursor = Cursor.getPredefinedCursor(if (next >= 0) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
                    repaint()
                }
            }
        })
        addMouseListener(object : MouseAdapter() {
            override fun mouseExited(e: MouseEvent) {
                if (hoverZone != -1) {
                    hoverZone = -1
                    cursor = Cursor.getDefaultCursor()
                    repaint()
                }
            }
            override fun mouseReleased(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                val hit = hitTest(e.x, e.y)
                when {
                    hit == 999 -> onOpenCompose(listOf(Screen.Accounts, Screen.AddAccount))
                    hit in accounts.indices -> {
                        val account = accounts[hit]
                        if (account.pin != null) onOpenCompose(listOf(Screen.Accounts))
                        else onPickedUnpinned(account)
                    }
                }
            }
        })
        addMouseWheelListener { e ->
            val totalH = accounts.size * ROW_H + 72
            val maxScroll = maxOf(0, totalH - maxOf(0, height - TOP_BAR_H))
            if (maxScroll > 0) {
                val next = (scrollY + e.wheelRotation * 48).coerceIn(0, maxScroll)
                if (next != scrollY) {
                    scrollY = next
                    repaint()
                }
            }
        }
    }

    fun updateColors(next: FastColors) {
        if (colors.dark == next.dark) return
        colors = next
        background = next.surface
        repaint()
    }

    private fun hitTest(x: Int, y: Int): Int {
        if (addRect.width > 0 && addRect.contains(x, y)) return 999
        if (y >= TOP_BAR_H) {
            val idx = (y - TOP_BAR_H + scrollY) / ROW_H
            if (idx in accounts.indices) return idx
        }
        return -1
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g as Graphics2D
        g2.enableAntialiasing()
        val w = width
        val h = height

        g2.color = colors.surface
        g2.fillRect(0, 0, w, h)

        g2.font = FastFonts.sans22
        g2.color = colors.onSurface
        val tfm = g2.fontMetrics
        g2.drawString("Who's watching?", 16, (TOP_BAR_H - tfm.height) / 2 + tfm.ascent)

        val clip = g2.clip
        g2.clipRect(0, TOP_BAR_H, w, maxOf(0, h - TOP_BAR_H))
        val d = 32
        for (i in accounts.indices) {
            val account = accounts[i]
            val y = TOP_BAR_H + i * ROW_H - scrollY
            if (y + ROW_H < TOP_BAR_H || y > h) continue
            if (hoverZone == i) {
                g2.color = colors.hoverOverlay
                g2.fillRect(0, y, w, ROW_H)
            }
            val cy = y + (ROW_H - d) / 2
            g2.color = colors.primaryContainer
            g2.fillOval(20, cy, d, d)
            val initial = account.name.firstOrNull()?.uppercase() ?: "?"
            g2.font = FastFonts.sans14Bold
            g2.color = colors.onPrimaryContainer
            val ifm = g2.fontMetrics
            g2.drawString(initial, 20 + (d - ifm.stringWidth(initial)) / 2, cy + (d - ifm.height) / 2 + ifm.ascent)

            g2.font = FastFonts.sans16
            g2.color = colors.onSurface
            val nfm = g2.fontMetrics
            val label = account.name.ifBlank { "Account" }
            g2.drawString(label, 68, y + (ROW_H - nfm.height) / 2 + nfm.ascent)

            if (account.pin != null) {
                g2.font = FastFonts.sans12
                g2.color = colors.onSurfaceVariant
                val pfm = g2.fontMetrics
                g2.drawString("PIN", w - pfm.stringWidth("PIN") - 20, y + (ROW_H - pfm.height) / 2 + pfm.ascent)
            }
            g2.color = colors.outlineVariant
            g2.fillRect(0, y + ROW_H - 1, w, 1)
        }

        val addY = TOP_BAR_H + accounts.size * ROW_H - scrollY + 16
        g2.font = FastFonts.sans14Bold
        val afm = g2.fontMetrics
        val addW = afm.stringWidth("Add account") + 24
        val addH = 36
        addRect = Rectangle(20, addY, addW, addH)
        if (hoverZone == 999) {
            g2.color = colors.hoverOverlay
            g2.fill(RoundRectangle2D.Float(20f, addY.toFloat(), addW.toFloat(), addH.toFloat(), 18f, 18f))
        }
        g2.color = colors.primary
        g2.drawString("Add account", 20 + (addW - afm.stringWidth("Add account")) / 2, addY + (addH - afm.height) / 2 + afm.ascent)
        g2.clip = clip

        if (!firstPaintFired) {
            firstPaintFired = true
            SwingUtilities.invokeLater { if (!disposed) onFirstPaint() }
        }
    }

    fun dispose() {
        disposed = true
    }
}

private class OutlinedFieldBox(
    labelText: String,
    private val field: JTextField,
    private val colors: FastColors,
    trailing: Component? = null,
) : JPanel(BorderLayout(4, 0)) {
    private var fieldFocused = false
    private var fieldError = false

    init {
        isOpaque = false
        border = BorderFactory.createEmptyBorder(6, 14, 6, if (trailing != null) 6 else 14)
        val inner = JPanel(BorderLayout(0, 2)).apply { isOpaque = false }
        val label = JLabel(labelText).apply {
            font = FastFonts.sans14
            foreground = colors.onSurfaceVariant
        }
        inner.add(label, BorderLayout.NORTH)
        inner.add(field, BorderLayout.CENTER)
        add(inner, BorderLayout.CENTER)
        if (trailing != null) add(trailing, BorderLayout.EAST)

        val focusOnClick = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) { field.requestFocusInWindow() }
        }
        addMouseListener(focusOnClick)
        label.addMouseListener(focusOnClick)
        inner.addMouseListener(focusOnClick)
        field.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) { fieldFocused = true; repaint() }
            override fun focusLost(e: FocusEvent) { fieldFocused = false; repaint() }
        })
    }

    fun setFieldError(err: Boolean) {
        if (fieldError != err) {
            fieldError = err
            repaint()
        }
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g as Graphics2D
        g2.enableAntialiasing()
        val strokeWidth = if (fieldFocused || fieldError) 2f else 1f
        g2.color = when {
            fieldError -> colors.error
            fieldFocused -> colors.primary
            else -> colors.outline
        }
        g2.stroke = BasicStroke(strokeWidth)
        val pad = strokeWidth / 2f + 1f
        g2.draw(RoundRectangle2D.Float(pad, pad, width - pad * 2f, height - pad * 2f, 8f, 8f))
    }
}

/** Text that wraps at words. A JLabel wraps only HTML, and Java's HTML engine would add 2 MB to the native image. */
private class WrappedText(textFont: Font, color: Color) : JComponent() {
    var text = ""
        set(value) {
            field = value
            revalidate()
            repaint()
        }

    init {
        font = textFont
        foreground = color
    }

    private fun lines(): List<String> {
        val metrics = getFontMetrics(font)
        val lines = ArrayList<String>()
        var line = ""
        for (word in text.split(' ', '\n')) {
            val longer = if (line.isEmpty()) word else "$line $word"
            if (line.isEmpty() || metrics.stringWidth(longer) <= TEXT_WIDTH) {
                line = longer
            } else {
                lines += line
                line = word
            }
        }
        lines += line
        return lines
    }

    override fun getPreferredSize() = Dimension(TEXT_WIDTH, lines().size * getFontMetrics(font).height)
    override fun getMaximumSize(): Dimension = preferredSize
    // In a window too small for the panel, the layout uses this one, by default a single pixel.
    override fun getMinimumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.enableAntialiasing()
        g2.font = font
        g2.color = foreground
        val metrics = g2.fontMetrics
        lines().forEachIndexed { i, line -> g2.drawString(line, 0, i * metrics.height + metrics.ascent) }
        g2.dispose()
    }

    private companion object {
        const val TEXT_WIDTH = 512
    }
}

private class PillButton(
    private var label: String,
    private val colors: FastColors,
    private val onClick: () -> Unit,
) : JComponent() {
    private var enabledState = true
    private var hovered = false

    init {
        preferredSize = Dimension(112, 40)
        minimumSize = Dimension(96, 40)
        maximumSize = Dimension(160, 40)
        isFocusable = true
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
            override fun mouseReleased(e: MouseEvent) {
                if (enabledState && SwingUtilities.isLeftMouseButton(e) && contains(e.point)) onClick()
            }
        })
        addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (enabledState && (e.keyCode == KeyEvent.VK_ENTER || e.keyCode == KeyEvent.VK_SPACE)) onClick()
            }
        })
    }

    fun setButtonEnabled(enabled: Boolean) {
        if (enabledState != enabled) {
            enabledState = enabled
            cursor = Cursor.getPredefinedCursor(if (enabled) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
            repaint()
        }
    }

    fun setLabel(text: String) {
        if (label != text) {
            label = text
            repaint()
        }
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g as Graphics2D
        g2.enableAntialiasing()
        g2.color = if (enabledState) colors.primary else colors.disabledBg
        g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), height.toFloat(), height.toFloat()))
        if (enabledState && hovered) {
            g2.color = Color(255, 255, 255, 24)
            g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), height.toFloat(), height.toFloat()))
        }
        g2.font = FastFonts.sans16
        g2.color = if (enabledState) colors.onPrimary else colors.disabledFg
        val fm = g2.fontMetrics
        val tx = (width - fm.stringWidth(label)) / 2
        val ty = (height - fm.height) / 2 + fm.ascent
        g2.drawString(label, tx, ty)
    }
}

private class FlatTextButton(
    private var label: String,
    private val colors: FastColors,
    private val onClick: () -> Unit,
) : JComponent() {
    private var hovered = false

    init {
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        preferredSize = Dimension(68, 36)
        isFocusable = true
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
            override fun mouseReleased(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e) && contains(e.point)) onClick()
            }
        })
        addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER || e.keyCode == KeyEvent.VK_SPACE) onClick()
            }
        })
    }

    fun setLabel(text: String) {
        if (label != text) {
            label = text
            repaint()
        }
    }

    override fun getPreferredSize(): Dimension {
        val fm = getFontMetrics(FastFonts.sans14Bold)
        return Dimension(fm.stringWidth(label) + 24, 36)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g as Graphics2D
        g2.enableAntialiasing()
        if (hovered) {
            g2.color = colors.hoverOverlay
            g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), 18f, 18f))
        }
        g2.font = FastFonts.sans14Bold
        g2.color = colors.primary
        val fm = g2.fontMetrics
        val tx = (width - fm.stringWidth(label)) / 2
        val ty = (height - fm.height) / 2 + fm.ascent
        g2.drawString(label, tx, ty)
    }
}
