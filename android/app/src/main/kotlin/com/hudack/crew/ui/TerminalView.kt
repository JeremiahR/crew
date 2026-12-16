package com.hudack.crew.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.OverScroller
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.hudack.crew.TerminalTheme
import com.hudack.crew.kit.Cell
import com.hudack.crew.kit.Key
import com.hudack.crew.kit.Line
import com.hudack.crew.kit.Modifiers
import com.hudack.crew.kit.Screen
import com.hudack.crew.kit.TermColor
import com.hudack.crew.model.HostModel
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Handle allowing KeyStrip and AgentScreen to drive the native terminal view directly. */
class TerminalController {
    internal var view: TerminalCanvasView? = null

    fun focusKeyboard() {
        view?.showKeyboard()
    }

    fun hideKeyboard() {
        view?.hideKeyboard()
    }

    fun sendKey(key: Key, modifiers: Modifiers = Modifiers.NONE) {
        view?.dispatchSpecialKey(key, modifiers)
    }

    fun jumpToBottom() {
        view?.scrollToBottom(animated = true)
    }
}

/**
 * Native high-performance terminal surface wrapped for Compose.
 * Screen updates go directly from [HostModel.watchScreen] to [TerminalCanvasView]
 * without triggering Compose recompositions.
 */
@Composable
fun TerminalView(
    host: HostModel,
    agentId: String,
    initialFontSizeSp: Float,
    onFontSizeChanged: (Float) -> Unit,
    controller: TerminalController,
    controlArmed: Boolean,
    onControlArmedChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dark = isSystemInDarkTheme()
    val theme = remember(dark) { TerminalTheme.of(dark) }
    var fontSizeSp by remember(initialFontSizeSp) { mutableFloatStateOf(initialFontSizeSp) }
    var following by remember { mutableStateOf(true) }
    var loaded by remember(host, agentId) { mutableStateOf(host.screen(agentId)?.hasContent == true) }

    DisposableEffect(host, agentId) {
        onDispose {
            host.watchScreen(agentId, null)
            host.detach(agentId)
            controller.view = null
        }
    }

    Box(
        modifier = modifier.background(Color(theme.background)),
    ) {
        AndroidView(
            factory = { ctx ->
                TerminalCanvasView(ctx).apply {
                    controller.view = this
                    screenOf = { host.screen(agentId) }
                    onGridChanged = { rows, cols -> host.attach(agentId, rows, cols) }
                    onKeyInput = { key, mods -> host.key(agentId, key, mods) }
                    onCharInput = { cp, mods -> host.character(agentId, cp, mods) }
                    onFollowingChanged = { following = it }
                    onLoaded = { loaded = true }
                    onZoom = { scale ->
                        val next = (fontSizeSp * scale).roundToInt().toFloat().coerceIn(8f, 22f)
                        if (next != fontSizeSp) {
                            fontSizeSp = next
                            onFontSizeChanged(next)
                        }
                    }
                    onControlConsumed = { onControlArmedChanged(false) }
                    configure(theme, fontSizeSp)
                    host.watchScreen(agentId) { screenChanged() }
                    screenChanged()
                }
            },
            update = { view ->
                controller.view = view
                view.controlArmed = controlArmed
                view.configure(theme, fontSizeSp)
            },
            modifier = Modifier.fillMaxSize(),
        )

        if (!following) {
            FloatingActionButton(
                onClick = { controller.jumpToBottom() },
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                contentColor = MaterialTheme.colorScheme.onSurface,
                elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 4.dp),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(14.dp),
            ) {
                Icon(Icons.Default.ArrowDownward, contentDescription = "Jump to bottom")
            }
        }

        if (!loaded) {
            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
        }
    }
}

/**
 * Custom Android View that draws crewd's cell grid directly onto a Canvas,
 * handles smooth fling scrolling, pinch-to-zoom, debounced resize, and direct IME input.
 */
internal class TerminalCanvasView(context: Context) : View(context) {
    var screenOf: () -> Screen? = { null }
    var onGridChanged: ((rows: Int, cols: Int) -> Unit)? = null
    var onKeyInput: ((Key, Modifiers) -> Unit)? = null
    var onCharInput: ((Int, Modifiers) -> Unit)? = null
    var onFollowingChanged: ((Boolean) -> Unit)? = null
    var onLoaded: (() -> Unit)? = null
    var onZoom: ((Float) -> Unit)? = null
    var onControlConsumed: (() -> Unit)? = null
    var controlArmed: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var theme = TerminalTheme.Latte
    private var fontSizeSp = 13f
    private var marginPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 4f, resources.displayMetrics)

    private val bgPaint = Paint()
    private val linePaint = Paint()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val regularFace = Typeface.MONOSPACE
    private val boldFace = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val italicFace = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
    private val boldItalicFace = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD_ITALIC)

    private var cellWidth = 10f
    private var lineHeight = 20f
    private var baselineOffset = 15f
    private var underlineThickness = 2f

    private var screen: Screen? = null
    private var loaded = false
    private var following = true
    private var scrollOffsetY = 0f
    private var lastGrid: Pair<Int, Int>? = null
    private var attachedOnce = false
    private var pendingResize: Runnable? = null

    private val scroller = OverScroller(context)
    private var scaleAccum = 1f
    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scaleAccum = 1f
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleAccum *= detector.scaleFactor
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                onZoom?.invoke(scaleAccum)
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                if (!scroller.isFinished) scroller.abortAnimation()
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                showKeyboard()
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                scrollByY(distanceY, userDriven = true)
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                val maxY = maxScrollY().toInt()
                if (maxY <= 0) return false
                scroller.fling(0, scrollOffsetY.toInt(), 0, (-velocityY).toInt(), 0, 0, 0, maxY)
                postInvalidateOnAnimation()
                return true
            }
        },
    )

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        contentDescription = "Terminal"
        updateFontMetrics()
    }

    fun configure(newTheme: TerminalTheme, newFontSizeSp: Float) {
        val themeChanged = newTheme != theme
        val fontChanged = newFontSizeSp != fontSizeSp
        if (!themeChanged && !fontChanged) return
        theme = newTheme
        if (fontChanged) {
            fontSizeSp = newFontSizeSp
            updateFontMetrics()
            reportGridIfNeeded()
        }
        clampScroll()
        invalidate()
    }

    private fun updateFontMetrics() {
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSizeSp, resources.displayMetrics)
        textPaint.textSize = px
        textPaint.typeface = regularFace
        cellWidth = max(4f, textPaint.measureText("M"))
        val fm = textPaint.fontMetrics
        val naturalHeight = fm.descent - fm.ascent + fm.leading
        lineHeight = ceil(naturalHeight)
        baselineOffset = (lineHeight - naturalHeight) / 2f - fm.ascent
        underlineThickness = max(1f, (px / 14f).roundToInt().toFloat())
    }

    fun screenChanged() {
        val s = screenOf()
        screen = s
        if (!loaded && s?.hasContent == true) {
            loaded = true
            onLoaded?.invoke()
        }
        if (following) {
            scrollOffsetY = maxScrollY()
        } else {
            clampScroll()
        }
        postInvalidateOnAnimation()
    }

    fun scrollToBottom(animated: Boolean) {
        val target = maxScrollY()
        if (animated && (target - scrollOffsetY) > 1f) {
            scroller.abortAnimation()
            scroller.startScroll(0, scrollOffsetY.toInt(), 0, (target - scrollOffsetY).toInt(), 220)
            postInvalidateOnAnimation()
        } else {
            scroller.abortAnimation()
            scrollOffsetY = target
            invalidate()
        }
        setFollowing(true)
    }

    private fun contentHeight(): Float = (screen?.lineCount ?: 0) * lineHeight

    private fun maxScrollY(): Float = max(0f, contentHeight() - height)

    private fun clampScroll() {
        scrollOffsetY = scrollOffsetY.coerceIn(0f, maxScrollY())
    }

    private fun scrollByY(dy: Float, userDriven: Boolean) {
        val maxY = maxScrollY()
        scrollOffsetY = (scrollOffsetY + dy).coerceIn(0f, maxY)
        if (userDriven) {
            val atBottom = scrollOffsetY >= maxY - lineHeight / 2f
            setFollowing(atBottom)
        }
        invalidate()
    }

    private fun setFollowing(value: Boolean) {
        if (value == following) return
        following = value
        onFollowingChanged?.invoke(value)
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollOffsetY = scroller.currY.toFloat().coerceIn(0f, maxScrollY())
            val atBottom = scrollOffsetY >= maxScrollY() - lineHeight / 2f
            if (atBottom && !following) setFollowing(true)
            postInvalidateOnAnimation()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (following) scrollOffsetY = maxScrollY() else clampScroll()
        reportGridIfNeeded()
    }

    override fun onDetachedFromWindow() {
        pendingResize?.let { mainHandler.removeCallbacks(it) }
        pendingResize = null
        super.onDetachedFromWindow()
    }

    private fun reportGridIfNeeded() {
        if (width <= 0 || height <= 0) return
        val cols = max(10, floor((width - 2f * marginPx) / cellWidth).toInt())
        val rows = max(2, floor(height / lineHeight).toInt())
        val fits = rows to cols
        if (fits == lastGrid) return
        lastGrid = fits
        pendingResize?.let { mainHandler.removeCallbacks(it) }
        if (!attachedOnce) {
            attachedOnce = true
            onGridChanged?.invoke(rows, cols)
            return
        }
        val task = Runnable { onGridChanged?.invoke(rows, cols) }
        pendingResize = task
        mainHandler.postDelayed(task, 250)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) {
            gestureDetector.onTouchEvent(event)
        }
        return true
    }

    // Drawing

    override fun onDraw(canvas: Canvas) {
        bgPaint.color = theme.background
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val s = screen ?: return
        val count = s.lineCount
        if (count == 0 || height <= 0) return

        // When fewer lines than fit the viewport, anchor lines at the bottom.
        val topInset = max(0f, height - count * lineHeight)
        val firstVisible = max(0, floor((scrollOffsetY - topInset) / lineHeight).toInt())
        val lastVisible = min(count - 1, floor((scrollOffsetY - topInset + height) / lineHeight).toInt())
        if (firstVisible > lastVisible) return

        val cursorLine = s.scrollback.size + s.cursorRow
        for (index in firstVisible..lastVisible) {
            val y = topInset + index * lineHeight - scrollOffsetY
            val cursorCol = if (s.cursorVisible && index == cursorLine) s.cursorColumn else -1
            drawLine(canvas, s.line(index), cursorCol, y)
        }
    }

    private fun drawLine(canvas: Canvas, cells: Line, cursorCol: Int, y: Float) {
        var col = 0
        val count = cells.size
        while (col < count) {
            val first = cells[col]
            if (first.isContinuation) {
                col++
                continue
            }
            var end = col + 1
            if (cursorCol != col && first.width < 2) {
                while (end < count && end != cursorCol && cells[end].width < 2 &&
                    (cells[end].isContinuation || cells[end].looksLike(first))
                ) {
                    end++
                }
            } else if (first.width == 2) {
                end = min(count, col + 2)
            }
            drawRun(canvas, cells, col, end, first, isCursor = (cursorCol == col), y = y)
            col = end
        }
        // Cursor past the end of written cells.
        if (cursorCol >= count && cursorCol >= 0) {
            bgPaint.color = theme.cursor
            val x = marginPx + cursorCol * cellWidth
            canvas.drawRect(x, y, x + cellWidth, y + lineHeight, bgPaint)
        }
    }

    private fun drawRun(
        canvas: Canvas,
        cells: Line,
        from: Int,
        to: Int,
        look: Cell,
        isCursor: Boolean,
        y: Float,
    ) {
        val a = look.attributes
        var fg = theme.colorInt(look.foreground)
        var bg = theme.colorInt(look.background)
        if (look.foreground == TermColor.DefaultBackground) fg = theme.background
        if (look.background == TermColor.DefaultForeground) bg = theme.foreground
        if (a.reverse) {
            val tmp = fg
            fg = bg
            bg = tmp
        }
        if (isCursor) {
            bg = theme.cursor
            fg = theme.background
        }

        val x0 = marginPx + from * cellWidth
        val x1 = marginPx + to * cellWidth

        if (bg != theme.background) {
            bgPaint.color = bg
            canvas.drawRect(x0, y, x1, y + lineHeight, bgPaint)
        }
        if (a.conceal) return

        val baseline = y + baselineOffset
        if (a.underline != 0) {
            linePaint.color = fg
            val uy = baseline + underlineThickness
            canvas.drawRect(x0, uy, x1, uy + underlineThickness, linePaint)
        }

        textPaint.color = fg
        textPaint.typeface = when {
            a.bold && a.italic -> boldItalicFace
            a.bold -> boldFace
            a.italic -> italicFace
            else -> regularFace
        }

        // Batch simple single-char ASCII spans for speed; place wide/non-ASCII glyphs on their exact cell.
        var i = from
        while (i < to) {
            val cell = cells[i]
            if (cell.isContinuation || cell.text.isEmpty()) {
                i++
                continue
            }
            if (cell.width == 1 && cell.text.length == 1 && cell.text[0].code in 0x21..0x7e) {
                val start = i
                val sb = StringBuilder()
                while (i < to) {
                    val c = cells[i]
                    if (c.isContinuation) {
                        i++
                        continue
                    }
                    if (c.width == 1 && c.text.length == 1 && c.text[0].code in 0x21..0x7e) {
                        sb.append(c.text[0])
                        i++
                    } else if (c.width == 1 && c.text.isEmpty()) {
                        sb.append(' ')
                        i++
                    } else {
                        break
                    }
                }
                canvas.drawText(sb.toString(), marginPx + start * cellWidth, baseline, textPaint)
            } else {
                canvas.drawText(cell.text, marginPx + i * cellWidth, baseline, textPaint)
                i += if (cell.width == 2) 2 else 1
            }
        }

        if (a.strike) {
            linePaint.color = fg
            val sy = y + lineHeight / 2f
            canvas.drawRect(x0, sy, x1, sy + underlineThickness, linePaint)
        }
    }

    // Keyboard & IME input

    fun showKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }

    fun dispatchSpecialKey(key: Key, modifiers: Modifiers = Modifiers.NONE) {
        var mods = modifiers
        if (controlArmed) {
            controlArmed = false
            onControlConsumed?.invoke()
            mods += Modifiers.CONTROL
        }
        onKeyInput?.invoke(key, mods)
    }

    private fun dispatchText(text: CharSequence) {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            i += Character.charCount(cp)
            if (cp == '\n'.code || cp == '\r'.code) {
                dispatchSpecialKey(Key.ENTER)
            } else if (controlArmed) {
                controlArmed = false
                onControlConsumed?.invoke()
                onCharInput?.invoke(cp, Modifiers.CONTROL)
            } else {
                onCharInput?.invoke(cp, Modifiers.NONE)
            }
        }
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = EditorInfo.TYPE_CLASS_TEXT or
            EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!text.isNullOrEmpty()) dispatchText(text)
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!text.isNullOrEmpty()) dispatchText(text)
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(max(1, beforeLength)) { dispatchSpecialKey(Key.BACKSPACE) }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    return handleHardwareKey(event) || super.sendKeyEvent(event)
                }
                return super.sendKeyEvent(event)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleHardwareKey(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun handleHardwareKey(event: KeyEvent): Boolean {
        var mods = Modifiers.NONE
        if (event.isShiftPressed) mods += Modifiers.SHIFT
        if (event.isAltPressed) mods += Modifiers.ALT
        if (event.isCtrlPressed) mods += Modifiers.CONTROL

        val special = when (event.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Key.ENTER
            KeyEvent.KEYCODE_TAB -> Key.TAB
            KeyEvent.KEYCODE_DEL -> Key.BACKSPACE
            KeyEvent.KEYCODE_ESCAPE -> Key.ESCAPE
            KeyEvent.KEYCODE_DPAD_UP -> Key.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> Key.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> Key.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> Key.RIGHT
            KeyEvent.KEYCODE_INSERT -> Key.INSERT
            KeyEvent.KEYCODE_FORWARD_DEL -> Key.DELETE
            KeyEvent.KEYCODE_MOVE_HOME -> Key.HOME
            KeyEvent.KEYCODE_MOVE_END -> Key.END
            KeyEvent.KEYCODE_PAGE_UP -> Key.PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> Key.PAGE_DOWN
            else -> null
        }
        if (special != null) {
            dispatchSpecialKey(special, mods)
            return true
        }
        if (event.keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12) {
            // Forward function keys via character/key path if needed; handled by standard keys above.
            return false
        }
        val unicode = if (mods.control || mods.alt) {
            event.getUnicodeChar(0)
        } else {
            event.unicodeChar
        }
        if (unicode > 0 && (unicode and KeyEvent.META_CTRL_MASK) == 0) {
            if (controlArmed) {
                controlArmed = false
                onControlConsumed?.invoke()
                mods += Modifiers.CONTROL
            }
            onCharInput?.invoke(unicode, mods)
            return true
        }
        return false
    }
}
