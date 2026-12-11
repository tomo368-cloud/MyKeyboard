package sk.tvoja.klavesnica

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import kotlin.math.abs

class SlovakDeadKeyIme : InputMethodService() {

    private enum class PanelMode { LETTERS, SYMBOLS, EMOJI, CLIPBOARD }

    private data class KeyEntry(
        val code: String,
        val button: Button,
        val supportsLongPress: Boolean
    )

    private data class PointerState(
        val pointerId: Int,
        var keyEntry: KeyEntry,
        val startX: Float,
        val startY: Float,
        var committedOnDown: Boolean = false,
        var swipeTriggered: Boolean = false,
        var longPressTriggered: Boolean = false,
        var longPressRunnable: Runnable? = null,
        var popupButtons: List<Pair<String, Button>> = emptyList()
    )

    private var currentMode = PanelMode.LETTERS
    private var isShifted = false
    private var isCapsLock = false
    private var pendingDeadKey: String? = null
    private var selectedEmojiCategory = 0

    private var cachedLongPressMs = 170L
    private var cachedRadiusPx = 20f
    private var cachedAutoSpacePunctuation = true
    private var cachedSwipeUpDiacritics = true
    private var swipeThresholdPx = 50f

    private var lastAutoSpaceAfterSentencePunct = false

    private lateinit var rootLayout: LinearLayout
    private var keyGridContainer: LinearLayout? = null
    private var currentEditorInfo: EditorInfo? = null
    private var altPopup: PopupWindow? = null
    private var statusTextView: TextView? = null
    private var shiftButtonRef: Button? = null

    private val charButtons = mutableListOf<Pair<String, Button>>()
    private val activeKeyEntries = mutableListOf<KeyEntry>()
    private val activePointers = mutableMapOf<Int, PointerState>()

    private val handler = Handler(Looper.getMainLooper())
    private var isDeleting = false

    private val clipboardHistory = mutableListOf<String>()
    private var clipboardManager: ClipboardManager? = null

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val clip = clipboardManager?.primaryClip ?: return@OnPrimaryClipChangedListener
        if (clip.itemCount > 0) {
            val text = clip.getItemAt(0).coerceToText(this)?.toString()?.trim()
            if (!text.isNullOrEmpty()) {
                addClipToHistory(text)
            }
        }
    }

    private val acuteMap = mapOf(
        "a" to "á", "A" to "Á",
        "e" to "é", "E" to "É",
        "i" to "í", "I" to "Í",
        "l" to "ĺ", "L" to "Ĺ",
        "o" to "ó", "O" to "Ó",
        "r" to "ŕ", "R" to "Ŕ",
        "u" to "ú", "U" to "Ú",
        "y" to "ý", "Y" to "Ý"
    )

    private val caronMap = mapOf(
        "c" to "č", "C" to "Č",
        "d" to "ď", "D" to "Ď",
        "l" to "ľ", "L" to "Ľ",
        "n" to "ň", "N" to "Ň",
        "s" to "š", "S" to "Š",
        "t" to "ť", "T" to "Ť",
        "z" to "ž", "Z" to "Ž"
    )

    private val circumflexMap = mapOf("o" to "ô", "O" to "Ô")
    private val umlautMap = mapOf("a" to "ä", "A" to "Ä")

    // Najpoužívanejšia slovenská diakritika pre potiahnutie hore (swipe-up)
    private val swipeUpDiacriticMap = mapOf(
        "a" to "á",
        "c" to "č",
        "d" to "ď",
        "e" to "é",
        "i" to "í",
        "l" to "ľ",
        "n" to "ň",
        "o" to "ó",
        "r" to "ŕ",
        "s" to "š",
        "t" to "ť",
        "u" to "ú",
        "y" to "ý",
        "z" to "ž"
    )

    private val longPressAlternatives = mapOf(
        "a" to listOf("á", "ä"),
        "c" to listOf("č"),
        "d" to listOf("ď"),
        "e" to listOf("é"),
        "i" to listOf("í"),
        "l" to listOf("ľ", "ĺ"),
        "n" to listOf("ň"),
        "o" to listOf("ó", "ô"),
        "r" to listOf("ŕ"),
        "s" to listOf("š"),
        "t" to listOf("ť"),
        "u" to listOf("ú"),
        "y" to listOf("ý"),
        "z" to listOf("ž"),
        "." to listOf("?", "!")
    )

    private val letterRows = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "´"),
        listOf("SHIFT", "y", "x", "c", "v", "b", "n", "m", "ˇ", "DEL"),
        listOf("123", ",", "EMOJI", "SPACE", ".", "ENTER")
    )

    private val symbolRows = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("@", "#", "€", "_", "&", "-", "+", "(", ")", "/"),
        listOf("^", "¨", "*", "\"", "'", ":", ";", "!", "?", "DEL"),
        listOf("ABC", ",", "EMOJI", "SPACE", ".", "ENTER")
    )

    private val emojiCategories = listOf(
        "😀" to listOf(
            "😀", "😃", "😄", "😁", "😆", "😅", "🤣", "😂",
            "🙂", "🙃", "😉", "😊", "😇", "🥰", "😍", "🤩",
            "😘", "😋", "😛", "😜", "🤪", "😝", "🤗", "🤭",
            "🤫", "🤔", "🤐", "🤨", "😐", "😑", "😶", "😏",
            "😒", "🙄", "😬", "😌", "😔", "😪", "😴", "😷",
            "🤒", "🤕", "🤢", "🤮", "🤧", "🥵", "🥶", "🥴",
            "😵", "🤯", "🤠", "🥳", "😎", "🤓", "🧐", "😕",
            "😟", "🙁", "😮", "😯", "😲", "😳", "🥺", "😦",
            "😭", "😤", "😠", "😡", "🤬", "😈", "💀", "💩"
        ),
        "👍" to listOf(
            "👍", "👎", "👌", "🤌", "🤏", "✌️", "🤞", "🤟",
            "🤘", "🤙", "👈", "👉", "👆", "👇", "☝️", "👋",
            "🤚", "🖐️", "✋", "🖖", "👏", "🙌", "👐", "🤲",
            "🤝", "🙏", "✍️", "💪", "🦾", "👀", "🧠", "🫀"
        ),
        "❤️" to listOf(
            "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍",
            "🤎", "💔", "❣️", "💕", "💞", "💓", "💗", "💖",
            "💘", "💝", "🔥", "✨", "⭐", "🌟", "💫", "💥",
            "💯", "✅", "❌", "⚠️", "🚀", "🎉", "🎊", "🏆"
        ),
        "☕" to listOf(
            "☕", "🍵", "🥤", "🍺", "🍻", "🥂", "🍷", "🥃",
            "🍕", "🍔", "🍟", "🌭", "🥪", "🌮", "🥩", "🍗",
            "🍎", "🍌", "🍓", "🍑", "🥑", "🥦", "🍰", "🍫"
        ),
        "🐶" to listOf(
            "🐶", "🐕", "🐩", "🐺", "🦊", "🐱", "🦁", "🐯",
            "🐴", "🦄", "🐮", "🐷", "🐻", "🐼", "🐨", "🐸",
            "🐵", "🐔", "🐧", "🐦", "🦅", "🦉", "🐝", "🦋"
        )
    )

    override fun onCreate() {
        super.onCreate()
        loadClipboardHistory()
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager?.addPrimaryClipChangedListener(clipListener)
    }

    override fun onDestroy() {
        clipboardManager?.removePrimaryClipChangedListener(clipListener)
        clearAllPointers()
        altPopup?.dismiss()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111111"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        buildKeyboard()
        return rootLayout
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentEditorInfo = info
        pendingDeadKey = null
        lastAutoSpaceAfterSentencePunct = false
        clearAllPointers()
        altPopup?.dismiss()

        val caps = info?.inputType?.and(InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) != 0
        if (caps && !isCapsLock) {
            isShifted = true
        }
        buildKeyboard()
    }

    private fun getPrefs() = getSharedPreferences("keyboard_prefs", Context.MODE_PRIVATE)

    private fun clearAllPointers() {
        for (state in activePointers.values) {
            state.longPressRunnable?.let { handler.removeCallbacks(it) }
            state.keyEntry.button.isPressed = false
        }
        activePointers.clear()
        isDeleting = false
        handler.removeCallbacks(deleteRunnable)
    }

    private fun buildKeyboard() {
        clearAllPointers()
        rootLayout.removeAllViews()
        charButtons.clear()
        activeKeyEntries.clear()
        shiftButtonRef = null
        keyGridContainer = null

        val prefs = getPrefs()
        val density = resources.displayMetrics.density
        val keyHeightPx = (prefs.getInt("key_height_dp", 50) * density).toInt()
        val gapPx = (prefs.getInt("key_gap_dp", 6) * density).toInt()
        cachedRadiusPx = prefs.getInt("key_radius_dp", 10) * density
        cachedLongPressMs = prefs.getInt("long_press_ms", 170).toLong()
        cachedAutoSpacePunctuation = prefs.getBoolean("auto_space_punctuation", true)
        cachedSwipeUpDiacritics = prefs.getBoolean("swipe_up_diacritics", true)
        swipeThresholdPx = 24f * density

        rootLayout.setPadding(gapPx, gapPx, gapPx, (gapPx * 1.5f).toInt())

        rootLayout.addView(buildTopToolbar(density, gapPx, cachedRadiusPx))

        when (currentMode) {
            PanelMode.LETTERS -> buildMultiTouchKeyGrid(letterRows, keyHeightPx, gapPx, cachedRadiusPx)
            PanelMode.SYMBOLS -> buildMultiTouchKeyGrid(symbolRows, keyHeightPx, gapPx, cachedRadiusPx)
            PanelMode.EMOJI -> buildEmojiPanel(keyHeightPx, gapPx, cachedRadiusPx)
            PanelMode.CLIPBOARD -> buildClipboardPanel(keyHeightPx, gapPx, cachedRadiusPx)
        }
    }

    private fun updateShiftVisuals() {
        for ((rawKey, btn) in charButtons) {
            btn.text = formatKeyLabel(rawKey)
        }
        shiftButtonRef?.let { btn ->
            btn.text = formatKeyLabel("SHIFT")
            val bgHex = if (isShifted || isCapsLock) "#2E5BFF" else "#2A2A2A"
            btn.background = createKeyDrawable(bgHex, "#444444", cachedRadiusPx)
        }
    }

    private fun updateStatusIndicator() {
        statusTextView?.text = if (pendingDeadKey != null) "Čaká znak pre: $pendingDeadKey" else ""
    }

    private fun buildTopToolbar(density: Float, gapPx: Int, radiusPx: Float): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (38 * density).toInt()
            ).apply {
                setMargins(gapPx / 2, 0, gapPx / 2, gapPx)
            }
        }

        val clipActive = currentMode == PanelMode.CLIPBOARD
        val clipBtn = Button(this).apply {
            text = if (clipActive) "⌨️ Klávesnica" else "📋 Schránka"
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
            background = createKeyDrawable(
                if (clipActive) "#2E5BFF" else "#232323",
                "#3B6EFF",
                radiusPx
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                currentMode = if (clipActive) PanelMode.LETTERS else PanelMode.CLIPBOARD
                buildKeyboard()
            }
        }
        bar.addView(clipBtn)

        val statusText = TextView(this).apply {
            text = if (pendingDeadKey != null) "Čaká znak pre: $pendingDeadKey" else ""
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#60A5FA"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusTextView = statusText
        bar.addView(statusText)

        val settingsBtn = Button(this).apply {
            text = "⚙️"
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 0)
            background = createKeyDrawable("#232323", "#3A3A3A", radiusPx)
            layoutParams = LinearLayout.LayoutParams(
                (42 * density).toInt(),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener {
                val intent = Intent(this@SlovakDeadKeyIme, SettingsActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            }
        }
        bar.addView(settingsBtn)

        return bar
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildMultiTouchKeyGrid(rows: List<List<String>>, keyHeightPx: Int, gapPx: Int, radiusPx: Float) {
        val density = resources.displayMetrics.density
        val halfGap = gapPx / 2

        val gridContainer = object : LinearLayout(this) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

            override fun onTouchEvent(event: MotionEvent): Boolean {
                handleGridTouchEvent(this, event)
                return true
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        keyGridContainer = gridContainer

        for ((rowIndex, row) in rows.withIndex()) {
            val isNumberRow = rowIndex == 0
            val actualHeight = if (isNumberRow) (keyHeightPx * 0.82f).toInt() else keyHeightPx

            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, halfGap, 0, halfGap)
                }
            }

            for (keyCode in row) {
                val isDiacriticKey = keyCode in listOf("´", "ˇ", "^", "¨")

                val weight = when (keyCode) {
                    "SPACE" -> 3.6f
                    "SHIFT", "DEL", "123", "ABC", "ENTER" -> 1.35f
                    "EMOJI" -> 1.15f
                    else -> 1.0f
                }

                val normalColor = when {
                    isDiacriticKey -> "#2E5BFF"
                    keyCode == "ENTER" -> "#00A86B"
                    keyCode == "SHIFT" -> if (isShifted || isCapsLock) "#2E5BFF" else "#2A2A2A"
                    keyCode in listOf("DEL", "123", "ABC", "EMOJI") -> "#2A2A2A"
                    isNumberRow -> "#1A1A1A"
                    else -> "#222222"
                }

                val pressedColor = when {
                    isDiacriticKey -> "#5B7FFF"
                    keyCode == "ENTER" -> "#00D084"
                    else -> "#444444"
                }

                val btn = Button(this).apply {
                    text = formatKeyLabel(keyCode)
                    isAllCaps = false
                    includeFontPadding = false
                    minWidth = 0
                    minHeight = 0
                    isClickable = false
                    isFocusable = false
                    gravity = Gravity.CENTER

                    textSize = when {
                        keyCode in listOf("´", "ˇ") -> 28f
                        keyCode in listOf("^", "¨") -> 25f
                        isNumberRow -> 15f
                        else -> 18f
                    }

                    if (keyCode in listOf("´", "ˇ")) {
                        setPadding(0, (7 * density).toInt(), 0, 0)
                    } else {
                        setPadding(0, 0, 0, 0)
                    }

                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    background = createKeyDrawable(normalColor, pressedColor, radiusPx)

                    layoutParams = LinearLayout.LayoutParams(0, actualHeight, weight).apply {
                        setMargins(halfGap, 0, halfGap, 0)
                    }
                }

                if (keyCode.length == 1 && keyCode[0].isLetter()) {
                    charButtons.add(keyCode to btn)
                }
                if (keyCode == "SHIFT") {
                    shiftButtonRef = btn
                }

                val hasLongPress = keyCode in listOf("SHIFT", "DEL", "SPACE") ||
                    longPressAlternatives.containsKey(keyCode.lowercase())

                activeKeyEntries.add(KeyEntry(keyCode, btn, hasLongPress))
                rowLayout.addView(btn)
            }
            gridContainer.addView(rowLayout)
        }

        rootLayout.addView(gridContainer)
    }

    private fun findKeyAt(container: View, x: Float, y: Float): KeyEntry? {
        if (activeKeyEntries.isEmpty()) return null
        val cLoc = IntArray(2)
        container.getLocationOnScreen(cLoc)
        val screenX = cLoc[0] + x
        val screenY = cLoc[1] + y

        val bLoc = IntArray(2)
        var bestEntry: KeyEntry? = null
        var bestDistSq = Float.MAX_VALUE

        for (entry in activeKeyEntries) {
            val b = entry.button
            b.getLocationOnScreen(bLoc)
            val left = bLoc[0].toFloat()
            val top = bLoc[1].toFloat()
            val right = left + b.width
            val bottom = top + b.height

            if (screenX >= left && screenX <= right && screenY >= top && screenY <= bottom) {
                return entry
            }

            val cx = (left + right) / 2f
            val cy = (top + bottom) / 2f
            val dx = screenX - cx
            val dy = screenY - cy
            val distSq = dx * dx + dy * dy
            if (distSq < bestDistSq) {
                bestDistSq = distSq
                bestEntry = entry
            }
        }
        return bestEntry
    }

    private fun handleGridTouchEvent(container: View, event: MotionEvent) {
        val action = event.actionMasked
        val index = event.actionIndex
        val pointerId = event.getPointerId(index)

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (activePointers.isNotEmpty()) {
                    val existingIds = activePointers.keys.toList()
                    for (oldId in existingIds) {
                        val oldState = activePointers.remove(oldId) ?: continue
                        finalizePointerEarlyOnRollover(oldState)
                    }
                }

                val x = event.getX(index)
                val y = event.getY(index)
                val entry = findKeyAt(container, x, y) ?: return
                onKeyFingerDown(pointerId, entry, x, y)
            }

            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val pId = event.getPointerId(i)
                    val state = activePointers[pId] ?: continue
                    val curX = event.getX(i)
                    val curY = event.getY(i)

                    // Detekcia potiahnutia prsta hore (swipe-up) pre najčastejšiu SK diakritiku
                    if (cachedSwipeUpDiacritics &&
                        !state.swipeTriggered &&
                        !state.committedOnDown &&
                        !state.longPressTriggered
                    ) {
                        val dx = curX - state.startX
                        val dy = curY - state.startY
                        if (dy < -swipeThresholdPx && abs(dy) > abs(dx) * 1.15f) {
                            val mapped = swipeUpDiacriticMap[state.keyEntry.code.lowercase()]
                            if (mapped != null) {
                                state.swipeTriggered = true
                                state.longPressRunnable?.let { handler.removeCallbacks(it) }
                                state.keyEntry.button.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                val outChar = if (isShifted || isCapsLock) mapped.uppercase() else mapped
                                commitTextWithSmartRules(outChar)
                                continue
                            }
                        }
                    }

                    if (state.longPressTriggered && state.popupButtons.isNotEmpty()) {
                        val cLoc = IntArray(2)
                        container.getLocationOnScreen(cLoc)
                        val rawX = (cLoc[0] + curX).toInt()
                        val rawY = (cLoc[1] + curY).toInt()
                        val loc = IntArray(2)
                        for ((_, pBtn) in state.popupButtons) {
                            pBtn.getLocationOnScreen(loc)
                            val rect = Rect(loc[0], loc[1] - 60, loc[0] + pBtn.width, loc[1] + pBtn.height + 80)
                            pBtn.isPressed = rect.contains(rawX, rawY)
                        }
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val state = activePointers.remove(pointerId) ?: return
                onKeyFingerUp(state)
            }

            MotionEvent.ACTION_CANCEL -> {
                clearAllPointers()
            }
        }
    }

    private fun onKeyFingerDown(pointerId: Int, entry: KeyEntry, x: Float, y: Float) {
        val btn = entry.button
        val keyCode = entry.code
        btn.isPressed = true
        btn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)

        val state = PointerState(pointerId = pointerId, keyEntry = entry, startX = x, startY = y)

        when (keyCode) {
            "DEL" -> {
                state.committedOnDown = true
                performDelete()
                isDeleting = true
                handler.postDelayed(deleteRunnable, 340)
            }

            "SHIFT" -> {
                val r = Runnable {
                    state.longPressTriggered = true
                    btn.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    isCapsLock = !isCapsLock
                    isShifted = isCapsLock
                    updateShiftVisuals()
                }
                state.longPressRunnable = r
                handler.postDelayed(r, 280)
            }

            "SPACE" -> {
                val r = Runnable {
                    state.longPressTriggered = true
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showInputMethodPicker()
                }
                state.longPressRunnable = r
                handler.postDelayed(r, 380)
            }

            else -> {
                val canSwipe = cachedSwipeUpDiacritics && swipeUpDiacriticMap.containsKey(keyCode.lowercase())
                if (!entry.supportsLongPress && !canSwipe) {
                    state.committedOnDown = true
                    handleKeyPress(keyCode)
                } else if (entry.supportsLongPress) {
                    val r = Runnable {
                        if (state.swipeTriggered) return@Runnable
                        val baseAlternatives = longPressAlternatives[keyCode.lowercase()]
                        if (!baseAlternatives.isNullOrEmpty()) {
                            state.longPressTriggered = true
                            btn.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            val alternatives = if (isShifted || isCapsLock) {
                                baseAlternatives.map { it.uppercase() }
                            } else {
                                baseAlternatives
                            }
                            state.popupButtons = showAlternativesPopup(btn, alternatives, cachedRadiusPx)
                        }
                    }
                    state.longPressRunnable = r
                    handler.postDelayed(r, cachedLongPressMs)
                }
            }
        }

        activePointers[pointerId] = state
    }

    private fun finalizePointerEarlyOnRollover(state: PointerState) {
        state.longPressRunnable?.let { handler.removeCallbacks(it) }
        state.keyEntry.button.isPressed = false

        if (state.keyEntry.code == "DEL") {
            isDeleting = false
            handler.removeCallbacks(deleteRunnable)
            return
        }

        if (state.committedOnDown || state.swipeTriggered || state.longPressTriggered) {
            return
        }

        when (state.keyEntry.code) {
            "SHIFT" -> toggleShiftTap()
            "SPACE" -> {
                lastAutoSpaceAfterSentencePunct = false
                flushPendingDeadKey()
                currentInputConnection?.commitText(" ", 1)
            }
            else -> handleKeyPress(state.keyEntry.code)
        }
    }

    private fun onKeyFingerUp(state: PointerState) {
        state.longPressRunnable?.let { handler.removeCallbacks(it) }
        state.keyEntry.button.isPressed = false

        if (state.keyEntry.code == "DEL") {
            isDeleting = false
            handler.removeCallbacks(deleteRunnable)
            return
        }

        if (state.committedOnDown || state.swipeTriggered) {
            return
        }

        if (state.longPressTriggered) {
            if (state.popupButtons.isNotEmpty()) {
                val selectedBtn = state.popupButtons.firstOrNull { it.second.isPressed }
                    ?: if (state.popupButtons.size == 1) state.popupButtons.first() else null

                if (selectedBtn != null) {
                    altPopup?.dismiss()
                    altPopup = null
                    commitTextWithSmartRules(selectedBtn.first)
                }
            }
            return
        }

        when (state.keyEntry.code) {
            "SHIFT" -> toggleShiftTap()
            "SPACE" -> {
                lastAutoSpaceAfterSentencePunct = false
                flushPendingDeadKey()
                currentInputConnection?.commitText(" ", 1)
            }
            else -> handleKeyPress(state.keyEntry.code)
        }
    }

    private fun toggleShiftTap() {
        if (isCapsLock) {
            isCapsLock = false
            isShifted = false
        } else {
            isShifted = !isShifted
        }
        updateShiftVisuals()
    }

    private fun showAlternativesPopup(
        anchor: View,
        options: List<String>,
        radiusPx: Float
    ): List<Pair<String, Button>> {
        altPopup?.dismiss()
        val density = resources.displayMetrics.density
        val pad = (6 * density).toInt()
        val createdButtons = mutableListOf<Pair<String, Button>>()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2B2B2B"))
                cornerRadius = radiusPx
                setStroke((1 * density).toInt(), Color.parseColor("#555555"))
            }
        }

        options.forEachIndexed { index, symbol ->
            val optionBtn = Button(this).apply {
                text = symbol
                isAllCaps = false
                textSize = 22f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(0, 0, 0, 0)
                background = createKeyDrawable(
                    if (index == 0) "#2E5BFF" else "#3A3A3A",
                    "#5B7FFF",
                    radiusPx
                )
                layoutParams = LinearLayout.LayoutParams(
                    (50 * density).toInt(),
                    (48 * density).toInt()
                ).apply {
                    setMargins(pad / 2, 0, pad / 2, 0)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    altPopup?.dismiss()
                    altPopup = null
                    commitTextWithSmartRules(symbol)
                }
            }
            createdButtons.add(symbol to optionBtn)
            container.addView(optionBtn)
        }

        val popup = PopupWindow(
            container,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            false
        ).apply {
            isOutsideTouchable = true
            elevation = 14 * density
        }

        container.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val xOffset = (anchor.width - container.measuredWidth) / 2
        val yOffset = -(anchor.height + container.measuredHeight + (8 * density).toInt())
        popup.showAsDropDown(anchor, xOffset, yOffset)
        altPopup = popup

        return createdButtons
    }

    private fun handleKeyPress(key: String) {
        val ic = currentInputConnection ?: return

        when (key) {
            "123" -> {
                currentMode = PanelMode.SYMBOLS
                pendingDeadKey = null
                lastAutoSpaceAfterSentencePunct = false
                buildKeyboard()
            }
            "ABC" -> {
                currentMode = PanelMode.LETTERS
                pendingDeadKey = null
                lastAutoSpaceAfterSentencePunct = false
                buildKeyboard()
            }
            "EMOJI" -> {
                currentMode = PanelMode.EMOJI
                lastAutoSpaceAfterSentencePunct = false
                flushPendingDeadKey()
                buildKeyboard()
            }
            "ENTER" -> {
                lastAutoSpaceAfterSentencePunct = false
                flushPendingDeadKey()
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
            "´", "ˇ", "^", "¨" -> handleDiacriticKey(key)
            else -> handleCharacterKey(key)
        }
    }

    private fun handleDiacriticKey(diacritic: String) {
        val ic = currentInputConnection ?: return
        lastAutoSpaceAfterSentencePunct = false
        val map = getMapForDiacritic(diacritic)

        val prevChar = ic.getTextBeforeCursor(1, 0)?.toString()
        if (!prevChar.isNullOrEmpty() && map.containsKey(prevChar)) {
            val transformed = map[prevChar]!!
            ic.deleteSurroundingText(1, 0)
            ic.commitText(transformed, 1)
            pendingDeadKey = null
            updateStatusIndicator()
            return
        }

        flushPendingDeadKey()
        pendingDeadKey = diacritic
        ic.setComposingText(diacritic, 1)
        updateStatusIndicator()
    }

    private fun handleCharacterKey(rawKey: String) {
        val charToType = if (isShifted || isCapsLock) rawKey.uppercase() else rawKey
        commitTextWithSmartRules(charToType)
    }

    private fun commitTextWithSmartRules(textToCommit: String) {
        val ic = currentInputConnection ?: return

        if (pendingDeadKey != null) {
            val map = getMapForDiacritic(pendingDeadKey!!)
            val combined = map[textToCommit]
            if (combined != null) {
                ic.commitText(combined, 1)
            } else {
                ic.commitText(pendingDeadKey + textToCommit, 1)
            }
            pendingDeadKey = null
            lastAutoSpaceAfterSentencePunct = false
            updateStatusIndicator()
        } else {
            when (textToCommit) {
                ".", "?", "!" -> {
                    if (cachedAutoSpacePunctuation) {
                        val before = ic.getTextBeforeCursor(2, 0)?.toString() ?: ""
                        val shouldStripPrevAutoSpace = lastAutoSpaceAfterSentencePunct &&
                            before.length == 2 &&
                            (before[0] == '.' || before[0] == '?' || before[0] == '!') &&
                            before[1] == ' '

                        if (shouldStripPrevAutoSpace) {
                            ic.deleteSurroundingText(1, 0)
                        }
                        ic.commitText("$textToCommit ", 1)
                        lastAutoSpaceAfterSentencePunct = true
                    } else {
                        ic.commitText(textToCommit, 1)
                        lastAutoSpaceAfterSentencePunct = false
                    }

                    if (!isCapsLock) {
                        isShifted = true
                        updateShiftVisuals()
                    }
                    return
                }
                "," -> {
                    lastAutoSpaceAfterSentencePunct = false
                    if (cachedAutoSpacePunctuation) {
                        ic.commitText(", ", 1)
                    } else {
                        ic.commitText(",", 1)
                    }
                    return
                }
                else -> {
                    lastAutoSpaceAfterSentencePunct = false
                    ic.commitText(textToCommit, 1)
                }
            }
        }

        if (isShifted && !isCapsLock) {
            isShifted = false
            updateShiftVisuals()
        }
    }

    private fun flushPendingDeadKey() {
        if (pendingDeadKey != null) {
            currentInputConnection?.commitText(pendingDeadKey, 1)
            pendingDeadKey = null
            updateStatusIndicator()
        }
    }

    private fun getMapForDiacritic(diacritic: String): Map<String, String> = when (diacritic) {
        "´" -> acuteMap
        "ˇ" -> caronMap
        "^" -> circumflexMap
        "¨" -> umlautMap
        else -> emptyMap()
    }

    private fun formatKeyLabel(key: String): String = when (key) {
        "SHIFT" -> if (isCapsLock) "⇪" else "⇧"
        "DEL" -> "⌫"
        "EMOJI" -> "😀"
        "SPACE" -> "Medzerník"
        "ENTER" -> "↵"
        else -> if ((isShifted || isCapsLock) && key.length == 1) key.uppercase() else key
    }

    private val deleteRunnable = object : Runnable {
        override fun run() {
            if (isDeleting) {
                performDelete()
                handler.postDelayed(this, 55)
            }
        }
    }

    private fun performDelete() {
        val ic = currentInputConnection ?: return
        lastAutoSpaceAfterSentencePunct = false
        if (pendingDeadKey != null) {
            pendingDeadKey = null
            ic.finishComposingText()
            ic.deleteSurroundingText(1, 0)
            updateStatusIndicator()
        } else {
            val selected = ic.getSelectedText(0)
            if (selected.isNullOrEmpty()) {
                ic.deleteSurroundingText(1, 0)
            } else {
                ic.commitText("", 1)
            }
        }
    }

    private fun buildEmojiPanel(keyHeightPx: Int, gapPx: Int, radiusPx: Float) {
        val density = resources.displayMetrics.density
        val totalHeight = (keyHeightPx * 4.6f).toInt()

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                totalHeight
            )
        }

        val catRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (40 * density).toInt()
            ).apply {
                setMargins(0, 0, 0, gapPx)
            }
        }

        emojiCategories.forEachIndexed { index, (icon, _) ->
            val selected = index == selectedEmojiCategory
            val tabBtn = Button(this).apply {
                text = icon
                textSize = 18f
                setPadding(0, 0, 0, 0)
                background = createKeyDrawable(
                    if (selected) "#2E5BFF" else "#222222",
                    "#3B6EFF",
                    radiusPx
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(gapPx / 2, 0, gapPx / 2, 0)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    selectedEmojiCategory = index
                    buildKeyboard()
                }
            }
            catRow.addView(tabBtn)
        }
        panel.addView(catRow)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val emojis = emojiCategories[selectedEmojiCategory].second
        val cols = 8
        for (chunk in emojis.chunked(cols)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (44 * density).toInt()
                )
            }
            for (i in 0 until cols) {
                val emoji = chunk.getOrNull(i)
                val cell = Button(this).apply {
                    text = emoji ?: ""
                    textSize = 22f
                    setPadding(0, 0, 0, 0)
                    background = if (emoji != null) createKeyDrawable("#181818", "#333333", radiusPx) else null
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        setMargins(2, 2, 2, 2)
                    }
                    if (emoji != null) {
                        setOnClickListener {
                            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            lastAutoSpaceAfterSentencePunct = false
                            flushPendingDeadKey()
                            currentInputConnection?.commitText(emoji, 1)
                        }
                    }
                }
                row.addView(cell)
            }
            grid.addView(row)
        }
        scroll.addView(grid)
        panel.addView(scroll)

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (44 * density).toInt()
            ).apply {
                setMargins(0, gapPx, 0, 0)
            }
        }

        val backBtn = Button(this).apply {
            text = "ABC"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = createKeyDrawable("#2A2A2A", "#444444", radiusPx)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.5f).apply {
                setMargins(gapPx / 2, 0, gapPx / 2, 0)
            }
            setOnClickListener {
                currentMode = PanelMode.LETTERS
                buildKeyboard()
            }
        }

        val delBtn = Button(this).apply {
            text = "⌫"
            textSize = 18f
            setTextColor(Color.WHITE)
            background = createKeyDrawable("#2A2A2A", "#444444", radiusPx)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(gapPx / 2, 0, gapPx / 2, 0)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                performDelete()
            }
        }

        bottomBar.addView(backBtn)
        bottomBar.addView(delBtn)
        panel.addView(bottomBar)

        rootLayout.addView(panel)
    }

    private fun buildClipboardPanel(keyHeightPx: Int, gapPx: Int, radiusPx: Float) {
        val density = resources.displayMetrics.density
        val totalHeight = (keyHeightPx * 4.8f).toInt()

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                totalHeight
            )
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gapPx / 2, 0, gapPx / 2, gapPx)
        }

        val latestShot = queryLatestScreenshot()
        if (latestShot != null) {
            val (shotId, shotMime) = latestShot
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt())
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1D283A"))
                    cornerRadius = radiusPx
                    setStroke((1 * density).toInt(), Color.parseColor("#2E5BFF"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 0, 0, gapPx)
                }
            }

            val thumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(
                    (56 * density).toInt(),
                    (56 * density).toInt()
                )
                try {
                    val mediaUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, shotId)
                    contentResolver.openInputStream(mediaUri)?.use { stream ->
                        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                        setImageBitmap(BitmapFactory.decodeStream(stream, null, opts))
                    }
                } catch (_: Exception) {
                }
            }
            card.addView(thumb)

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((12 * density).toInt(), 0, (8 * density).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val shotTitle = TextView(this).apply {
                text = "Posledný screenshot"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            }
            val shotSub = TextView(this).apply {
                text = "Vloží obrázok priamo ako prílohu"
                textSize = 12f
                setTextColor(Color.parseColor("#93C5FD"))
            }
            infoCol.addView(shotTitle)
            infoCol.addView(shotSub)
            card.addView(infoCol)

            val attachBtn = Button(this).apply {
                text = "Vložiť"
                isAllCaps = false
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = createKeyDrawable("#2E5BFF", "#5B7FFF", radiusPx)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    (40 * density).toInt()
                )
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    commitScreenshotImage(shotId, shotMime)
                }
            }
            card.addView(attachBtn)
            container.addView(card)
        } else if (!hasMediaPermission()) {
            val warnBtn = Button(this).apply {
                text = "⚠️ Povoliť prístup k screenshotom v nastaveniach"
                isAllCaps = false
                textSize = 13f
                setTextColor(Color.parseColor("#FDE047"))
                background = createKeyDrawable("#262216", "#3A3320", radiusPx)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (44 * density).toInt()
                ).apply {
                    setMargins(0, 0, 0, gapPx)
                }
                setOnClickListener {
                    val intent = Intent(this@SlovakDeadKeyIme, SettingsActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                }
            }
            container.addView(warnBtn)
        }

        if (clipboardHistory.isEmpty()) {
            val emptyText = TextView(this).apply {
                text = "Schránka je zatiaľ prázdna. Skopíruj ľubovoľný text a uloží sa sem."
                textSize = 14f
                setTextColor(Color.parseColor("#888888"))
                gravity = Gravity.CENTER
                setPadding(0, (24 * density).toInt(), 0, (24 * density).toInt())
            }
            container.addView(emptyText)
        } else {
            for (item in clipboardHistory) {
                val itemBtn = Button(this).apply {
                    text = item
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setPadding((14 * density).toInt(), (10 * density).toInt(), (14 * density).toInt(), (10 * density).toInt())
                    background = createKeyDrawable("#202020", "#353535", radiusPx)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 0, 0, gapPx / 2)
                    }
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        lastAutoSpaceAfterSentencePunct = false
                        flushPendingDeadKey()
                        currentInputConnection?.commitText(item, 1)
                        currentMode = PanelMode.LETTERS
                        buildKeyboard()
                    }
                }
                container.addView(itemBtn)
            }
        }

        scroll.addView(container)
        rootLayout.addView(scroll)
    }

    private fun hasMediaPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun queryLatestScreenshot(): Pair<Long, String>? {
        if (!hasMediaPermission()) return null
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DISPLAY_NAME
        )
        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?"
        } else {
            "${MediaStore.Images.Media.DATA} LIKE ? OR ${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?"
        }
        val args = arrayOf("%Screenshot%", "%Screenshot%")
        val sort = "${MediaStore.Images.Media.DATE_ADDED} DESC"

        try {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                sort
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    val mime = cursor.getString(1) ?: "image/png"
                    return id to mime
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun commitScreenshotImage(imageId: Long, mimeType: String) {
        val ic = currentInputConnection ?: return
        val editorInfo = currentEditorInfo ?: return

        val contentUri = Uri.parse("content://sk.tvoja.klavesnica.screenshots/$imageId")
        val supportedMimes = editorInfo.contentMimeTypes ?: emptyArray()
        val acceptsImage = supportedMimes.any {
            ClipDescription.compareMimeTypes(it, mimeType) || ClipDescription.compareMimeTypes(it, "image/*")
        }

        if (!acceptsImage) {
            Toast.makeText(this, "Toto textové pole nepodporuje vkladanie obrázkov", Toast.LENGTH_SHORT).show()
            return
        }

        val description = ClipDescription("Screenshot", arrayOf(mimeType))
        val inputContentInfo = InputContentInfo(contentUri, description, null)
        val flags = InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION

        val success = ic.commitContent(inputContentInfo, flags, null)
        if (success) {
            lastAutoSpaceAfterSentencePunct = false
            currentMode = PanelMode.LETTERS
            buildKeyboard()
        } else {
            Toast.makeText(this, "Nepodarilo sa vložiť screenshot", Toast.LENGTH_SHORT).show()
        }
    }

    private fun addClipToHistory(text: String) {
        clipboardHistory.remove(text)
        clipboardHistory.add(0, text)
        while (clipboardHistory.size > 30) {
            clipboardHistory.removeAt(clipboardHistory.lastIndex)
        }
        val arr = JSONArray()
        clipboardHistory.forEach { arr.put(it) }
        getPrefs().edit().putString("clipboard_history_json", arr.toString()).apply()
    }

    private fun loadClipboardHistory() {
        clipboardHistory.clear()
        val raw = getPrefs().getString("clipboard_history_json", null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                clipboardHistory.add(arr.getString(i))
            }
        } catch (_: Exception) {
        }
    }

    private fun createKeyDrawable(normalHex: String, pressedHex: String, radiusPx: Float): StateListDrawable {
        val normal = GradientDrawable().apply {
            setColor(Color.parseColor(normalHex))
            cornerRadius = radiusPx
        }
        val pressed = GradientDrawable().apply {
            setColor(Color.parseColor(pressedHex))
            cornerRadius = radiusPx
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }
}
