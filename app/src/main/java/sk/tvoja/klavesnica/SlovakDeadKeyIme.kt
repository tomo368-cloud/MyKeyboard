package sk.tvoja.klavesnica

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout

class SlovakDeadKeyIme : InputMethodService() {

    private var isShifted = false
    private var isCapsLock = false
    private var isSymbolMode = false
    private var pendingDeadKey: String? = null

    private lateinit var rootLayout: LinearLayout

    // Mapovanie pre dĺžeň (´)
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

    // Mapovanie pre mäkčeň (ˇ)
    private val caronMap = mapOf(
        "c" to "č", "C" to "Č",
        "d" to "ď", "D" to "Ď",
        "l" to "ľ", "L" to "Ľ",
        "n" to "ň", "N" to "Ň",
        "s" to "š", "S" to "Š",
        "t" to "ť", "T" to "Ť",
        "z" to "ž", "Z" to "Ž"
    )

    // Mapovanie pre vokáň (^) a prehlásku (¨)
    private val circumflexMap = mapOf("o" to "ô", "O" to "Ô")
    private val umlautMap = mapOf("a" to "ä", "A" to "Ä")

    private val letterRows = listOf(
        listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "´"),
        listOf("SHIFT", "y", "x", "c", "v", "b", "n", "m", "ˇ", "DEL"),
        listOf("123", ",", "SPACE", ".", "ENTER")
    )

    private val symbolRows = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("@", "#", "€", "_", "&", "-", "+", "(", ")", "/"),
        listOf("^", "¨", "*", "\"", "'", ":", ";", "!", "?", "DEL"),
        listOf("ABC", ",", "SPACE", ".", "ENTER")
    )

    override fun onCreateInputView(): View {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(8, 12, 8, 16)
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
        pendingDeadKey = null
        val caps = info?.inputType?.and(InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) != 0
        if (caps && !isCapsLock) {
            isShifted = true
            buildKeyboard()
        }
    }

    private fun buildKeyboard() {
        rootLayout.removeAllViews()

        val rows = if (isSymbolMode) symbolRows else letterRows
        val keyHeightPx = (48 * resources.displayMetrics.density).toInt()

        for (row in rows) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 4, 0, 4)
                }
            }

            for (keyCode in row) {
                val weight = when (keyCode) {
                    "SPACE" -> 4.2f
                    "SHIFT", "DEL", "123", "ABC", "ENTER" -> 1.4f
                    else -> 1.0f
                }

                val btn = Button(this).apply {
                    text = formatKeyLabel(keyCode)
                    isAllCaps = false
                    textSize = if (keyCode in listOf("´", "ˇ", "^", "¨")) 22f else 17f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    setPadding(0, 0, 0, 0)

                    setBackgroundColor(
                        when (keyCode) {
                            "´", "ˇ", "^", "¨" -> Color.parseColor("#2E5BFF")
                            "ENTER" -> Color.parseColor("#00A86B")
                            "SHIFT", "DEL", "123", "ABC" -> Color.parseColor("#2A2A2A")
                            else -> Color.parseColor("#1E1E1E")
                        }
                    )

                    layoutParams = LinearLayout.LayoutParams(0, keyHeightPx, weight).apply {
                        setMargins(4, 0, 4, 0)
                    }

                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        handleKeyPress(keyCode)
                    }

                    if (keyCode == "SHIFT") {
                        setOnLongClickListener {
                            isCapsLock = !isCapsLock
                            isShifted = isCapsLock
                            buildKeyboard()
                            true
                        }
                    }

                    if (keyCode == "SPACE") {
                        setOnLongClickListener {
                            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                            imm.showInputMethodPicker()
                            true
                        }
                    }
                }
                rowLayout.addView(btn)
            }
            rootLayout.addView(rowLayout)
        }
    }

    private fun handleKeyPress(key: String) {
        val ic = currentInputConnection ?: return

        when (key) {
            "SHIFT" -> {
                if (isCapsLock) {
                    isCapsLock = false
                    isShifted = false
                } else {
                    isShifted = !isShifted
                }
                buildKeyboard()
            }
            "123", "ABC" -> {
                isSymbolMode = !isSymbolMode
                pendingDeadKey = null
                buildKeyboard()
            }
            "DEL" -> {
                if (pendingDeadKey != null) {
                    pendingDeadKey = null
                    ic.finishComposingText()
                    ic.deleteSurroundingText(1, 0)
                } else {
                    val selected = ic.getSelectedText(0)
                    if (selected.isNullOrEmpty()) {
                        ic.deleteSurroundingText(1, 0)
                    } else {
                        ic.commitText("", 1)
                    }
                }
            }
            "SPACE" -> {
                flushPendingDeadKey()
                ic.commitText(" ", 1)
            }
            "ENTER" -> {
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
        val map = getMapForDiacritic(diacritic)

        val prevChar = ic.getTextBeforeCursor(1, 0)?.toString()
        if (!prevChar.isNullOrEmpty() && map.containsKey(prevChar)) {
            val transformed = map[prevChar]!!
            ic.deleteSurroundingText(1, 0)
            ic.commitText(transformed, 1)
            pendingDeadKey = null
            return
        }

        flushPendingDeadKey()
        pendingDeadKey = diacritic
        ic.setComposingText(diacritic, 1)
    }

    private fun handleCharacterKey(rawKey: String) {
        val ic = currentInputConnection ?: return
        val charToType = if (isShifted || isCapsLock) rawKey.uppercase() else rawKey

        if (pendingDeadKey != null) {
            val map = getMapForDiacritic(pendingDeadKey!!)
            val combined = map[charToType]
            if (combined != null) {
                ic.commitText(combined, 1)
            } else {
                ic.commitText(pendingDeadKey + charToType, 1)
            }
            pendingDeadKey = null
        } else {
            ic.commitText(charToType, 1)
        }

        if (isShifted && !isCapsLock) {
            isShifted = false
            buildKeyboard()
        }
    }

    private fun flushPendingDeadKey() {
        if (pendingDeadKey != null) {
            currentInputConnection?.commitText(pendingDeadKey, 1)
            pendingDeadKey = null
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
        "SPACE" -> "Medzerník"
        "ENTER" -> "↵"
        else -> if ((isShifted || isCapsLock) && key.length == 1) key.uppercase() else key
    }
}
