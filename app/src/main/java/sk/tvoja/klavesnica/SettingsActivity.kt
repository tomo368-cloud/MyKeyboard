package sk.tvoja.klavesnica

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.text.InputType
import android.widget.EditText
import android.widget.Toast

class SettingsActivity : Activity() {

    private lateinit var permStatusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("keyboard_prefs", Context.MODE_PRIVATE)
        val density = resources.displayMetrics.density

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = "Moja SK Klávesnica v3.8"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "Presnosť písania, návrhy slov, gestá a rozmery klávesov"
            textSize = 14f
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(0, (4 * density).toInt(), 0, (20 * density).toInt())
        }
        root.addView(subtitle)

        val smartCard = createCard(density)
        val smartTitle = TextView(this).apply {
            text = "Presnosť, opravy a gestá"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, (10 * density).toInt())
        }
        smartCard.addView(smartTitle)

        addSwitchControl(
            container = smartCard,
            title = "Návrhy opráv slov v hornej lište",
            subtitle = "Zobrazí 3 slovenské návrhy pre opravu preklepu jedným ťuknutím",
            checked = prefs.getBoolean("spell_suggestions", true),
            density = density
        ) { isChecked ->
            prefs.edit().putBoolean("spell_suggestions", isChecked).apply()
        }

        addSwitchControl(
            container = smartCard,
            title = "Automatická oprava medzerníkom",
            subtitle = "Nahradí preklep modrým návrhom (ťuknutie na \"pôvodné\" v lište alebo Backspace ponechá tvoje slovo)",
            checked = prefs.getBoolean("auto_correct_space", false),
            density = density
        ) { isChecked ->
            prefs.edit().putBoolean("auto_correct_space", isChecked).apply()
        }

        addSwitchControl(
            container = smartCard,
            title = "Klávesy dĺžeň (´) a mäkčeň (ˇ) na klávesnici",
            subtitle = "Vypnuté = širšie písmená (diakritiku zadávaš swajpom hore alebo z návrhov)",
            checked = prefs.getBoolean("show_dead_keys", false),
            density = density
        ) { isChecked ->
            prefs.edit().putBoolean("show_dead_keys", isChecked).apply()
        }

        addSwitchControl(
            container = smartCard,
            title = "Náhľad stlačeného klávesu (bublina)",
            subtitle = "Zobrazí písmeno nad prstom pri ťuknutí aj pri potiahnutí hore",
            checked = prefs.getBoolean("key_preview_popup", true),
            density = density
        ) { isChecked ->
            prefs.edit().putBoolean("key_preview_popup", isChecked).apply()
        }

        addSwitchControl(
            container = smartCard,
            title = "Automatická medzera po interpunkcii",
            subtitle = "Pridá medzeru po . , ? ! a spojí ... ??? !!! bez medzier",
            checked = prefs.getBoolean("auto_space_punctuation", true),
            density = density
        ) { isChecked ->
            prefs.edit().putBoolean("auto_space_punctuation", isChecked).apply()
        }

        val currentSwipeDir = prefs.getString(
            "swipe_diacritic_dir",
            if (prefs.getBoolean("swipe_up_diacritics", true)) "up" else "off"
        ) ?: "up"

        addThreeOptionSelector(
            container = smartCard,
            title = "Diakritika potiahnutím prsta (Swipe)",
            subtitle = "Vyber si, či chceš písať dĺžne a mäkčene potiahnutím nahor alebo nadol",
            options = listOf(
                "up" to "Nahor (↑)",
                "down" to "Nadol (↓)",
                "both" to "Oba (↕)",
                "off" to "Vypnuté"
            ),
            selectedKey = currentSwipeDir,
            density = density
        ) { chosen ->
            prefs.edit()
                .putString("swipe_diacritic_dir", chosen)
                .putBoolean("swipe_up_diacritics", chosen != "off")
                .apply()
        }

        addSwitchControl(
            container = smartCard,
            title = "Rozdelená klávesnica na rozloženom Folde",
            subtitle = "Pri otvorenom veľkom displeji rozdelí klávesnicu na dve polovice pre pohodlné písanie palcami",
            checked = prefs.getBoolean("split_on_unfolded", true),
            density = density
        ) { isChecked ->
            prefs.edit().putBoolean("split_on_unfolded", isChecked).apply()
        }

        root.addView(smartCard)

        val permCard = createCard(density)
        val permTitle = TextView(this).apply {
            text = "Prístup k poslednému screenshotu"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        permCard.addView(permTitle)

        permStatusText = TextView(this).apply {
            textSize = 13f
            setPadding(0, (6 * density).toInt(), 0, (12 * density).toInt())
        }
        permCard.addView(permStatusText)
        updatePermissionStatus()

        val permBtn = createActionButton("Povoliť prístup k screenshotom", "#2E5BFF", density).apply {
            setOnClickListener {
                val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.READ_MEDIA_IMAGES
                } else {
                    Manifest.permission.READ_EXTERNAL_STORAGE
                }
                if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(this@SettingsActivity, "Povolenie je už aktívne!", Toast.LENGTH_SHORT).show()
                } else {
                    requestPermissions(arrayOf(perm), 101)
                }
            }
        }
        permCard.addView(permBtn)
        root.addView(permCard)

        val gifCard = createCard(density)
        val gifTitle = TextView(this).apply {
            text = "Nastavenie GIFov (voliteľné)"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        gifCard.addView(gifTitle)

        val gifSub = TextView(this).apply {
            text = "Predvolene funguje bezkľúčové vyhľadávanie. Ak chceš používať Google Tenor API v2, vlož sem svoj API kľúč:"
            textSize = 12f
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(0, (4 * density).toInt(), 0, (10 * density).toInt())
        }
        gifCard.addView(gifSub)

        val apiKeyInput = EditText(this).apply {
            hint = "Tenor API v2 kľúč (nepovinné)"
            setText(prefs.getString("tenor_api_key", "") ?: "")
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#777777"))
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            val padH = (12 * density).toInt()
            val padV = (10 * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A2A2A"))
                cornerRadius = 8 * density
            }
        }
        gifCard.addView(apiKeyInput)

        val saveApiBtn = createActionButton("Uložiť Tenor API kľúč", "#2A2A2A", density).apply {
            setOnClickListener {
                val cleanKey = apiKeyInput.text.toString().trim()
                prefs.edit().putString("tenor_api_key", cleanKey).apply()
                val msg = if (cleanKey.isEmpty()) {
                    "Kľúč vymazaný – používa sa bezkľúčový režim GIFov"
                } else {
                    "Tenor API kľúč uložený"
                }
                Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        gifCard.addView(saveApiBtn)
        root.addView(gifCard)

        val sizeCard = createCard(density)

        addSliderControl(
            container = sizeCard,
            label = "Čas pre dlhé stlačenie (alternatívy)",
            unit = "ms",
            min = 120,
            max = 260,
            current = prefs.getInt("long_press_ms", 185),
            density = density
        ) { value ->
            prefs.edit().putInt("long_press_ms", value).apply()
        }

        addSliderControl(
            container = sizeCard,
            label = "Výška klávesov",
            unit = "dp",
            min = 40,
            max = 74,
            current = prefs.getInt("key_height_dp", 52),
            density = density
        ) { value ->
            prefs.edit().putInt("key_height_dp", value).apply()
        }

        addSliderControl(
            container = sizeCard,
            label = "Medzery medzi klávesmi",
            unit = "dp",
            min = 2,
            max = 14,
            current = prefs.getInt("key_gap_dp", 5),
            density = density
        ) { value ->
            prefs.edit().putInt("key_gap_dp", value).apply()
        }

        addSliderControl(
            container = sizeCard,
            label = "Zaoblenie rohov klávesov",
            unit = "dp",
            min = 0,
            max = 24,
            current = prefs.getInt("key_radius_dp", 10),
            density = density
        ) { value ->
            prefs.edit().putInt("key_radius_dp", value).apply()
        }

        addSliderControl(
            container = sizeCard,
            label = "Šírka stredovej medzery (rozložený Fold)",
            unit = "dp",
            min = 24,
            max = 110,
            current = prefs.getInt("split_gap_dp", 52),
            density = density
        ) { value ->
            prefs.edit().putInt("split_gap_dp", value).apply()
        }

        root.addView(sizeCard)

        val enableBtn = createActionButton("1. Zapnúť klávesnicu v systéme", "#2A2A2A", density).apply {
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            }
        }
        root.addView(enableBtn)

        val switchBtn = createActionButton("2. Vybrať Moja SK Klávesnica", "#00A86B", density).apply {
            setOnClickListener {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
            }
        }
        root.addView(switchBtn)

        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updatePermissionStatus()
    }

    private fun updatePermissionStatus() {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val granted = checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            permStatusText.text = "Stav: Povolené (posledný screenshot sa zobrazí v schránke)"
            permStatusText.setTextColor(Color.parseColor("#4ADE80"))
        } else {
            permStatusText.text = "Stav: Nepovolené (klikni nižšie pre zobrazenie screenshotov v schránke)"
            permStatusText.setTextColor(Color.parseColor("#F87171"))
        }
    }

    private fun createCard(density: Float): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * density).toInt()
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E1E1E"))
                cornerRadius = 14 * density
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, (16 * density).toInt())
            }
        }
    }

    private fun createActionButton(textLabel: String, hexColor: String, density: Float): Button {
        return Button(this).apply {
            text = textLabel
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexColor))
                cornerRadius = 10 * density
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * density).toInt()
            ).apply {
                setMargins(0, (6 * density).toInt(), 0, (6 * density).toInt())
            }
        }
    }

    private fun addSwitchControl(
        container: LinearLayout,
        title: String,
        subtitle: String,
        checked: Boolean,
        density: Float,
        onToggle: (Boolean) -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * density).toInt(), 0, (10 * density).toInt())
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, (12 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleView = TextView(this).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }

        val subView = TextView(this).apply {
            text = subtitle
            textSize = 12f
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(0, (2 * density).toInt(), 0, 0)
        }

        textCol.addView(titleView)
        textCol.addView(subView)

        val sw = Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked ->
                onToggle(isChecked)
            }
        }

        row.addView(textCol)
        row.addView(sw)
        container.addView(row)
    }

    private fun addSliderControl(
        container: LinearLayout,
        label: String,
        unit: String,
        min: Int,
        max: Int,
        current: Int,
        density: Float,
        onChanged: (Int) -> Unit
    ) {
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
        }

        val labelView = TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val valueView = TextView(this).apply {
            text = "$current $unit"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#60A5FA"))
            gravity = Gravity.END
        }

        headerRow.addView(labelView)
        headerRow.addView(valueView)
        container.addView(headerRow)

        val seekBar = SeekBar(this).apply {
            this.max = max - min
            progress = (current - min).coerceIn(0, max - min)
            setPadding(0, (4 * density).toInt(), 0, (14 * density).toInt())
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val actual = min + p
                    valueView.text = "$actual $unit"
                    onChanged(actual)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        container.addView(seekBar)
    }

    private fun addThreeOptionSelector(
        container: LinearLayout,
        title: String,
        subtitle: String,
        options: List<Pair<String, String>>,
        selectedKey: String,
        density: Float,
        onSelect: (String) -> Unit
    ) {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (8 * density).toInt(), 0, (12 * density).toInt())
        }

        val titleView = TextView(this).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        val subView = TextView(this).apply {
            text = subtitle
            textSize = 12f
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(0, (2 * density).toInt(), 0, (8 * density).toInt())
        }
        wrap.addView(titleView)
        wrap.addView(subView)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val buttons = mutableListOf<Pair<String, Button>>()
        fun refreshStyles(active: String) {
            for ((k, b) in buttons) {
                val isSel = k == active
                b.background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isSel) "#2E5BFF" else "#2A2A2A"))
                    cornerRadius = 8 * density
                }
                b.setTextColor(if (isSel) Color.WHITE else Color.parseColor("#CCCCCC"))
            }
        }

        options.forEachIndexed { idx, (key, label) ->
            val btn = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setPadding((6 * density).toInt(), 0, (6 * density).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    (40 * density).toInt(),
                    1f
                ).apply {
                    if (idx > 0) setMargins((6 * density).toInt(), 0, 0, 0)
                }
                setOnClickListener {
                    refreshStyles(key)
                    onSelect(key)
                }
            }
            buttons.add(key to btn)
            btnRow.addView(btn)
        }

        refreshStyles(selectedKey)
        wrap.addView(btnRow)
        container.addView(wrap)
    }
}
