package sk.tvoja.klavesnica

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputMethodManager
import android.view.textservice.SentenceSuggestionsInfo
import android.view.textservice.SpellCheckerSession
import android.view.textservice.SuggestionsInfo
import android.view.textservice.TextInfo
import android.view.textservice.TextServicesManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

class SlovakDeadKeyIme : InputMethodService(), SpellCheckerSession.SpellCheckerSessionListener {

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
        var lastTrackpadX: Float = startX,
        var lastTrackpadY: Float = startY,
        var spaceTrackpadActive: Boolean = false,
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
    private var selectedEmojiCategory = 1 // 0 = Nedávne, 1 = Smajlíky

    private var cachedLongPressMs = 185L
    private var cachedRadiusPx = 20f
    private var cachedAutoSpacePunctuation = true
    private var cachedSwipeDiacriticDir = "up" // "up", "down", "both", "off"
    private var cachedSpellSuggestions = true
    private var cachedAutoCorrectSpace = false
    private var cachedKeyPreviewPopup = true
    private var cachedShowDeadKeys = false
    private var cachedSplitOnUnfolded = true
    private var cachedSplitGapPx = 140
    private var swipeThresholdPx = 42f
    private var trackpadStepXPx = 20f
    private var trackpadStepYPx = 46f

    private var lastAutoSpaceAfterSentencePunct = false
    private var lastAutoSpaceAfterWordSuggestion = false
    private var spaceTrackpadHintActive = false
    private var lastCommittedKeyCode = ""
    private var lastCommittedKeyTime = 0L

    // Sledovanie opráv a návrhov slov (vstavaný offline SK slovník + systémový fallback)
    private lateinit var typoEngine: SlovakTypoEngine
    private var spellCheckerSession: SpellCheckerSession? = null
    private var currentWordForSuggestions: String = ""
    private var currentSuggestions = listOf<String>()
    private var lastAutoCorrectedOriginal: String? = null
    private var lastAutoCorrectedReplacement: String? = null
    private var suppressedAutoCorrectWord: String? = null

    private lateinit var rootLayout: LinearLayout
    private var keyGridContainer: LinearLayout? = null
    private var currentEditorInfo: EditorInfo? = null
    private var altPopup: PopupWindow? = null
    private var keyPreviewPopup: PopupWindow? = null
    private var keyPreviewText: TextView? = null
    private var statusTextView: TextView? = null
    private var suggestionsContainer: LinearLayout? = null
    private enum class PanelMode { LETTERS, SYMBOLS, EMOJI, GIF, CLIPBOARD }

    private data class GifItem(
        val id: String,
        val title: String,
        val previewUrl: String,
        val fullGifUrl: String
    )

    private var shiftButtonRef: Button? = null
    private val spaceButtonRefs = mutableListOf<Button>()

    private val gifExecutor = Executors.newFixedThreadPool(4)
    private val emojiExecutor = Executors.newSingleThreadExecutor()
    private var selectedGifCategory = 0
    private var gifSearchQuery = ""
    private var gifSearchInputActive = false
    private var cachedGifItems = listOf<GifItem>()
    private var lastLoadedGifKey = ""
    private var gifStatusLabel: TextView? = null
    private var gifGridContainer: LinearLayout? = null
    private var gifSearchBoxText: TextView? = null
    private val gifThumbCache = LruCache<String, Bitmap>(64)

    private val recentEmojis = mutableListOf<String>()
    @Volatile
    private var filteredEmojiCategories: List<Pair<String, List<String>>>? = null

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

    private val letterRowsCompact = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
        listOf("SHIFT", "y", "x", "c", "v", "b", "n", "m", "DEL"),
        listOf("123", ",", "SPACE", ".", "ENTER")
    )

    private val letterRowsCompactSplit = listOf(
        listOf("1", "2", "3", "4", "5", "SPLIT_GAP", "6", "7", "8", "9", "0"),
        listOf("q", "w", "e", "r", "t", "SPLIT_GAP", "z", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "SPLIT_GAP", "h", "j", "k", "l"),
        listOf("SHIFT", "y", "x", "c", "v", "SPLIT_GAP", "b", "n", "m", "DEL"),
        listOf("123", ",", "SPACE", ".", "ENTER")
    )

    private val letterRowsWithDeadKeys = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "´"),
        listOf("SHIFT", "y", "x", "c", "v", "b", "n", "m", "ˇ", "DEL"),
        listOf("123", ",", "SPACE", ".", "ENTER")
    )

    private val letterRowsWithDeadKeysSplit = listOf(
        listOf("1", "2", "3", "4", "5", "SPLIT_GAP", "6", "7", "8", "9", "0"),
        listOf("q", "w", "e", "r", "t", "SPLIT_GAP", "z", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "SPLIT_GAP", "h", "j", "k", "l", "´"),
        listOf("SHIFT", "y", "x", "c", "v", "SPLIT_GAP", "b", "n", "m", "ˇ", "DEL"),
        listOf("123", ",", "SPACE", ".", "ENTER")
    )

    private val symbolRows = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("@", "#", "€", "_", "&", "-", "+", "(", ")", "/"),
        listOf("^", "¨", "*", "\"", "'", ":", ";", "!", "?", "DEL"),
        listOf("ABC", ",", "SPACE", ".", "ENTER")
    )

    private val symbolRowsSplit = listOf(
        listOf("1", "2", "3", "4", "5", "SPLIT_GAP", "6", "7", "8", "9", "0"),
        listOf("@", "#", "€", "_", "&", "SPLIT_GAP", "-", "+", "(", ")", "/"),
        listOf("^", "¨", "*", "\"", "'", "SPLIT_GAP", ":", ";", "!", "?", "DEL"),
        listOf("ABC", ",", "SPACE", ".", "ENTER")
    )

    private val gifCategories = listOf(
        "🔥 Trend" to "",
        "😂 Smiech" to "laugh funny",
        "❤️ Láska" to "love heart",
        "👍 Súhlas" to "thumbs up yes ok",
        "🎉 Párty" to "party celebration",
        "😢 Smútok" to "sad cry",
        "😮 Wau" to "wow shocked",
        "🐱 Zvieratá" to "cute cat dog"
    )

    private val rawEmojiCategories = listOf(
        "😀" to listOf(
            "😀", "😃", "😄", "😁", "😆", "😅", "🤣", "😂",
            "🙂", "🙃", "🫠", "😉", "😊", "😇", "🥰", "😍",
            "🤩", "😘", "😗", "☺️", "😚", "😙", "🥲", "😋",
            "😛", "😜", "🤪", "😝", "🤑", "🤗", "🤭", "🫢",
            "🫣", "🤫", "🤔", "🫡", "🤐", "🤨", "😐", "😑",
            "😶", "🫥", "😶‍🌫️", "😏", "😒", "🙄", "😬", "😮‍💨",
            "🤥", "🫨", "🙂‍↔️", "🙂‍↕️", "😌", "😔", "😪", "🤤",
            "😴", "🫩", "😷", "🤒", "🤕", "🤢", "🤮", "🤧",
            "🥵", "🥶", "🥴", "😵", "😵‍💫", "🤯", "🤠", "🥳",
            "🥸", "😎", "🤓", "🧐", "😕", "🫤", "😟", "🙁",
            "☹️", "😮", "😯", "😲", "😳", "🥺", "🥹", "😦",
            "😧", "😨", "😰", "😥", "😢", "😭", "😱", "😖",
            "😣", "😞", "😓", "😩", "😫", "🥱", "😤", "😡",
            "😠", "🤬", "😈", "👿", "💀", "☠️", "💩", "🤡",
            "👹", "👺", "👻", "👽", "👾", "🤖", "😺", "😸",
            "😹", "😻", "😼", "😽", "🙀", "😿", "😾", "🙈",
            "🙉", "🙊"
        ),
        "👋" to listOf(
            "👋", "🤚", "🖐️", "✋", "🖖", "🫱", "🫲", "🫳",
            "🫴", "🫷", "🫸", "👌", "🤌", "🤏", "✌️", "🤞",
            "🫰", "🤟", "🤘", "🤙", "👈", "👉", "👆", "🖕",
            "👇", "☝️", "🫵", "👍", "👎", "✊", "👊", "🤛",
            "🤜", "👏", "🙌", "🫶", "👐", "🤲", "🤝", "🙏",
            "✍️", "💅", "🤳", "💪", "🦾", "🦿", "🦵", "🦶",
            "👂", "🦻", "👃", "🧠", "🫀", "🫁", "🦷", "🦴",
            "👀", "👁️", "👅", "👄", "🫦", "👶", "🧒", "👦",
            "👧", "🧑", "👱", "👨", "🧔", "🧔‍♂️", "🧔‍♀️", "👨‍🦰",
            "👨‍🦱", "👨‍🦳", "👨‍🦲", "👩", "👩‍🦰", "👩‍🦱", "👩‍🦳", "👩‍🦲",
            "🧓", "👴", "👵", "🙍", "🙍‍♂️", "🙍‍♀️", "🙎", "🙎‍♂️",
            "🙎‍♀️", "🙅", "🙅‍♂️", "🙅‍♀️", "🙆", "🙆‍♂️", "🙆‍♀️", "💁",
            "💁‍♂️", "💁‍♀️", "🙋", "🙋‍♂️", "🙋‍♀️", "🧏", "🧏‍♂️", "🧏‍♀️",
            "🙇", "🙇‍♂️", "🙇‍♀️", "🤦", "🤦‍♂️", "🤦‍♀️", "🤷", "🤷‍♂️",
            "🤷‍♀️", "👮", "👮‍♂️", "👮‍♀️", "🕵️", "🕵️‍♂️", "🕵️‍♀️", "💂",
            "💂‍♂️", "💂‍♀️", "🥷", "👷", "👷‍♂️", "👷‍♀️", "🫅", "🤴",
            "👸", "👳", "👳‍♂️", "👳‍♀️", "👲", "🧕", "🤵", "🤵‍♂️",
            "🤵‍♀️", "👰", "👰‍♂️", "👰‍♀️", "🤰", "🫃", "🫄", "🤱",
            "👩‍🍼", "👨‍🍼", "🧑‍🍼", "👼", "🎅", "🤶", "🧑‍🎄", "🦸",
            "🦸‍♂️", "🦸‍♀️", "🦹", "🦹‍♂️", "🦹‍♀️", "🧙", "🧙‍♂️", "🧙‍♀️",
            "🧚", "🧚‍♂️", "🧚‍♀️", "🧛", "🧛‍♂️", "🧛‍♀️", "🧜", "🧜‍♂️",
            "🧜‍♀️", "🧝", "🧝‍♂️", "🧝‍♀️", "🧞", "🧞‍♂️", "🧞‍♀️", "🧟",
            "🧟‍♂️", "🧟‍♀️", "🧌", "💆", "💆‍♂️", "💆‍♀️", "💇", "💇‍♂️",
            "💇‍♀️", "🚶", "🚶‍♂️", "🚶‍♀️", "🚶‍➡️", "🧍", "🧍‍♂️", "🧍‍♀️",
            "🧎", "🧎‍♂️", "🧎‍♀️", "🧑‍🦯", "👨‍🦯", "👩‍🦯", "🧑‍🦼", "👨‍🦼",
            "👩‍🦼", "🧑‍🦽", "👨‍🦽", "👩‍🦽", "🏃", "🏃‍♂️", "🏃‍♀️", "🏃‍➡️",
            "💃", "🕺", "🕴️", "👯", "👯‍♂️", "👯‍♀️", "🧖", "🧖‍♂️",
            "🧖‍♀️", "🧗", "🧗‍♂️", "🧗‍♀️", "🤺", "🏇", "⛷️", "🏂",
            "🏌️", "🏌️‍♂️", "🏌️‍♀️", "🏄", "🏄‍♂️", "🏄‍♀️", "🚣", "🚣‍♂️",
            "🚣‍♀️", "🏊", "🏊‍♂️", "🏊‍♀️", "⛹️", "⛹️‍♂️", "⛹️‍♀️", "🏋️",
            "🏋️‍♂️", "🏋️‍♀️", "🚴", "🚴‍♂️", "🚴‍♀️", "🚵", "🚵‍♂️", "🚵‍♀️",
            "🤸", "🤸‍♂️", "🤸‍♀️", "🤼", "🤼‍♂️", "🤼‍♀️", "🤽", "🤽‍♂️",
            "🤽‍♀️", "🤾", "🤾‍♂️", "🤾‍♀️", "🤹", "🤹‍♂️", "🤹‍♀️", "🧘",
            "🧘‍♂️", "🧘‍♀️", "🛀", "🛌", "🧑‍🤝‍🧑", "👭", "👫", "👬",
            "💏", "💑", "👨‍👩‍👦", "👨‍👩‍👧", "👨‍👩‍👧‍👦", "👨‍👩‍👦‍👦", "👨‍👩‍👧‍👧", "👪"
        ),
        "❤️" to listOf(
            "❤️", "🩷", "🧡", "💛", "💚", "💙", "🩵", "💜",
            "🤎", "🖤", "🩶", "🤍", "💔", "❤️‍🔥", "❤️‍🩹", "❣️",
            "💕", "💞", "💓", "💗", "💖", "💘", "💝", "💟",
            "☮️", "✝️", "☪️", "🕉️", "☸️", "🪯", "✡️", "🔯",
            "🕎", "☯️", "☦️", "🛐", "⛎", "♈", "♉", "♊",
            "♋", "♌", "♍", "♎", "♏", "♐", "♑", "♒",
            "♓", "💋", "💌", "💐", "🌹", "🥀", "🌺", "🌷",
            "🌸", "💮", "🪷", "🏵️", "🌻", "🌼", "💍", "💎",
            "💒", "💯", "💢", "💥", "💫", "💦", "💨", "🕳️",
            "💬", "👁️‍🗨️", "🗨️", "🗯️", "💭", "💤"
        ),
        "🐶" to listOf(
            "🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼",
            "🐻‍❄️", "🐨", "🐯", "🦁", "🐮", "🐷", "🐽", "🐸",
            "🐵", "🙈", "🙉", "🙊", "🐒", "🐔", "🐧", "🐦",
            "🐤", "🐣", "🐥", "🦆", "🦅", "🦉", "🦇", "🐺",
            "🐗", "🐴", "🦄", "🐝", "🪱", "🐛", "🦋", "🐌",
            "🐞", "🐜", "🪰", "🪲", "🪳", "🦟", "🦗", "🕷️",
            "🕸️", "🦂", "🐢", "🐍", "🦎", "🦖", "🦕", "🐙",
            "🦑", "🦐", "🦞", "🦀", "🐡", "🐠", "🐟", "🐬",
            "🐳", "🐋", "🦈", "🐊", "🐅", "🐆", "🦓", "🦍",
            "🦧", "🦣", "🐘", "🦛", "🦏", "🐪", "🐫", "🦒",
            "🦘", "🦬", "🐃", "🐂", "🐄", "🐎", "🐖", "🐏",
            "🐑", "🦙", "🐐", "🦌", "🐕", "🐩", "🦮", "🐕‍🦺",
            "🐈", "🐈‍⬛", "🪶", "🐓", "🦃", "🦤", "🦚", "🦜",
            "🦢", "🦩", "🕊️", "🐇", "🦝", "🦨", "🦡", "🦫",
            "🦦", "🦥", "🐁", "🐀", "🐿️", "🦔", "🐾", "🐉",
            "🐲", "🐦‍⬛", "🪿", "🐦‍🔥", "🌵", "🎄", "🌲", "🌳",
            "🌴", "🪵", "🌱", "🌿", "☘️", "🍀", "🎍", "🪴",
            "🎋", "🍃", "🍂", "🍁", "🪺", "🪹", "🍄", "🍄‍🟫",
            "🐚", "🪸", "🪼", "🪨", "🌾", "💐", "🌷", "🌹",
            "🥀", "🪷", "🌺", "🌸", "🌼", "🌻", "🌞", "🌝",
            "🌛", "🌜", "🌚", "🌕", "🌖", "🌗", "🌘", "🌑",
            "🌒", "🌓", "🌔", "🌙", "🌎", "🌍", "🌏", "🪐",
            "💫", "⭐", "🌟", "✨", "⚡", "☄️", "💥", "🔥",
            "🌪️", "🌈", "☀️", "🌤️", "⛅", "🌥️", "☁️", "🌦️",
            "🌧️", "⛈️", "🌩️", "🌨️", "❄️", "☃️", "⛄", "🌬️",
            "💨", "💧", "💦", "🫧", "☔", "☂️", "🌊"
        ),
        "🍕" to listOf(
            "🍏", "🍎", "🍐", "🍊", "🍋", "🍋‍🟩", "🍌", "🍉",
            "🍇", "🍓", "🫐", "🍈", "🍒", "🍑", "🥭", "🍍",
            "🥥", "🥝", "🍅", "🍆", "🥑", "🥦", "🥬", "🥒",
            "🌶️", "🫑", "🌽", "🥕", "🫒", "🧄", "🧅", "🥔",
            "🍠", "🫚", "🫛", "🫘", "🌰", "🥜", "🍞", "🥐",
            "🥖", "🫓", "🥨", "🥯", "🥞", "🧇", "🧀", "🍖",
            "🍗", "🥩", "🥓", "🍔", "🍟", "🍕", "🌭", "🥪",
            "🌮", "🌯", "🫔", "🥙", "🧆", "🥚", "🍳", "🥘",
            "🍲", "🫕", "🥣", "🥗", "🍿", "🧈", "🧂", "🥫",
            "🍱", "🍘", "🍙", "🍚", "🍛", "🍜", "🍝", "🍠",
            "🍢", "🍣", "🍤", "🍥", "🥮", "🍡", "🥟", "🥠",
            "🥡", "🦀", "🦞", "🦐", "🦑", "🦪", "🍦", "🍧",
            "🍨", "🍩", "🍪", "🎂", "🍰", "🧁", "🥧", "🍫",
            "🍬", "🍭", "🍮", "🍯", "🍼", "🥛", "☕", "🫖",
            "🍵", "🍶", "🍾", "🍷", "🍸", "🍹", "🍺", "🍻",
            "🥂", "🥃", "🫗", "🥤", "🧋", "🧃", "🧉", "🧊",
            "🥢", "🍽️", "🍴", "🥄", "🔪", "🫙", "🏺"
        ),
        "🚗" to listOf(
            "🚗", "🚕", "🚙", "🚌", "🚎", "🏎️", "🚓", "🚑",
            "🚒", "🚐", "🛻", "🚚", "🚛", "🚜", "🦯", "🦽",
            "🦼", "🛴", "🚲", "🛵", "🏍️", "🛺", "🚨", "🚔",
            "🚍", "🚘", "🚖", "🛞", "🚡", "🚠", "🚟", "🚃",
            "🚋", "🚞", "🚝", "🚄", "🚅", "🚈", "🚂", "🚆",
            "🚇", "🚊", "🚉", "✈️", "🛫", "🛬", "🛩️", "💺",
            "🛰️", "🚀", "🛸", "🚁", "🛶", "⛵", "🚤", "🛥️",
            "🛳️", "⛴️", "🚢", "⚓", "🛟", "🪝", "⛽", "🚧",
            "🚦", "🚥", "🚏", "🗺️", "🗿", "🗽", "🗼", "🏰",
            "🏯", "🏟️", "🎡", "🎢", "🎠", "⛲", "⛱️", "🏖️",
            "🏝️", "🏜️", "🌋", "⛰️", "🏔️", "🗻", "🏕️", "⛺",
            "🛖", "🏠", "🏡", "🏘️", "🏚️", "🏗️", "🏭", "🏢",
            "🏬", "🏣", "🏤", "🏥", "🏦", "🏨", "🏪", "🏫",
            "🏩", "💒", "🏛️", "⛪", "🕌", "🕍", "🛕", "🕋",
            "⛩️", "🛤️", "🛣️", "🗾", "🎑", "🏞️", "🌅", "🌄",
            "🌠", "🎇", "🎆", "🌇", "🌆", "🏙️", "🌃", "🌌",
            "🌉", "🌁"
        ),
        "⚽" to listOf(
            "⚽", "🏀", "🏈", "⚾", "🥎", "🎾", "🏐", "🏉",
            "🥏", "🎱", "🪀", "🏓", "🏸", "🏒", "🏑", "🥍",
            "🏏", "🪃", "🥅", "⛳", "🪁", "🏹", "🎣", "🤿",
            "🥊", "🥋", "🎽", "🛹", "🛼", "🛷", "⛸️", "🥌",
            "🎿", "⛷️", "🏂", "🪂", "🏋️", "🤼", "🤸", "⛹️",
            "🤺", "🤾", "🏌️", "🏇", "🧘", "🏄", "🏊", "🤽",
            "🚣", "🧗", "🚵", "🚴", "🏆", "🥇", "🥈", "🥉",
            "🏅", "🎖️", "🏵️", "🎗️", "🎫", "🎟️", "🎪", "🤹",
            "🎭", "🩰", "🎨", "🎬", "🎤", "🎧", "🎼", "🎹",
            "🥁", "🪘", "🎷", "🎺", "🪗", "🎸", "🪕", "🎻",
            "🪇", "🪈", "🎲", "♟️", "🎯", "🎳", "🎮", "🎰",
            "🧩", "🎉", "🎊", "🎈", "🎂", "🎁", "🎀", "🎆",
            "🎇", "🧨", "🪩", "🪄", "🎏", "🎐", "🧧", "🎎"
        ),
        "📱" to listOf(
            "⌚", "📱", "📲", "💻", "⌨️", "🖥️", "🖨️", "🖱️",
            "🖲️", "🕹️", "🗜️", "💽", "💾", "💿", "📀", "📼",
            "📷", "📸", "📹", "🎥", "📽️", "🎞️", "📞", "☎️",
            "📟", "📠", "📺", "📻", "🎙️", "🎚️", "🎛️", "🧭",
            "⏱️", "⏲️", "⏰", "🕰️", "⌛", "⏳", "📡", "🔋",
            "🪫", "🔌", "💡", "🔦", "🕯️", "🪔", "🧯", "🛢️",
            "💸", "💵", "💴", "💶", "💷", "🪙", "💰", "💳",
            "🪪", "💎", "⚖️", "🪜", "🧰", "🪛", "🔧", "🔨",
            "⚒️", "🛠️", "⛏️", "🪚", "🔩", "⚙️", "🪤", "🧱",
            "⛓️", "⛓️‍💥", "🧲", "🔫", "💣", "🧨", "🪓", "🔪",
            "🗡️", "⚔️", "🛡️", "🚬", "⚰️", "🪦", "⚱️", "🏺",
            "🔮", "📿", "🧿", "🪬", "💈", "⚗️", "🔭", "🔬",
            "🕳️", "🩹", "🩺", "💊", "💉", "🩸", "🧬", "🦠",
            "🧫", "🧪", "🌡️", "🧹", "🪠", "🧺", "🧻", "🚽",
            "🚰", "🚿", "🛁", "🛀", "🧼", "🪥", "🪒", "🧽",
            "🪣", "🧴", "🛎️", "🔑", "🗝️", "🚪", "🪑", "🛋️",
            "🛏️", "🛌", "🧸", "🪆", "🖼️", "🪞", "🪟", "🛍️",
            "🛒", "🎁", "🎈", "🎏", "🎀", "🪄", "🪅", "🎊",
            "🎉", "🎎", "🏮", "🎐", "🧧", "✉️", "📩", "📨",
            "📧", "💌", "📥", "📤", "📦", "🏷️", "🪧", "📪",
            "📫", "📬", "📭", "📮", "📯", "📜", "📃", "📄",
            "📑", "🧾", "📊", "📈", "📉", "🗒️", "🗓️", "📆",
            "📅", "🗑️", "📇", "🗃️", "🗳️", "🗄️", "📋", "📁",
            "📂", "🗂️", "🗞️", "📰", "📓", "📔", "📒", "📕",
            "📗", "📘", "📙", "📚", "📖", "🔖", "🧷", "🔗",
            "📎", "🖇️", "📐", "📏", "🧮", "📌", "📍", "✂️",
            "🖊️", "🖋️", "✒️", "🖌️", "🖍️", "📝", "✏️", "🔍",
            "🔎", "🔏", "🔐", "🔒", "🔓"
        ),
        "✅" to listOf(
            "✅", "❌", "⭕", "🛑", "⛔", "📛", "🚫", "💯",
            "💢", "♨️", "🚷", "🚯", "🚳", "🚱", "🔞", "📵",
            "🚭", "❗", "❕", "❓", "❔", "‼️", "⁉️", "🔅",
            "🔆", "〽️", "⚠️", "🚸", "🔱", "⚜️", "🔰", "♻️",
            "🈯", "💹", "❇️", "✳️", "❎", "🌐", "💠", "Ⓜ️",
            "🌀", "💤", "🏧", "🚾", "♿", "🅿️", "🛗", "🈳",
            "🈂️", "🛂", "🛃", "🛄", "🛅", "🚹", "🚺", "🚼",
            "⚧️", "🚻", "🚮", "🎦", "📶", "🈁", "🔣", "ℹ️",
            "🔤", "🔡", "🔠", "🆖", "🆗", "🆙", "🆒", "🆕",
            "🆓", "0️⃣", "1️⃣", "2️⃣", "3️⃣", "4️⃣", "5️⃣", "6️⃣",
            "7️⃣", "8️⃣", "9️⃣", "🔟", "🔢", "#️⃣", "*️⃣", "⏏️",
            "▶️", "⏸️", "⏯️", "⏹️", "⏺️", "⏭️", "⏮️", "⏩",
            "⏪", "⏫", "⏬", "◀️", "🔼", "🔽", "➡️", "⬅️",
            "⬆️", "⬇️", "↗️", "↘️", "↙️", "↖️", "↕️", "↔️",
            "↪️", "↩️", "⤴️", "⤵️", "🔀", "🔁", "🔂", "🔄",
            "🔃", "🎵", "🎶", "➕", "➖", "➗", "✖️", "🟰",
            "♾️", "💲", "💱", "™️", "©️", "®️", "👁️‍🗨️", "🔚",
            "🔙", "🔛", "🔝", "🔜", "〰️", "➰", "➿", "✔️",
            "☑️", "🔘", "🔴", "🟠", "🟡", "🟢", "🔵", "🟣",
            "⚫", "⚪", "🟤", "🔺", "🔻", "🔸", "🔹", "🔶",
            "🔷", "🔳", "🔲", "▪️", "▫️", "◾", "◽", "◼️",
            "◻️", "🟥", "🟧", "🟨", "🟩", "🟦", "🟪", "⬛",
            "⬜", "🟫", "🔈", "🔇", "🔉", "🔊", "🔔", "🔕",
            "📣", "📢", "💬", "💭", "🗯️", "♠️", "♣️", "♥️",
            "♦️", "🃏", "🎴", "🀄", "🕐", "🕑", "🕒", "🕓",
            "🕔", "🕕", "🕖", "🕗", "🕘", "🕙", "🕚", "🕛",
            "🇸🇰", "🇨🇿", "🇪🇺", "🇺🇸", "🇬🇧", "🇩🇪", "🇦🇹", "🇵🇱",
            "🇭🇺", "🇺🇦", "🇮🇹", "🇪🇸", "🇫🇷", "🇭🇷", "🇬🇷", "🇨🇭",
            "🇸🇪", "🇳🇴", "🇨🇦", "🇦🇺", "🇯🇵", "🇰🇷", "🇧🇷", "🏁",
            "🚩", "🎌", "🏴", "🏳️", "🏳️‍🌈", "🏳️‍⚧️", "🏴‍☠️"
        )
    )

    override fun onCreate() {
        super.onCreate()
        typoEngine = SlovakTypoEngine(this)
        loadClipboardHistory()
        loadRecentEmojis()
        prepareSupportedEmojisAsync()
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager?.addPrimaryClipChangedListener(clipListener)
        initSpellChecker()
    }

    override fun onDestroy() {
        clipboardManager?.removePrimaryClipChangedListener(clipListener)
        spellCheckerSession?.close()
        spellCheckerSession = null
        clearAllPointers()
        altPopup?.dismiss()
        hideKeyPreview()
        super.onDestroy()
    }

    private fun prepareSupportedEmojisAsync() {
        emojiExecutor.execute {
            try {
                val paint = Paint()
                val filtered = rawEmojiCategories.map { (icon, items) ->
                    val supported = items.filter { glyph ->
                        try {
                            paint.hasGlyph(glyph)
                        } catch (_: Exception) {
                            true
                        }
                    }
                    icon to supported.ifEmpty { items }
                }
                filteredEmojiCategories = filtered
            } catch (_: Exception) {
                filteredEmojiCategories = rawEmojiCategories
            }
        }
    }

    private fun getActiveEmojiCategories(): List<Pair<String, List<String>>> {
        val base = filteredEmojiCategories ?: rawEmojiCategories
        val recents = if (recentEmojis.isNotEmpty()) {
            recentEmojis.toList()
        } else {
            listOf("😀", "😂", "🥰", "😍", "🤣", "😊", "🙏", "❤️", "👍", "🔥", "🎉", "😭", "😘", "👌", "😎", "🥳")
        }
        return listOf("🕒" to recents) + base
    }

    private fun addRecentEmoji(emoji: String) {
        recentEmojis.remove(emoji)
        recentEmojis.add(0, emoji)
        while (recentEmojis.size > 32) {
            recentEmojis.removeAt(recentEmojis.lastIndex)
        }
        val arr = JSONArray()
        recentEmojis.forEach { arr.put(it) }
        getPrefs().edit().putString("recent_emojis_json", arr.toString()).apply()
    }

    private fun loadRecentEmojis() {
        recentEmojis.clear()
        val raw = getPrefs().getString("recent_emojis_json", null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val item = arr.getString(i)
                if (item.isNotEmpty()) recentEmojis.add(item)
            }
        } catch (_: Exception) {
        }
    }

    private fun initSpellChecker() {
        try {
            val tsm = getSystemService(Context.TEXT_SERVICES_MANAGER_SERVICE) as? TextServicesManager
            spellCheckerSession?.close()
            spellCheckerSession = tsm?.newSpellCheckerSession(null, Locale("sk", "SK"), this, false)
        } catch (_: Exception) {
            spellCheckerSession = null
        }
    }

    override fun onCreateInputView(): View {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111111"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
                    val w = right - left
                    val h = bottom - top
                    if (w > 0 && h > 0) {
                        v.systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
                    }
                }
            }
        }
        buildKeyboard()
        return rootLayout
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentEditorInfo = info
        pendingDeadKey = null
        lastAutoSpaceAfterSentencePunct = false
        lastAutoSpaceAfterWordSuggestion = false
        spaceTrackpadHintActive = false
        gifSearchInputActive = false
        lastAutoCorrectedOriginal = null
        lastAutoCorrectedReplacement = null
        suppressedAutoCorrectWord = null
        clearSuggestions()
        clearAllPointers()
        altPopup?.dismiss()
        hideKeyPreview()

        updateAutoCapAtCursor(currentInputConnection, refreshUi = false)
        buildKeyboard()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::rootLayout.isInitialized) {
            buildKeyboard()
        }
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (currentMode == PanelMode.LETTERS && !isCapsLock && activePointers.isEmpty()) {
            updateAutoCapAtCursor(currentInputConnection, refreshUi = true)
        }
    }

    private fun shouldAutoCapAtCursor(ic: InputConnection?): Boolean {
        val info = currentEditorInfo ?: return false
        val inputType = info.inputType
        if (inputType == InputType.TYPE_NULL) return false

        val capChars = (inputType and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS) != 0
        val capWords = (inputType and InputType.TYPE_TEXT_FLAG_CAP_WORDS) != 0
        val capSentences = (inputType and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) != 0

        if (!capChars && !capWords && !capSentences) return false
        if (capChars) return true

        val before = ic?.getTextBeforeCursor(16, 0)?.toString() ?: return capSentences
        if (before.isEmpty()) return true
        if (capWords && before.last().isWhitespace()) return true
        if (before.endsWith("\n")) return true

        // Začiatok novej vety po . ? ! (aj s jednou alebo viacerými medzerami)
        if (before.last() == ' ') {
            val trimmed = before.trimEnd(' ')
            if (trimmed.isEmpty()) return true
            val lastPunct = trimmed.last()
            if (lastPunct == '.' || lastPunct == '?' || lastPunct == '!') {
                return true
            }
        }
        return false
    }

    private fun updateAutoCapAtCursor(ic: InputConnection?, refreshUi: Boolean) {
        if (isCapsLock) return
        val wantShift = shouldAutoCapAtCursor(ic)
        if (wantShift && !isShifted) {
            isShifted = true
            if (refreshUi) updateShiftVisuals()
        }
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
        hideKeyPreview()
    }

    private fun buildKeyboard() {
        clearAllPointers()
        rootLayout.removeAllViews()
        charButtons.clear()
        activeKeyEntries.clear()
        shiftButtonRef = null
        spaceButtonRefs.clear()
        keyGridContainer = null
        gifGridContainer = null
        gifStatusLabel = null
        gifSearchBoxText = null

        val prefs = getPrefs()
        val density = resources.displayMetrics.density
        val keyHeightPx = (prefs.getInt("key_height_dp", 52) * density).toInt()
        val gapPx = (prefs.getInt("key_gap_dp", 5) * density).toInt()
        cachedRadiusPx = prefs.getInt("key_radius_dp", 10) * density
        cachedLongPressMs = prefs.getInt("long_press_ms", 185).toLong()
        cachedAutoSpacePunctuation = prefs.getBoolean("auto_space_punctuation", true)
        cachedSwipeDiacriticDir = prefs.getString(
            "swipe_diacritic_dir",
            if (prefs.getBoolean("swipe_up_diacritics", true)) "up" else "off"
        ) ?: "up"
        cachedSpellSuggestions = prefs.getBoolean("spell_suggestions", true)
        cachedAutoCorrectSpace = prefs.getBoolean("auto_correct_space", false)
        cachedKeyPreviewPopup = prefs.getBoolean("key_preview_popup", true)
        cachedShowDeadKeys = prefs.getBoolean("show_dead_keys", false)
        cachedSplitOnUnfolded = prefs.getBoolean("split_on_unfolded", true)
        cachedSplitGapPx = (prefs.getInt("split_gap_dp", 52) * density).toInt()

        // Symetrický a rýchly prah pre posun nahor aj nadol (20 dp)
        swipeThresholdPx = 20f * density
        // Jemný krok posunu kurzora po medzerníku (štýl Samsung klávesnice)
        trackpadStepXPx = 9.5f * density
        trackpadStepYPx = 24f * density

        val isUnfoldedWide = resources.configuration.screenWidthDp >= 580
        val useSplitLayout = cachedSplitOnUnfolded && isUnfoldedWide

        rootLayout.setPadding(gapPx, gapPx, gapPx, (gapPx * 1.5f).toInt())

        rootLayout.addView(buildTopToolbar(density, gapPx, cachedRadiusPx))

        when (currentMode) {
            PanelMode.LETTERS -> {
                val activeLetterRows = when {
                    useSplitLayout && cachedShowDeadKeys -> letterRowsWithDeadKeysSplit
                    useSplitLayout && !cachedShowDeadKeys -> letterRowsCompactSplit
                    !useSplitLayout && cachedShowDeadKeys -> letterRowsWithDeadKeys
                    else -> letterRowsCompact
                }
                buildMultiTouchKeyGrid(activeLetterRows, keyHeightPx, gapPx, cachedRadiusPx, useSplitLayout)
            }
            PanelMode.SYMBOLS -> {
                val activeSymbolRows = if (useSplitLayout) symbolRowsSplit else symbolRows
                buildMultiTouchKeyGrid(activeSymbolRows, keyHeightPx, gapPx, cachedRadiusPx, useSplitLayout)
            }
            PanelMode.EMOJI -> buildEmojiPanel(keyHeightPx, gapPx, cachedRadiusPx)
            PanelMode.GIF -> buildGifPanel(keyHeightPx, gapPx, cachedRadiusPx)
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
        val status = statusTextView ?: return
        val suggBox = suggestionsContainer ?: return

        if (spaceTrackpadHintActive) {
            suggBox.visibility = View.GONE
            status.visibility = View.VISIBLE
            status.text = "◀  Posun kurzora  ▶"
            for (sb in spaceButtonRefs) {
                sb.text = "◀   Medzerník   ▶"
            }
        } else {
            for (sb in spaceButtonRefs) {
                sb.text = formatKeyLabel("SPACE")
            }
            if (pendingDeadKey != null) {
                suggBox.visibility = View.GONE
                status.visibility = View.VISIBLE
                status.text = "Čaká znak pre: $pendingDeadKey"
            } else if (cachedSpellSuggestions && currentSuggestions.isNotEmpty() && currentMode == PanelMode.LETTERS) {
                status.visibility = View.GONE
                suggBox.visibility = View.VISIBLE
                renderSuggestionChips()
            } else {
                suggBox.visibility = View.GONE
                status.visibility = View.VISIBLE
                status.text = ""
            }
        }
    }

    private fun renderSuggestionChips() {
        val suggBox = suggestionsContainer ?: return
        suggBox.removeAllViews()
        val density = resources.displayMetrics.density

        val rawTyped = currentWordForSuggestions
        val showOriginalOption = rawTyped.length >= 2 &&
            currentSuggestions.none { it.equals(rawTyped, ignoreCase = false) }

        data class ChipItem(
            val label: String,
            val commitWord: String,
            val isVerbatimOriginal: Boolean,
            val isPrimaryAutoCorrect: Boolean
        )

        val displayChips = mutableListOf<ChipItem>()
        if (showOriginalOption) {
            displayChips.add(
                ChipItem(
                    label = "\"$rawTyped\"",
                    commitWord = rawTyped,
                    isVerbatimOriginal = true,
                    isPrimaryAutoCorrect = false
                )
            )
            currentSuggestions.take(2).forEachIndexed { idx, w ->
                displayChips.add(
                    ChipItem(
                        label = w,
                        commitWord = w,
                        isVerbatimOriginal = false,
                        isPrimaryAutoCorrect = (idx == 0 && suppressedAutoCorrectWord != rawTyped)
                    )
                )
            }
        } else {
            currentSuggestions.take(3).forEachIndexed { idx, w ->
                displayChips.add(
                    ChipItem(
                        label = w,
                        commitWord = w,
                        isVerbatimOriginal = false,
                        isPrimaryAutoCorrect = (idx == 0 && suppressedAutoCorrectWord != rawTyped)
                    )
                )
            }
        }

        for (item in displayChips) {
            val bgHex = when {
                item.isVerbatimOriginal -> "#262626"
                item.isPrimaryAutoCorrect -> "#1E3A8A"
                else -> "#222222"
            }
            val chip = Button(this).apply {
                text = item.label
                isAllCaps = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = 13f
                typeface = if (item.isPrimaryAutoCorrect || item.isVerbatimOriginal) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (item.isVerbatimOriginal) Color.parseColor("#93C5FD") else Color.WHITE)
                setPadding((6 * density).toInt(), 0, (6 * density).toInt(), 0)
                background = createKeyDrawable(bgHex, "#3B6EFF", cachedRadiusPx)
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    1f
                ).apply {
                    setMargins((2 * density).toInt(), 0, (2 * density).toInt(), 0)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (item.isVerbatimOriginal) {
                        keepVerbatimOriginalWord(item.commitWord)
                    } else {
                        applySuggestionWord(item.commitWord)
                    }
                }
                if (!item.isVerbatimOriginal) {
                    setOnLongClickListener {
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        showDeleteWordConfirmationDialog(item.commitWord)
                        true
                    }
                }
            }
            suggBox.addView(chip)
        }
    }

    private fun showDeleteWordConfirmationDialog(wordToDelete: String) {
        val token = rootLayout.windowToken ?: return
        try {
            val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Zmazať slovo zo slovníka?")
                .setMessage("Naozaj chceš odstrániť slovo „$wordToDelete“ z návrhov a naučených slov?")
                .setPositiveButton("Zmazať") { d, _ ->
                    typoEngine.removeWord(wordToDelete)
                    currentSuggestions = currentSuggestions.filterNot { it.equals(wordToDelete, ignoreCase = true) }
                    updateStatusIndicator()
                    Toast.makeText(this, "Slovo „$wordToDelete“ bolo zmazané", Toast.LENGTH_SHORT).show()
                    d.dismiss()
                }
                .setNegativeButton("Zrušiť") { d, _ ->
                    d.dismiss()
                }
                .create()

            dialog.window?.let { win ->
                val lp = win.attributes
                lp.token = token
                lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
                win.attributes = lp
                win.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            }
            dialog.show()
        } catch (_: Exception) {
            typoEngine.removeWord(wordToDelete)
            currentSuggestions = currentSuggestions.filterNot { it.equals(wordToDelete, ignoreCase = true) }
            updateStatusIndicator()
            Toast.makeText(this, "Slovo „$wordToDelete“ bolo zmazané", Toast.LENGTH_SHORT).show()
        }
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
            setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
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
                gifSearchInputActive = false
                buildKeyboard()
            }
        }
        bar.addView(clipBtn)

        val centerWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins((4 * density).toInt(), 0, (4 * density).toInt(), 0)
            }
        }

        val statusText = TextView(this).apply {
            text = if (pendingDeadKey != null) "Čaká znak pre: $pendingDeadKey" else ""
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#60A5FA"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        statusTextView = statusText
        centerWrap.addView(statusText)

        val suggBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        suggestionsContainer = suggBox
        centerWrap.addView(suggBox)

        bar.addView(centerWrap)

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

        updateStatusIndicator()
        return bar
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildMultiTouchKeyGrid(
        rows: List<List<String>>,
        keyHeightPx: Int,
        gapPx: Int,
        radiusPx: Float,
        isSplit: Boolean = false
    ) {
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
            val actualHeight = if (isNumberRow) (keyHeightPx * 0.80f).toInt() else keyHeightPx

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
                if (keyCode == "SPLIT_GAP") {
                    val spacer = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(cachedSplitGapPx, actualHeight)
                    }
                    rowLayout.addView(spacer)
                    continue
                }

                val isDiacriticKey = keyCode in listOf("´", "ˇ", "^", "¨")

                // Na rozdelenej klávesnici je jeden dlhý spojený medzerník cez stred
                val weight = when (keyCode) {
                    "SPACE" -> if (isSplit) 5.4f else 3.8f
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
                        keyCode == "123" -> 15f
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
                if (keyCode == "SPACE") {
                    spaceButtonRefs.add(btn)
                }

                // Dlhé podržanie špeciálnych znakov ("123") otvorí Emoji panel
                val hasLongPress = keyCode in listOf("SHIFT", "DEL", "SPACE", "123") ||
                    longPressAlternatives.containsKey(keyCode.lowercase())

                activeKeyEntries.add(KeyEntry(keyCode, btn, hasLongPress))
                rowLayout.addView(btn)
            }
            gridContainer.addView(rowLayout)
        }

        rootLayout.addView(gridContainer)
    }

    private fun keyCenterDistSq(entry: KeyEntry, screenX: Float, screenY: Float): Float {
        val b = entry.button
        val bLoc = IntArray(2)
        b.getLocationOnScreen(bLoc)
        val left = bLoc[0].toFloat()
        val top = bLoc[1].toFloat()
        val right = left + b.width
        val bottom = top + b.height

        // Pre široké klávesy (SPACE, SHIFT, DEL, ENTER) meriame vzdialenosť k najbližšiemu bodu vnútri jadra tlačidla
        val clampedX = screenX.coerceIn(left + b.width * 0.12f, right - b.width * 0.12f)
        val cy = (top + bottom) / 2f + (b.height * 0.08f)
        val dx = screenX - clampedX
        val dy = screenY - cy
        return dx * dx + dy * dy
    }

    private fun findKeyAt(container: View, x: Float, y: Float): KeyEntry? {
        if (activeKeyEntries.isEmpty()) return null
        val cLoc = IntArray(2)
        container.getLocationOnScreen(cLoc)
        val screenX = cLoc[0] + x
        val screenY = cLoc[1] + y

        var bestEntry: KeyEntry? = null
        var bestDistSq = Float.MAX_VALUE

        for (entry in activeKeyEntries) {
            val distSq = keyCenterDistSq(entry, screenX, screenY)
            if (distSq < bestDistSq) {
                bestDistSq = distSq
                bestEntry = entry
            }
        }
        return bestEntry
    }

    private fun showKeyPreview(entry: KeyEntry, overrideText: String? = null) {
        if (!cachedKeyPreviewPopup) return
        val code = entry.code
        if (code in listOf("SPACE", "SHIFT", "DEL", "123", "ABC", "EMOJI", "ENTER")) {
            hideKeyPreview()
            return
        }

        val label = overrideText ?: formatKeyLabel(code)
        val density = resources.displayMetrics.density
        val popupWidth = (54 * density).toInt()
        val popupHeight = (58 * density).toInt()

        if (keyPreviewPopup == null) {
            val tv = TextView(this).apply {
                textSize = 26f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#2E5BFF"))
                    cornerRadius = 12 * density
                    setStroke((1.5f * density).toInt(), Color.parseColor("#93C5FD"))
                }
            }
            keyPreviewText = tv
            keyPreviewPopup = PopupWindow(tv, popupWidth, popupHeight, false).apply {
                isTouchable = false
                elevation = 16 * density
            }
        }

        keyPreviewText?.text = label
        val anchor = entry.button
        val xOffset = (anchor.width - popupWidth) / 2
        val yOffset = -(anchor.height + popupHeight + (6 * density).toInt())

        val popup = keyPreviewPopup ?: return
        if (popup.isShowing) {
            popup.update(anchor, xOffset, yOffset, popupWidth, popupHeight)
        } else {
            try {
                popup.showAsDropDown(anchor, xOffset, yOffset)
            } catch (_: Exception) {
            }
        }
    }

    private fun hideKeyPreview() {
        try {
            if (keyPreviewPopup?.isShowing == true) {
                keyPreviewPopup?.dismiss()
            }
        } catch (_: Exception) {
        }
    }

    private fun handleGridTouchEvent(container: View, event: MotionEvent) {
        val action = event.actionMasked
        val index = event.actionIndex
        val pointerId = event.getPointerId(index)
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()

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
                    val dx = curX - state.startX
                    val dy = curY - state.startY

                    // 0. Plynulý posun kurzora ťahaním po medzerníku (štýl Samsung klávesnice)
                    if (state.keyEntry.code == "SPACE") {
                        val activationSlop = maxOf(touchSlop, 8f * resources.displayMetrics.density)
                        if (!state.spaceTrackpadActive && abs(dx) > activationSlop) {
                            state.spaceTrackpadActive = true
                            state.longPressRunnable?.let { handler.removeCallbacks(it) }
                            state.lastTrackpadX = curX
                            state.lastTrackpadY = curY
                            spaceTrackpadHintActive = true
                            updateStatusIndicator()
                            performCursorMoveHaptic(state.keyEntry.button)
                        }
                        if (state.spaceTrackpadActive) {
                            val deltaX = curX - state.lastTrackpadX
                            val deltaY = curY - state.lastTrackpadY
                            if (abs(deltaX) >= trackpadStepXPx) {
                                val steps = (deltaX / trackpadStepXPx).toInt()
                                if (steps != 0) {
                                    moveCursorSmoothly(steps)
                                    performCursorMoveHaptic(state.keyEntry.button)
                                    state.lastTrackpadX += steps * trackpadStepXPx
                                }
                            }
                            if (abs(deltaY) >= trackpadStepYPx) {
                                val stepsY = (deltaY / trackpadStepYPx).toInt()
                                if (stepsY != 0) {
                                    val keyCodeMoveY = if (stepsY > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
                                    repeat(abs(stepsY)) {
                                        sendCursorDpadKey(keyCodeMoveY)
                                    }
                                    performCursorMoveHaptic(state.keyEntry.button)
                                    state.lastTrackpadY += stepsY * trackpadStepYPx
                                }
                            }
                        }
                        continue
                    }

                    // 1. Okamžitá a symetrická swipe diakritika (nahor / nadol / oba smery)
                    if (cachedSwipeDiacriticDir != "off" &&
                        !state.swipeTriggered &&
                        !state.committedOnDown &&
                        !state.longPressTriggered
                    ) {
                        val validDir = when (cachedSwipeDiacriticDir) {
                            "up" -> dy <= -swipeThresholdPx && abs(dy) > abs(dx) * 1.05f
                            "down" -> dy >= swipeThresholdPx && abs(dy) > abs(dx) * 1.05f
                            "both" -> abs(dy) >= swipeThresholdPx && abs(dy) > abs(dx) * 1.05f
                            else -> false
                        }
                        if (validDir) {
                            val mapped = swipeUpDiacriticMap[state.keyEntry.code.lowercase()]
                            if (mapped != null) {
                                state.swipeTriggered = true
                                state.longPressRunnable?.let { handler.removeCallbacks(it) }
                                state.keyEntry.button.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                val outChar = if (isShifted || isCapsLock) mapped.uppercase() else mapped
                                showKeyPreview(state.keyEntry, outChar)
                                commitTextWithSmartRules(outChar)
                                continue
                            }
                        }
                    }

                    // 2. Anti-drift ochrana pri zdvíhaní palca
                    if (!state.committedOnDown &&
                        !state.swipeTriggered &&
                        !state.longPressTriggered &&
                        abs(dy) < swipeThresholdPx * 0.85f
                    ) {
                        val hoveredEntry = findKeyAt(container, curX, curY)
                        if (hoveredEntry != null &&
                            hoveredEntry.code != state.keyEntry.code &&
                            hoveredEntry.code !in listOf("SPACE", "SHIFT", "DEL", "123", "ABC", "EMOJI", "ENTER")
                        ) {
                            val cLoc = IntArray(2)
                            container.getLocationOnScreen(cLoc)
                            val sx = cLoc[0] + curX
                            val sy = cLoc[1] + curY
                            val distOld = keyCenterDistSq(state.keyEntry, sx, sy)
                            val distNew = keyCenterDistSq(hoveredEntry, sx, sy)
                            if (distNew < distOld * 0.45f) {
                                state.keyEntry.button.isPressed = false
                                state.longPressRunnable?.let { handler.removeCallbacks(it) }
                                state.keyEntry = hoveredEntry
                                hoveredEntry.button.isPressed = true
                                showKeyPreview(hoveredEntry)
                                scheduleLongPressForState(state)
                            }
                        }
                    }

                    // 3. Výber z long-press popupu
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

    private fun performCursorMoveHaptic(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            view.performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
        } else {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun moveCursorSmoothly(steps: Int) {
        val ic = currentInputConnection ?: return
        lastAutoSpaceAfterWordSuggestion = false
        lastAutoSpaceAfterSentencePunct = false
        val extracted = try {
            ic.getExtractedText(ExtractedTextRequest(), 0)
        } catch (_: Exception) {
            null
        }
        if (extracted != null && extracted.text != null) {
            val currentPos = extracted.selectionEnd
            val targetPos = (currentPos + steps).coerceIn(0, extracted.text.length)
            if (targetPos != currentPos) {
                ic.setSelection(targetPos, targetPos)
            }
        } else {
            val keyCodeMove = if (steps > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
            repeat(abs(steps)) {
                sendCursorDpadKey(keyCodeMove)
            }
        }
    }

    private fun scheduleLongPressForState(state: PointerState) {
        val keyCode = state.keyEntry.code
        val btn = state.keyEntry.button
        if (!state.keyEntry.supportsLongPress) return

        val r = Runnable {
            if (state.swipeTriggered) return@Runnable
            if (keyCode == "123") {
                state.longPressTriggered = true
                hideKeyPreview()
                btn.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                currentMode = PanelMode.EMOJI
                lastAutoSpaceAfterSentencePunct = false
                clearSuggestions()
                flushPendingDeadKey()
                buildKeyboard()
                return@Runnable
            }
            val baseAlternatives = longPressAlternatives[keyCode.lowercase()]
            if (!baseAlternatives.isNullOrEmpty()) {
                state.longPressTriggered = true
                hideKeyPreview()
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

    private fun onKeyFingerDown(pointerId: Int, entry: KeyEntry, x: Float, y: Float) {
        val btn = entry.button
        val keyCode = entry.code
        btn.isPressed = true
        btn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        showKeyPreview(entry)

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
                    state.spaceTrackpadActive = true
                    state.lastTrackpadX = x
                    state.lastTrackpadY = y
                    spaceTrackpadHintActive = true
                    updateStatusIndicator()
                    btn.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }
                state.longPressRunnable = r
                handler.postDelayed(r, 240)
            }

            "123" -> {
                scheduleLongPressForState(state)
            }

            else -> {
                val canSwipe = cachedSwipeDiacriticDir != "off" && swipeUpDiacriticMap.containsKey(keyCode.lowercase())
                if (!entry.supportsLongPress && !canSwipe) {
                    state.committedOnDown = true
                    handleKeyPress(keyCode)
                } else {
                    scheduleLongPressForState(state)
                }
            }
        }

        activePointers[pointerId] = state
    }

    private fun finalizePointerEarlyOnRollover(state: PointerState) {
        state.longPressRunnable?.let { handler.removeCallbacks(it) }
        state.keyEntry.button.isPressed = false
        hideKeyPreview()

        if (state.keyEntry.code == "DEL") {
            isDeleting = false
            handler.removeCallbacks(deleteRunnable)
            return
        }

        if (state.spaceTrackpadActive) {
            spaceTrackpadHintActive = false
            updateStatusIndicator()
            return
        }

        if (state.committedOnDown || state.swipeTriggered || state.longPressTriggered) {
            return
        }

        when (state.keyEntry.code) {
            "SHIFT" -> toggleShiftTap()
            "SPACE" -> commitSpaceWithOptionalAutocorrect()
            else -> handleKeyPress(state.keyEntry.code)
        }
    }

    private fun onKeyFingerUp(state: PointerState) {
        state.longPressRunnable?.let { handler.removeCallbacks(it) }
        state.keyEntry.button.isPressed = false
        hideKeyPreview()

        if (state.keyEntry.code == "DEL") {
            isDeleting = false
            handler.removeCallbacks(deleteRunnable)
            return
        }

        if (state.spaceTrackpadActive) {
            spaceTrackpadHintActive = false
            updateStatusIndicator()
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
            "SPACE" -> commitSpaceWithOptionalAutocorrect()
            else -> handleKeyPress(state.keyEntry.code)
        }
    }

    private fun sendCursorDpadKey(keyCode: Int) {
        val ic = currentInputConnection ?: return
        lastAutoSpaceAfterWordSuggestion = false
        lastAutoSpaceAfterSentencePunct = false
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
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

    private fun commitSpaceWithOptionalAutocorrect() {
        if (gifSearchInputActive) {
            gifSearchQuery += " "
            updateGifSearchBox()
            return
        }
        val ic = currentInputConnection ?: return
        lastAutoSpaceAfterSentencePunct = false
        flushPendingDeadKey()

        val currentWord = getCurrentWordBeforeCursor(ic)
        val isSuppressed = (suppressedAutoCorrectWord != null && suppressedAutoCorrectWord == currentWord)
        val alreadyKnown = typoEngine.isKnownWord(currentWord)

        if (cachedAutoCorrectSpace &&
            !isSuppressed &&
            !alreadyKnown &&
            currentWord.length >= 2 &&
            currentSuggestions.isNotEmpty()
        ) {
            val topSuggestion = currentSuggestions.first()
            if (!topSuggestion.equals(currentWord, ignoreCase = false)) {
                val matchedCase = applySourceWordCasing(currentWord, topSuggestion)
                ic.deleteSurroundingText(currentWord.length, 0)
                ic.commitText("$matchedCase ", 1)
                lastAutoCorrectedOriginal = currentWord
                lastAutoCorrectedReplacement = matchedCase
                lastAutoSpaceAfterWordSuggestion = true
                suppressedAutoCorrectWord = null
                clearSuggestions()
                return
            }
        }

        if (currentWord.length >= 3) {
            typoEngine.learnWord(currentWord)
        }
        lastAutoCorrectedOriginal = null
        lastAutoCorrectedReplacement = null
        lastAutoSpaceAfterWordSuggestion = false
        suppressedAutoCorrectWord = null
        ic.commitText(" ", 1)
        clearSuggestions()
    }

    private fun keepVerbatimOriginalWord(word: String) {
        val ic = currentInputConnection ?: return
        val currentWord = getCurrentWordBeforeCursor(ic)
        if (currentWord.isNotEmpty()) {
            ic.commitText(" ", 1)
            lastAutoSpaceAfterWordSuggestion = true
            if (currentWord.length >= 2) {
                typoEngine.learnWord(currentWord)
            }
            if (isShifted && !isCapsLock) {
                isShifted = false
                updateShiftVisuals()
            }
        }
        lastAutoCorrectedOriginal = null
        lastAutoCorrectedReplacement = null
        suppressedAutoCorrectWord = null
        clearSuggestions()
    }

    private fun applySourceWordCasing(source: String, target: String): String {
        if (source.isEmpty() || target.isEmpty()) return target
        return when {
            source.all { it.isUpperCase() } -> target.uppercase()
            source[0].isUpperCase() -> target.replaceFirstChar { it.uppercase() }
            else -> target
        }
    }

    private fun getCurrentWordBeforeCursor(ic: InputConnection): String {
        val before = ic.getTextBeforeCursor(32, 0)?.toString() ?: return ""
        var idx = before.length - 1
        while (idx >= 0 && before[idx].isLetter()) {
            idx--
        }
        return before.substring(idx + 1)
    }

    private fun requestSpellCheckForCurrentWord() {
        if (!cachedSpellSuggestions || currentMode != PanelMode.LETTERS) {
            clearSuggestions()
            return
        }
        val ic = currentInputConnection ?: return
        val word = getCurrentWordBeforeCursor(ic)
        if (word.length < 2) {
            clearSuggestions()
            return
        }
        currentWordForSuggestions = word

        // 1. Okamžitý offline slovenský slovník s QWERTZ blízkosťou klávesov
        val localSuggestions = typoEngine.getSuggestions(word, 3)
        if (localSuggestions.isNotEmpty()) {
            currentSuggestions = localSuggestions.map { applySourceWordCasing(word, it) }
            updateStatusIndicator()
            return
        }

        // 2. Záložný systémový SpellChecker ak slovo nie je v lokálnom slovníku
        val session = spellCheckerSession
        if (session != null) {
            try {
                session.getSentenceSuggestions(arrayOf(TextInfo(word)), 4)
            } catch (_: Exception) {
                clearSuggestions()
            }
        } else {
            clearSuggestions()
        }
    }

    private fun clearSuggestions() {
        currentWordForSuggestions = ""
        if (currentSuggestions.isNotEmpty()) {
            currentSuggestions = emptyList()
            handler.post { updateStatusIndicator() }
        }
    }

    private fun applySuggestionWord(replacement: String) {
        val ic = currentInputConnection ?: return
        val currentWord = getCurrentWordBeforeCursor(ic)
        if (currentWord.isNotEmpty()) {
            val cased = applySourceWordCasing(currentWord, replacement)
            ic.deleteSurroundingText(currentWord.length, 0)
            ic.commitText("$cased ", 1)
            lastAutoSpaceAfterWordSuggestion = true
            typoEngine.learnWord(cased)
            lastAutoCorrectedOriginal = currentWord
            lastAutoCorrectedReplacement = cased
            if (isShifted && !isCapsLock) {
                isShifted = false
                updateShiftVisuals()
            }
        }
        clearSuggestions()
    }

    override fun onGetSuggestions(results: Array<out SuggestionsInfo>?) {
        val first = results?.firstOrNull() ?: return
        val count = first.suggestionsCount
        if (count <= 0) {
            clearSuggestions()
            return
        }
        val list = mutableListOf<String>()
        for (i in 0 until count) {
            val s = first.getSuggestionAt(i)
            if (!s.isNullOrBlank()) list.add(s)
        }
        currentInputConnection?.let { currentWordForSuggestions = getCurrentWordBeforeCursor(it) }
        currentSuggestions = list
        handler.post { updateStatusIndicator() }
    }

    override fun onGetSentenceSuggestions(results: Array<out SentenceSuggestionsInfo>?) {
        val sentenceInfo = results?.firstOrNull() ?: return
        if (sentenceInfo.suggestionsCount <= 0) {
            clearSuggestions()
            return
        }
        val suggInfo = sentenceInfo.getSuggestionsInfoAt(0) ?: return
        val count = suggInfo.suggestionsCount
        if (count <= 0) {
            clearSuggestions()
            return
        }
        val list = mutableListOf<String>()
        for (i in 0 until count) {
            val s = suggInfo.getSuggestionAt(i)
            if (!s.isNullOrBlank()) list.add(s)
        }
        currentInputConnection?.let { currentWordForSuggestions = getCurrentWordBeforeCursor(it) }
        currentSuggestions = list
        handler.post { updateStatusIndicator() }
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
        if (gifSearchInputActive) {
            when (key) {
                "ENTER" -> {
                    gifSearchInputActive = false
                    loadGifsForCurrentState(forceReload = true)
                    buildKeyboard()
                }
                "SHIFT" -> toggleShiftTap()
                "123", "ABC", "EMOJI" -> {}
                "´", "ˇ", "^", "¨" -> {}
                else -> {
                    val ch = if (isShifted || isCapsLock) key.uppercase() else key
                    gifSearchQuery += ch
                    if (isShifted && !isCapsLock) {
                        isShifted = false
                        updateShiftVisuals()
                    }
                    updateGifSearchBox()
                }
            }
            return
        }

        val ic = currentInputConnection ?: return

        // Ochrana proti nechcenému dvojkliku toho istého písmena pri skĺznutí prsta (< 45 ms)
        val now = SystemClock.uptimeMillis()
        if (key.length == 1 && key[0].isLetter() && key == lastCommittedKeyCode && (now - lastCommittedKeyTime) < 45L) {
            return
        }
        lastCommittedKeyCode = key
        lastCommittedKeyTime = now

        when (key) {
            "123" -> {
                currentMode = PanelMode.SYMBOLS
                pendingDeadKey = null
                lastAutoSpaceAfterSentencePunct = false
                clearSuggestions()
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
                clearSuggestions()
                flushPendingDeadKey()
                buildKeyboard()
            }
            "ENTER" -> {
                lastAutoSpaceAfterSentencePunct = false
                lastAutoSpaceAfterWordSuggestion = false
                clearSuggestions()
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
            requestSpellCheckForCurrentWord()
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
        lastAutoCorrectedOriginal = null
        lastAutoCorrectedReplacement = null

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
            requestSpellCheckForCurrentWord()
        } else {
            val attachingPunctuation = setOf(".", ",", "?", "!", ";", ":", ")", "]", "…")
            if (textToCommit in attachingPunctuation) {
                clearSuggestions()
                val before = ic.getTextBeforeCursor(2, 0)?.toString() ?: ""
                val hasTrailingSpaceBeforeCursor = before.endsWith(" ") || before.endsWith(" ")
                val shouldStripPrevSentenceSpace = lastAutoSpaceAfterSentencePunct &&
                    (textToCommit == "." || textToCommit == "?" || textToCommit == "!") &&
                    before.length == 2 &&
                    (before[0] == '.' || before[0] == '?' || before[0] == '!') &&
                    before[1] == ' '

                // Odstráni automatickú medzeru vloženú po výbere slova zo slovníka pred interpunkciou
                val shouldStripSuggestionSpace = lastAutoSpaceAfterWordSuggestion &&
                    (hasTrailingSpaceBeforeCursor || before.isEmpty())

                if (shouldStripPrevSentenceSpace || shouldStripSuggestionSpace) {
                    ic.deleteSurroundingText(1, 0)
                }

                val isSentenceEnd = textToCommit in setOf(".", "?", "!")
                val addTrailingSpace = cachedAutoSpacePunctuation && textToCommit in setOf(".", ",", "?", "!", ";", ":")
                if (addTrailingSpace) {
                    ic.commitText("$textToCommit ", 1)
                    lastAutoSpaceAfterSentencePunct = isSentenceEnd
                } else {
                    ic.commitText(textToCommit, 1)
                    lastAutoSpaceAfterSentencePunct = false
                }
                lastAutoSpaceAfterWordSuggestion = false

                if (isSentenceEnd && !isCapsLock) {
                    isShifted = true
                    updateShiftVisuals()
                }
                return
            }

            lastAutoSpaceAfterSentencePunct = false
            lastAutoSpaceAfterWordSuggestion = false
            ic.commitText(textToCommit, 1)
            if (textToCommit.length == 1 && textToCommit[0].isLetter()) {
                requestSpellCheckForCurrentWord()
            } else {
                clearSuggestions()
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
        "123" -> "?123"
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
        if (gifSearchInputActive) {
            if (gifSearchQuery.isNotEmpty()) {
                gifSearchQuery = gifSearchQuery.dropLast(1)
                updateGifSearchBox()
            }
            return
        }

        val ic = currentInputConnection ?: return
        lastAutoSpaceAfterSentencePunct = false
        lastAutoSpaceAfterWordSuggestion = false

        // Ak sme práve automaticky opravili slovo medzerníkom, prvý Backspace vráti pôvodné slovo a zablokuje opätovnú auto-opravu
        val orig = lastAutoCorrectedOriginal
        val repl = lastAutoCorrectedReplacement
        if (orig != null && repl != null) {
            val expected = "$repl "
            val before = ic.getTextBeforeCursor(expected.length, 0)?.toString()
            if (before == expected) {
                ic.deleteSurroundingText(expected.length, 0)
                ic.commitText(orig, 1)
                lastAutoCorrectedOriginal = null
                lastAutoCorrectedReplacement = null
                suppressedAutoCorrectWord = orig
                requestSpellCheckForCurrentWord()
                return
            }
        }
        lastAutoCorrectedOriginal = null
        lastAutoCorrectedReplacement = null
        suppressedAutoCorrectWord = null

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
            if (currentMode == PanelMode.LETTERS) {
                updateAutoCapAtCursor(ic, refreshUi = true)
            }
            requestSpellCheckForCurrentWord()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachHoldToDelete(btn: Button) {
        btn.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    performDelete()
                    isDeleting = true
                    handler.postDelayed(deleteRunnable, 340)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    isDeleting = false
                    handler.removeCallbacks(deleteRunnable)
                }
            }
            true
        }
    }

    private fun buildEmojiPanel(keyHeightPx: Int, gapPx: Int, radiusPx: Float) {
        val density = resources.displayMetrics.density
        val totalHeight = (keyHeightPx * 4.6f).toInt()
        val categories = getActiveEmojiCategories()
        if (selectedEmojiCategory !in categories.indices) {
            selectedEmojiCategory = 1.coerceIn(0, categories.lastIndex)
        }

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
                (38 * density).toInt()
            ).apply {
                setMargins(0, 0, 0, gapPx)
            }
        }

        categories.forEachIndexed { index, (icon, _) ->
            val selected = index == selectedEmojiCategory
            val tabBtn = Button(this).apply {
                text = icon
                textSize = 16f
                setPadding(0, 0, 0, 0)
                background = createKeyDrawable(
                    if (selected) "#2E5BFF" else "#222222",
                    "#3B6EFF",
                    radiusPx
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(gapPx / 3, 0, gapPx / 3, 0)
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

        val emojis = categories[selectedEmojiCategory].second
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
                            lastAutoSpaceAfterWordSuggestion = false
                            flushPendingDeadKey()
                            currentInputConnection?.commitText(emoji, 1)
                            addRecentEmoji(emoji)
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
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.3f).apply {
                setMargins(gapPx / 2, 0, gapPx / 2, 0)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                currentMode = PanelMode.LETTERS
                buildKeyboard()
            }
        }

        val gifBtn = Button(this).apply {
            text = "GIF"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#93C5FD"))
            background = createKeyDrawable("#1E3A8A", "#2E5BFF", radiusPx)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.3f).apply {
                setMargins(gapPx / 2, 0, gapPx / 2, 0)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                currentMode = PanelMode.GIF
                gifSearchInputActive = false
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
        }
        attachHoldToDelete(delBtn)

        bottomBar.addView(backBtn)
        bottomBar.addView(gifBtn)
        bottomBar.addView(delBtn)
        panel.addView(bottomBar)

        rootLayout.addView(panel)
    }

    private fun updateGifSearchBox() {
        val tv = gifSearchBoxText ?: return
        tv.text = if (gifSearchQuery.isEmpty()) {
            "Zadaj hľadaný výraz pre GIF..."
        } else {
            gifSearchQuery
        }
        tv.setTextColor(if (gifSearchQuery.isEmpty()) Color.parseColor("#888888") else Color.WHITE)
    }

    private fun buildGifPanel(keyHeightPx: Int, gapPx: Int, radiusPx: Float) {
        val density = resources.displayMetrics.density
        val totalHeight = (keyHeightPx * 4.6f).toInt()

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                totalHeight
            )
        }

        // Horný vyhľadávací a kategóriový riadok pre GIFy
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (38 * density).toInt()
            ).apply {
                setMargins(gapPx / 2, 0, gapPx / 2, gapPx)
            }
        }

        val searchBox = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E1E1E"))
                cornerRadius = radiusPx
                setStroke(
                    (1.5f * density).toInt(),
                    Color.parseColor(if (gifSearchInputActive) "#2E5BFF" else "#3A3A3A")
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(0, 0, gapPx / 2, 0)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                gifSearchInputActive = !gifSearchInputActive
                buildKeyboard()
            }
        }
        gifSearchBoxText = searchBox
        updateGifSearchBox()
        searchRow.addView(searchBox)

        if (gifSearchQuery.isNotEmpty()) {
            val clearSearchBtn = Button(this).apply {
                text = "✕"
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(0, 0, 0, 0)
                background = createKeyDrawable("#2A2A2A", "#444444", radiusPx)
                layoutParams = LinearLayout.LayoutParams(
                    (38 * density).toInt(),
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply {
                    setMargins(0, 0, gapPx / 2, 0)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    gifSearchQuery = ""
                    gifSearchInputActive = false
                    lastLoadedGifKey = ""
                    buildKeyboard()
                }
            }
            searchRow.addView(clearSearchBtn)
        }

        val searchActionBtn = Button(this).apply {
            text = "🔍"
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 0)
            background = createKeyDrawable("#2E5BFF", "#5B7FFF", radiusPx)
            layoutParams = LinearLayout.LayoutParams(
                (44 * density).toInt(),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                if (gifSearchQuery.isNotBlank()) {
                    gifSearchInputActive = false
                    loadGifsForCurrentState(forceReload = true)
                    buildKeyboard()
                } else {
                    gifSearchInputActive = !gifSearchInputActive
                    buildKeyboard()
                }
            }
        }
        searchRow.addView(searchActionBtn)
        panel.addView(searchRow)

        if (gifSearchInputActive) {
            // Kompaktná klávesnica na zadanie vyhľadávania GIFu
            val miniRows = listOf(
                listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p"),
                listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
                listOf("SHIFT", "y", "x", "c", "v", "b", "n", "m", "DEL"),
                listOf("SPACE", "ENTER")
            )
            val miniHeight = ((totalHeight - (92 * density).toInt()) / 4).coerceAtLeast((34 * density).toInt())
            rootLayout.addView(panel)
            buildMultiTouchKeyGrid(miniRows, miniHeight, gapPx, radiusPx, isSplit = false)
            return
        }

        // Horizontálne rýchle kategórie GIFov
        val catScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (34 * density).toInt()
            ).apply {
                setMargins(0, 0, 0, gapPx)
            }
        }
        val catRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        gifCategories.forEachIndexed { idx, (label, _) ->
            val selected = gifSearchQuery.isBlank() && idx == selectedGifCategory
            val chip = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
                background = createKeyDrawable(
                    if (selected) "#2E5BFF" else "#222222",
                    "#3B6EFF",
                    radiusPx
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply {
                    setMargins(gapPx / 2, 0, gapPx / 2, 0)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    gifSearchQuery = ""
                    selectedGifCategory = idx
                    lastLoadedGifKey = ""
                    loadGifsForCurrentState(forceReload = true)
                    buildKeyboard()
                }
            }
            catRow.addView(chip)
        }
        catScroll.addView(catRow)
        panel.addView(catScroll)

        // Mriežka náhľadov GIFov
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val gridWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gapPx / 2, 0, gapPx / 2, 0)
        }
        gifGridContainer = gridWrap

        val statusLbl = TextView(this).apply {
            text = "Načítavam GIFy..."
            textSize = 13f
            setTextColor(Color.parseColor("#93C5FD"))
            gravity = Gravity.CENTER
            setPadding(0, (16 * density).toInt(), 0, (16 * density).toInt())
        }
        gifStatusLabel = statusLbl
        gridWrap.addView(statusLbl)

        scroll.addView(gridWrap)
        panel.addView(scroll)

        // Spodná lišta: ABC | 😀 Emoji | ⌫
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
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.3f).apply {
                setMargins(gapPx / 2, 0, gapPx / 2, 0)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                currentMode = PanelMode.LETTERS
                buildKeyboard()
            }
        }

        val emojiBackBtn = Button(this).apply {
            text = "😀 Emoji"
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = createKeyDrawable("#2A2A2A", "#444444", radiusPx)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.3f).apply {
                setMargins(gapPx / 2, 0, gapPx / 2, 0)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                currentMode = PanelMode.EMOJI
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
        }
        attachHoldToDelete(delBtn)

        bottomBar.addView(backBtn)
        bottomBar.addView(emojiBackBtn)
        bottomBar.addView(delBtn)
        panel.addView(bottomBar)

        rootLayout.addView(panel)
        loadGifsForCurrentState(forceReload = false)
    }

    @Volatile
    private var lastGifLoadError: String = ""

    private fun showGifStatus(message: String) {
        val lbl = gifStatusLabel ?: return
        val grid = gifGridContainer
        if (grid != null && lbl.parent == null) {
            grid.removeAllViews()
            grid.addView(lbl)
        }
        lbl.visibility = View.VISIBLE
        lbl.text = message
    }

    private fun loadGifsForCurrentState(forceReload: Boolean) {
        val query = if (gifSearchQuery.isNotBlank()) {
            gifSearchQuery.trim()
        } else {
            gifCategories.getOrNull(selectedGifCategory)?.second ?: ""
        }
        val cacheKey = "q:$query"
        if (!forceReload && cacheKey == lastLoadedGifKey && cachedGifItems.isNotEmpty()) {
            renderGifGrid(cachedGifItems)
            return
        }

        showGifStatus("Načítavam GIFy...")

        gifExecutor.execute {
            lastGifLoadError = ""
            val fetched = fetchGifsFromTenor(query)
            handler.post {
                if (currentMode != PanelMode.GIF) return@post
                if (fetched.isNotEmpty()) {
                    lastLoadedGifKey = cacheKey
                    cachedGifItems = fetched
                    renderGifGrid(fetched)
                } else {
                    val reason = lastGifLoadError.ifBlank { "žiadne výsledky alebo blokovaná sieť" }
                    showGifStatus("Nepodarilo sa načítať GIFy ($reason)")
                }
            }
        }
    }

    private fun fetchGifsFromTenor(query: String): List<GifItem> {
        val prefs = getSharedPreferences("keyboard_prefs", Context.MODE_PRIVATE)
        val tenorKey = prefs.getString("tenor_api_key", "")?.trim().orEmpty()
        if (tenorKey.isNotEmpty()) {
            val v2 = fetchGifsFromTenorV2(query, tenorKey)
            if (v2.isNotEmpty()) return v2
        }
        return fetchGifsFromWikimedia(query)
    }

    private fun fetchGifsFromTenorV2(query: String, apiKey: String): List<GifItem> {
        val results = mutableListOf<GifItem>()
        try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val keyEnc = URLEncoder.encode(apiKey, "UTF-8")
            val endpoint = if (query.isBlank()) {
                "https://tenor.googleapis.com/v2/featured?key=$keyEnc&limit=24&media_filter=tinygif,gif"
            } else {
                "https://tenor.googleapis.com/v2/search?q=$encoded&key=$keyEnc&limit=24&media_filter=tinygif,gif"
            }
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 7000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MojaSKKlavesnica/3.9 (Android)")
            }
            val code = conn.responseCode
            if (code == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                val arr = root.optJSONArray("results") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "gif_$i")
                    val title = obj.optString("content_description", "GIF")
                    val formats = obj.optJSONObject("media_formats") ?: continue
                    val tinyGif = formats.optJSONObject("tinygif")
                    val gifObj = formats.optJSONObject("gif")

                    val previewUrl = tinyGif?.optString("url")?.takeIf { it.isNotBlank() }
                        ?: gifObj?.optString("url")?.takeIf { it.isNotBlank() }
                        ?: continue
                    val fullUrl = tinyGif?.optString("url")?.takeIf { it.isNotBlank() }
                        ?: gifObj?.optString("url")?.takeIf { it.isNotBlank() }
                        ?: previewUrl

                    results.add(GifItem(id = id, title = title, previewUrl = previewUrl, fullGifUrl = fullUrl))
                }
            } else {
                lastGifLoadError = "Tenor HTTP $code"
            }
            conn.disconnect()
        } catch (e: Exception) {
            lastGifLoadError = "Tenor: ${e.javaClass.simpleName}"
        }
        return results
    }

    private fun fetchGifsFromWikimedia(query: String): List<GifItem> {
        val results = mutableListOf<GifItem>()
        val searchQueries = if (query.isBlank()) {
            listOf("filemime:image/gif animation", "animated reaction gif")
        } else {
            listOf("filemime:image/gif $query", "$query gif")
        }

        for (rawSearch in searchQueries) {
            if (results.size >= 16) break
            try {
                val gsr = URLEncoder.encode(rawSearch, "UTF-8")
                val endpoint = "https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrnamespace=6&gsrsearch=$gsr&gsrlimit=30&prop=imageinfo&iiprop=url|mime|size&iiurlwidth=320&format=json"
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "MojaSKKlavesnica/3.9 (https://github.com/tomas/MyKeyboard; Android)")
                    setRequestProperty("Accept", "application/json")
                }
                val code = conn.responseCode
                if (code == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val root = JSONObject(body)
                    val pages = root.optJSONObject("query")?.optJSONObject("pages")
                    if (pages != null) {
                        val keys = pages.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val page = pages.optJSONObject(key) ?: continue
                            val title = page.optString("title", "GIF")
                                .removePrefix("File:")
                                .substringBeforeLast('.')
                            val iiArr = page.optJSONArray("imageinfo") ?: continue
                            val info = iiArr.optJSONObject(0) ?: continue
                            val mime = info.optString("mime", "")
                            val fullUrl = info.optString("url", "").trim()
                            val byteSize = info.optLong("size", 0L)
                            if (fullUrl.isBlank()) continue
                            if (!mime.contains("gif", ignoreCase = true) && !fullUrl.endsWith(".gif", ignoreCase = true)) continue
                            // Preskoč extrémne veľké súbory nad 8 MB kvôli rýchlemu vloženiu do chatu
                            if (byteSize > 8_000_000L) continue
                            val thumbUrl = info.optString("thumburl", "").trim().ifBlank { fullUrl }
                            val itemId = "wm_$key"
                            if (results.none { it.id == itemId }) {
                                results.add(
                                    GifItem(
                                        id = itemId,
                                        title = title.ifBlank { "GIF" },
                                        previewUrl = thumbUrl,
                                        fullGifUrl = fullUrl
                                    )
                                )
                            }
                        }
                    }
                } else {
                    lastGifLoadError = "Wikimedia HTTP $code"
                }
                conn.disconnect()
            } catch (e: Exception) {
                lastGifLoadError = "Wikimedia: ${e.javaClass.simpleName}"
            }
        }
        return results
    }

    private fun fetchGifsFromPublicFeed(query: String): List<GifItem> {
        val results = mutableListOf<GifItem>()
        try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val endpoints = if (query.isBlank()) {
                listOf(
                    "https://old.reddit.com/r/reactiongifs/hot.json?limit=40&raw_json=1",
                    "https://www.reddit.com/r/gifs/hot.json?limit=40&raw_json=1"
                )
            } else {
                listOf(
                    "https://old.reddit.com/r/reactiongifs/search.json?q=$encoded&restrict_sr=1&sort=relevance&limit=40&raw_json=1",
                    "https://www.reddit.com/r/gifs/search.json?q=$encoded&restrict_sr=1&sort=relevance&limit=40&raw_json=1"
                )
            }

            for (endpoint in endpoints) {
                if (results.size >= 20) break
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 7000
                    readTimeout = 7000
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                    setRequestProperty("Accept", "application/json")
                }
                val code = conn.responseCode
                if (code == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val root = JSONObject(body)
                    val children = root.optJSONObject("data")?.optJSONArray("children") ?: JSONArray()
                    for (i in 0 until children.length()) {
                        val data = children.optJSONObject(i)?.optJSONObject("data") ?: continue
                        if (data.optBoolean("over_18", false)) continue
                        val id = data.optString("id", "rgif_$i")
                        val title = data.optString("title", "GIF")
                        var rawUrl = data.optString("url", "").trim()
                        if (rawUrl.endsWith(".gifv", ignoreCase = true)) {
                            rawUrl = rawUrl.dropLast(1)
                        }
                        if (!rawUrl.contains(".gif", ignoreCase = true)) continue
                        if (rawUrl.startsWith("http://")) {
                            rawUrl = "https://" + rawUrl.removePrefix("http://")
                        }

                        var thumbUrl = ""
                        val images = data.optJSONObject("preview")?.optJSONArray("images")
                        val firstImg = images?.optJSONObject(0)
                        val resolutions = firstImg?.optJSONArray("resolutions")
                        if (resolutions != null && resolutions.length() > 0) {
                            val idx = minOf(2, resolutions.length() - 1)
                            thumbUrl = resolutions.optJSONObject(idx)?.optString("url", "").orEmpty()
                        }
                        if (thumbUrl.isBlank()) {
                            thumbUrl = firstImg?.optJSONObject("source")?.optString("url", "").orEmpty()
                        }
                        if (thumbUrl.isBlank()) {
                            val t = data.optString("thumbnail", "")
                            if (t.startsWith("http")) thumbUrl = t
                        }
                        val finalPreview = thumbUrl.ifBlank { rawUrl }
                        if (results.none { it.id == id }) {
                            results.add(GifItem(id = id, title = title, previewUrl = finalPreview, fullGifUrl = rawUrl))
                        }
                    }
                } else if (lastGifLoadError.isBlank()) {
                    lastGifLoadError = "HTTP $code"
                }
                conn.disconnect()
            }
        } catch (e: Exception) {
            if (lastGifLoadError.isBlank()) {
                lastGifLoadError = e.javaClass.simpleName
            }
        }
        return results
    }

    private fun renderGifGrid(items: List<GifItem>) {
        val grid = gifGridContainer ?: return
        val density = resources.displayMetrics.density
        grid.removeAllViews()

        for (pair in items.chunked(2)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (92 * density).toInt()
                ).apply {
                    setMargins(0, 0, 0, (6 * density).toInt())
                }
            }

            for (i in 0 until 2) {
                val item = pair.getOrNull(i)
                if (item == null) {
                    val spacer = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    }
                    row.addView(spacer)
                    continue
                }

                val card = FrameLayout(this).apply {
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#1E1E1E"))
                        cornerRadius = cachedRadiusPx
                        setStroke((1 * density).toInt(), Color.parseColor("#333333"))
                    }
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        setMargins((3 * density).toInt(), 0, (3 * density).toInt(), 0)
                    }
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        downloadAndCommitGif(item)
                    }
                }

                val imgView = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                card.addView(imgView)

                val badge = TextView(this).apply {
                    text = "GIF"
                    textSize = 10f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    setPadding((6 * density).toInt(), (2 * density).toInt(), (6 * density).toInt(), (2 * density).toInt())
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#AA000000"))
                        cornerRadius = 6 * density
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.START
                    ).apply {
                        setMargins((6 * density).toInt(), 0, 0, (6 * density).toInt())
                    }
                }
                card.addView(badge)

                val cachedBmp = gifThumbCache.get(item.previewUrl)
                if (cachedBmp != null) {
                    imgView.setImageBitmap(cachedBmp)
                } else {
                    gifExecutor.execute {
                        val bmp = downloadBitmap(item.previewUrl)
                        if (bmp != null) {
                            gifThumbCache.put(item.previewUrl, bmp)
                            handler.post {
                                imgView.setImageBitmap(bmp)
                            }
                        }
                    }
                }

                row.addView(card)
            }
            grid.addView(row)
        }
    }

    private fun downloadBitmap(urlStr: String): Bitmap? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MojaSKKlavesnica/3.9 (https://github.com/tomas/MyKeyboard; Android)")
            }
            val bmp = conn.inputStream.use { BitmapFactory.decodeStream(it) }
            conn.disconnect()
            bmp
        } catch (_: Exception) {
            null
        }
    }

    private fun downloadAndCommitGif(item: GifItem) {
        Toast.makeText(this, "Vkladám GIF...", Toast.LENGTH_SHORT).show()
        gifExecutor.execute {
            try {
                val gifsDir = File(cacheDir, "gifs").apply { mkdirs() }
                // Vyčisti staršie dočasné GIFy
                gifsDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(15)?.forEach { it.delete() }

                val safeId = item.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                val outFile = File(gifsDir, "gif_$safeId.gif")
                if (!outFile.exists() || outFile.length() == 0L) {
                    val conn = (URL(item.fullGifUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 8000
                        readTimeout = 8000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "MojaSKKlavesnica/3.9 (https://github.com/tomas/MyKeyboard; Android)")
                    }
                    conn.inputStream.use { input ->
                        FileOutputStream(outFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                    conn.disconnect()
                }

                handler.post {
                    commitGifFileToApp(outFile, item.title.ifBlank { "GIF" })
                }
            } catch (_: Exception) {
                handler.post {
                    Toast.makeText(this, "Nepodarilo sa stiahnuť GIF", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun commitGifFileToApp(gifFile: File, description: String) {
        val ic = currentInputConnection ?: return
        val editorInfo = currentEditorInfo ?: return

        val contentUri = try {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", gifFile)
        } catch (_: Exception) {
            Toast.makeText(this, "Chyba pri príprave GIF súboru", Toast.LENGTH_SHORT).show()
            return
        }

        val supportedMimes = EditorInfoCompat.getContentMimeTypes(editorInfo)
        val supportsGif = supportedMimes.any {
            ClipDescription.compareMimeTypes(it, "image/gif") || ClipDescription.compareMimeTypes(it, "image/*")
        }

        if (!supportsGif) {
            Toast.makeText(this, "Táto aplikácia nepodporuje vkladanie GIFov", Toast.LENGTH_SHORT).show()
            return
        }

        val info = InputContentInfoCompat(
            contentUri,
            ClipDescription(description, arrayOf("image/gif")),
            null
        )
        val ok = InputConnectionCompat.commitContent(
            ic,
            editorInfo,
            info,
            InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
            null
        )
        if (ok) {
            lastAutoSpaceAfterSentencePunct = false
            lastAutoSpaceAfterWordSuggestion = false
            currentMode = PanelMode.LETTERS
            buildKeyboard()
        } else {
            Toast.makeText(this, "Nepodarilo sa vložiť GIF", Toast.LENGTH_SHORT).show()
        }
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
