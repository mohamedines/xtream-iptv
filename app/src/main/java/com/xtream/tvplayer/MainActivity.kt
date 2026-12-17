package com.xtream.tvplayer

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.*
import android.widget.*
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.ImageLoader
import coil.dispose
import coil.load
import coil.request.CachePolicy
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit

data class Category(val id: String, val name: String)
data class Channel(
    val num: Int,
    val id: String,
    val name: String,
    val icon: String,
    val ext: String = "ts",
    val directUrl: String = ""
)

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private val PICK_M3U_REQUEST = 1001
    private val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

    private val scope = MainScope()
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .header("User-Agent", USER_AGENT)
                .build()
            chain.proceed(req)
        }
        .build()

    private lateinit var piconLoader: ImageLoader
    private lateinit var rootContainer: FrameLayout
    private var exoPlayer: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private var bufferSpinner: ProgressBar? = null
    private var isFullscreen = false
    private var currentScreen = "HOME" // HOME, CONFIG, LIVE, MOVIE, SERIES, M3U

    // Server & App Config state
    private var serverSlot = 1
    private var serverUrl = ""
    private var username = ""
    private var password = ""
    private var piconsEnabled = true
    private var epgEnabled = true
    private var parentalEnabled = false
    private var parentalPin = "0000"

    // Playback & Aspect Ratio state
    private var retryCount = 0
    private var lastStreamUrl = ""
    private var aspectModeIndex = 0
    private val aspectModes = listOf(
        Pair(AspectRatioFrameLayout.RESIZE_MODE_FILL, "16:9 Plein"),
        Pair(AspectRatioFrameLayout.RESIZE_MODE_FIT, "Original (Fit)"),
        Pair(AspectRatioFrameLayout.RESIZE_MODE_ZOOM, "Zoom")
    )

    // Live / VOD / M3U Data
    private var categories = mutableListOf<Category>()
    private var currentCatIndex = 0
    private var channels = mutableListOf<Channel>()
    private var allStreamsCache = mutableListOf<Channel>()
    private var m3uGroups = linkedMapOf<String, MutableList<Channel>>()
    private var selectedListIndex = -1
    private var playingChannelId = ""
    private var playingChannelIndex = -1
    private var showingCategories = false

    // Callbacks
    private var exitFullscreenAction: (() -> Unit)? = null
    private var showCategoriesInListAction: (() -> Unit)? = null
    private var openSearchAction: (() -> Unit)? = null
    private var openFavoritesAction: (() -> Unit)? = null
    private var zapChannelAction: ((Int) -> Unit)? = null
    private var cycleAspectAction: (() -> Unit)? = null
    private var toggleOsdAction: (() -> Unit)? = null
    private var openTracksDialogAction: (() -> Unit)? = null

    // Clock & OSD handlers
    private val uiHandler = Handler(Looper.getMainLooper())
    private var clockTextView: TextView? = null
    private var dateTextView: TextView? = null

    private val clockRunnable = object : Runnable {
        override fun run() {
            val now = Date()
            val timeFmt = SimpleDateFormat("HH:mm", Locale.FRENCH)
            val dayFmt = SimpleDateFormat("EEEE", Locale.FRENCH)
            val dateFmt = SimpleDateFormat("dd/MM/yyyy", Locale.FRENCH)
            val dayName = dayFmt.format(now).replaceFirstChar { it.uppercase() }
            clockTextView?.text = timeFmt.format(now)
            dateTextView?.text = "$dayName\n${dateFmt.format(now)}"
            uiHandler.postDelayed(this, 10000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        )

        // Persistent Picons ImageLoader (Memory + Disk Cache, ignores server no-cache headers)
        piconLoader = ImageLoader.Builder(this)
            .okHttpClient(http)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.ENABLED)
            .respectCacheHeaders(false)
            .crossfade(false)
            .build()

        loadServerSlot(1)
        rootContainer = FrameLayout(this)
        setContentView(rootContainer)
        showHomeScreen()
        uiHandler.post(clockRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacksAndMessages(null)
        releasePlayer()
        scope.cancel()
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun loadServerSlot(slot: Int) {
        serverSlot = slot
        val prefs = getSharedPreferences("xtream_prefs", Context.MODE_PRIVATE)
        serverUrl = prefs.getString("url_$slot", "") ?: ""
        username = prefs.getString("user_$slot", "") ?: ""
        password = prefs.getString("pass_$slot", "") ?: ""
        piconsEnabled = prefs.getBoolean("picons_$slot", true)
        epgEnabled = prefs.getBoolean("epg_$slot", true)
        parentalEnabled = prefs.getBoolean("parental_enabled", false)
        parentalPin = prefs.getString("parental_pin", "0000") ?: "0000"
    }

    private fun saveServerSlot() {
        val prefs = getSharedPreferences("xtream_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("url_$serverSlot", serverUrl.trim().trimEnd('/'))
            .putString("user_$serverSlot", username.trim())
            .putString("pass_$serverSlot", password.trim())
            .putBoolean("picons_$serverSlot", piconsEnabled)
            .putBoolean("epg_$serverSlot", epgEnabled)
            .putBoolean("parental_enabled", parentalEnabled)
            .putString("parental_pin", parentalPin)
            .apply()
    }

    // ==================== USB M3U PICKER & PARSER ====================

    private fun openUsbM3uPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, PICK_M3U_REQUEST)
        } catch (e: Exception) {
            Toast.makeText(this, "Gestionnaire de fichiers introuvable sur cet appareil", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_M3U_REQUEST && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            parseM3uFromUri(uri)
        }
    }

    private fun parseM3uFromUri(uri: Uri) {
        Toast.makeText(this, "Chargement du fichier M3U...", Toast.LENGTH_SHORT).show()
        scope.launch(Dispatchers.IO) {
            val groups = linkedMapOf<String, MutableList<Channel>>()
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    val reader = BufferedReader(InputStreamReader(input))
                    var line: String?
                    var currentName = ""
                    var currentLogo = ""
                    var currentGroup = "M3U USB"
                    var count = 0

                    while (reader.readLine().also { line = it } != null) {
                        val l = line!!.trim()
                        if (l.startsWith("#EXTINF", ignoreCase = true)) {
                            currentLogo = Regex("""tvg-logo="([^"]*)"""").find(l)?.groupValues?.get(1) ?: ""
                            currentGroup = Regex("""group-title="([^"]*)"""").find(l)?.groupValues?.get(1)
                                ?.ifBlank { "M3U USB" } ?: "M3U USB"
                            currentName = l.substringAfterLast(",").trim().ifBlank { "Chaîne ${count + 1}" }
                        } else if (l.isNotEmpty() && !l.startsWith("#")) {
                            count++
                            val list = groups.getOrPut(currentGroup) { mutableListOf() }
                            list.add(
                                Channel(
                                    num = list.size + 1,
                                    id = "m3u_$count",
                                    name = currentName.ifBlank { "Chaîne $count" },
                                    icon = currentLogo,
                                    ext = "ts",
                                    directUrl = l
                                )
                            )
                            currentName = ""
                            currentLogo = ""
                        }
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Erreur lecture M3U: ${e.message}", Toast.LENGTH_LONG).show()
                }
                return@launch
            }

            withContext(Dispatchers.Main) {
                if (groups.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Aucune chaîne trouvée dans ce fichier M3U", Toast.LENGTH_LONG).show()
                } else {
                    m3uGroups = groups
                    openMediaScreen("M3U")
                }
            }
        }
    }

    // ==================== FAVORITES, RECENTS & HIDDEN CATEGORIES ====================

    private fun getStoredList(prefName: String, key: String): MutableList<Channel> {
        val prefs = getSharedPreferences(prefName, Context.MODE_PRIVATE)
        val raw = prefs.getString(key, "[]") ?: "[]"
        val list = mutableListOf<Channel>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    Channel(
                        i + 1,
                        o.optString("id"),
                        o.optString("name"),
                        o.optString("icon"),
                        o.optString("ext", "ts"),
                        o.optString("directUrl", "")
                    )
                )
            }
        } catch (_: Exception) {}
        return list
    }

    private fun saveStoredList(prefName: String, key: String, list: List<Channel>) {
        val arr = JSONArray()
        list.forEach { ch ->
            arr.put(JSONObject().apply {
                put("id", ch.id)
                put("name", ch.name)
                put("icon", ch.icon)
                put("ext", ch.ext)
                put("directUrl", ch.directUrl)
            })
        }
        getSharedPreferences(prefName, Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }

    private fun getFavorites(mode: String): MutableList<Channel> = getStoredList("xtream_favs", "fav_$mode")

    private fun isFavorite(mode: String, id: String): Boolean = getFavorites(mode).any { it.id == id }

    private fun toggleFavorite(mode: String, ch: Channel): Boolean {
        val list = getFavorites(mode)
        val existing = list.indexOfFirst { it.id == ch.id }
        val added = if (existing >= 0) {
            list.removeAt(existing)
            false
        } else {
            list.add(ch)
            true
        }
        saveStoredList("xtream_favs", "fav_$mode", list)
        return added
    }

    private fun getRecents(mode: String): MutableList<Channel> = getStoredList("xtream_recents", "rec_$mode")

    private fun addToRecents(mode: String, ch: Channel) {
        val list = getRecents(mode)
        list.removeAll { it.id == ch.id }
        list.add(0, ch)
        if (list.size > 20) list.subList(20, list.size).clear()
        saveStoredList("xtream_recents", "rec_$mode", list)
    }

    private fun getHiddenCategories(mode: String): MutableSet<String> {
        val prefs = getSharedPreferences("xtream_hidden_cats", Context.MODE_PRIVATE)
        return prefs.getStringSet("hidden_$mode", emptySet())?.toMutableSet() ?: mutableSetOf()
    }

    private fun hideCategory(mode: String, catId: String) {
        val set = getHiddenCategories(mode)
        set.add(catId)
        getSharedPreferences("xtream_hidden_cats", Context.MODE_PRIVATE)
            .edit().putStringSet("hidden_$mode", set).apply()
    }

    private fun restoreAllHiddenCategories() {
        getSharedPreferences("xtream_hidden_cats", Context.MODE_PRIVATE).edit().clear().apply()
        Toast.makeText(this, "Toutes les catégories ont été restaurées", Toast.LENGTH_SHORT).show()
    }

    private fun isAdultCategory(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return listOf("adult", "xxx", "+18", "18+", "porn", "erotic", "hot").any { lower.contains(it) }
    }

    private fun requireParentalPin(onSuccess: () -> Unit) {
        if (!parentalEnabled) {
            onSuccess()
            return
        }
        val input = EditText(this).apply {
            hint = "Code PIN (ex: 0000)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("Contrôle Parental")
            .setView(input)
            .setPositiveButton("Valider") { _, _ ->
                if (input.text.toString().trim() == parentalPin) {
                    onSuccess()
                } else {
                    Toast.makeText(this, "Code PIN incorrect", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    // ==================== CUSTOM BACKGROUNDS & ICONS ====================

    private fun createDarkBackground(): Drawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Color.parseColor("#181C22"), Color.parseColor("#21262E"), Color.parseColor("#161A20"))
    )

    private fun createStatusBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(dp(8), dp(4), dp(12), dp(4))
        }
        dateTextView = TextView(this).apply {
            text = "Jeudi\n17/12/2026"
            setTextColor(Color.parseColor("#CCCCCC"))
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(8), 0)
        }
        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#FFE600"))
            layoutParams = LinearLayout.LayoutParams(dp(3), dp(26))
        }
        clockTextView = TextView(this).apply {
            text = "12:45"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, 0, 0)
        }
        bar.addView(dateTextView)
        bar.addView(divider)
        bar.addView(clockTextView)
        uiHandler.post(clockRunnable)
        return bar
    }

    private fun createVectorIconView(type: String, sizeDp: Int): View = object : View(this) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = dp(4).toFloat()
        }
        private val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        init {
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            when (type) {
                "TV" -> {
                    canvas.drawLine(cx, h * 0.35f, cx - w * 0.22f, h * 0.1f, p)
                    canvas.drawLine(cx, h * 0.35f, cx + w * 0.22f, h * 0.1f, p)
                    canvas.drawRoundRect(w * 0.12f, h * 0.35f, w * 0.88f, h * 0.85f, 12f, 12f, p)
                }
                "MOVIE", "SERIES" -> {
                    val r = w * 0.34f
                    canvas.drawCircle(cx, cy, r, fillP)
                    val holeP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2A303A") }
                    for (i in 0..4) {
                        val a = Math.toRadians(i * 72.0 - 90.0)
                        canvas.drawCircle(cx + (r * 0.55f * Math.cos(a)).toFloat(), cy + (r * 0.55f * Math.sin(a)).toFloat(), r * 0.22f, holeP)
                    }
                    canvas.drawCircle(cx, cy, r * 0.15f, holeP)
                    canvas.drawLine(cx - r * 0.6f, cy + r * 0.7f, cx - r * 1.05f, cy + r * 1.15f, p)
                }
                "CONFIG", "GEAR" -> {
                    val r = w * 0.32f
                    canvas.drawCircle(cx, cy, r, p)
                    canvas.drawCircle(cx, cy, r * 0.45f, p)
                    for (i in 0..7) {
                        val a = Math.toRadians(i * 45.0)
                        canvas.drawLine(
                            cx + (r * 0.45f * Math.cos(a)).toFloat(), cy + (r * 0.45f * Math.sin(a)).toFloat(),
                            cx + (r * 1.32f * Math.cos(a)).toFloat(), cy + (r * 1.32f * Math.sin(a)).toFloat(), p
                        )
                    }
                }
            }
        }
    }

    // ==================== 1. HOME SCREEN ====================

    private fun showHomeScreen() {
        currentScreen = "HOME"
        showingCategories = false
        releasePlayer()
        rootContainer.removeAllViews()

        val layout = FrameLayout(this).apply { background = createDarkBackground() }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val items = listOf(
            Triple("TV", "TV EN DIRECT") { openMediaScreen("LIVE") },
            Triple("MOVIE", "FILMS") { openMediaScreen("MOVIE") },
            Triple("SERIES", "SÉRIES") { openMediaScreen("SERIES") },
            Triple("CONFIG", "Configuration") { showConfigScreen() }
        )

        var firstTile: View? = null
        items.forEachIndexed { index, (iconType, label, action) ->
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                val lp = LinearLayout.LayoutParams(dp(165), dp(210))
                lp.setMargins(dp(12), 0, dp(12), 0)
                layoutParams = lp
            }

            val box = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(155), dp(155))
                addView(createVectorIconView(iconType, 100).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(100), dp(100), Gravity.CENTER)
                })
            }

            val title = TextView(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, 0)
            }

            fun updateStyle(focused: Boolean) {
                val bg = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    if (focused) {
                        setColor(Color.parseColor("#FFE600"))
                        setStroke(dp(3), Color.WHITE)
                    } else {
                        setColor(Color.parseColor("#2A303A"))
                        setStroke(dp(1), Color.parseColor("#454D59"))
                    }
                }
                box.background = bg
                title.setTextColor(if (focused) Color.parseColor("#FFE600") else Color.WHITE)
                container.scaleX = if (focused) 1.07f else 1.0f
                container.scaleY = if (focused) 1.07f else 1.0f
            }

            updateStyle(index == 0)
            container.setOnFocusChangeListener { _, hasFocus -> updateStyle(hasFocus) }
            container.setOnClickListener { action() }
            container.addView(box)
            container.addView(title)
            row.addView(container)
            if (index == 0) firstTile = container
        }

        layout.addView(row)
        rootContainer.addView(layout)
        firstTile?.requestFocus()
    }

    // ==================== 2. CONFIGURATION SCREEN ====================

    private fun showConfigScreen() {
        currentScreen = "CONFIG"
        showingCategories = false
        releasePlayer()
        rootContainer.removeAllViews()

        val root = FrameLayout(this).apply { background = createDarkBackground() }

        val topBar = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(56), Gravity.TOP
            )
        }
        val titleTab = TextView(this).apply {
            text = "FLIXTRA TV — Configuration"
            setTextColor(Color.parseColor("#111111"))
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFE600"))
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(16).toFloat(), dp(16).toFloat(), 0f, 0f)
            }
            layoutParams = FrameLayout.LayoutParams(dp(420), dp(42), Gravity.START or Gravity.TOP)
        }
        topBar.addView(titleTab)
        topBar.addView(createStatusBar().apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL
            )
        })
        root.addView(topBar)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(40), dp(58), dp(40), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val formCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.74f)
        }

        lateinit var valServer: TextView
        lateinit var valUrl: TextView
        lateinit var valUser: TextView
        lateinit var valPass: TextView
        lateinit var valPicons: TextView
        lateinit var valEpg: TextView
        lateinit var valParental: TextView

        fun refreshFields() {
            valServer.text = "<   $serverSlot   >"
            valUrl.text = if (serverUrl.isEmpty()) "http://server:port" else serverUrl
            valUser.text = if (username.isEmpty()) "—" else username
            valPass.text = if (password.isEmpty()) "—" else password
            valPicons.text = if (piconsEnabled) "ON" else "OFF"
            valEpg.text = if (epgEnabled) "ON" else "OFF"
            valParental.text = if (parentalEnabled) "ON (PIN: $parentalPin)" else "OFF"
        }

        fun addFormRow(label: String, initialValue: String, onClick: () -> Unit, onLeftRight: ((Int) -> Unit)? = null): Pair<LinearLayout, TextView> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setPadding(dp(20), dp(6), dp(20), dp(6))
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(38))
                lp.setMargins(0, dp(2), 0, dp(2))
                layoutParams = lp
            }
            val lbl = TextView(this).apply {
                text = label
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.45f)
            }
            val valueTv = TextView(this).apply {
                text = initialValue
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.55f)
            }
            row.addView(lbl)
            row.addView(valueTv)

            fun styleRow(focused: Boolean) {
                if (focused) {
                    row.background = GradientDrawable().apply {
                        setColor(Color.parseColor("#FFE600"))
                        cornerRadius = dp(6).toFloat()
                    }
                    lbl.setTextColor(Color.parseColor("#111111"))
                    valueTv.setTextColor(Color.parseColor("#111111"))
                } else {
                    row.background = GradientDrawable().apply {
                        setColor(Color.parseColor("#252B34"))
                        cornerRadius = dp(6).toFloat()
                        setStroke(dp(1), Color.parseColor("#38404D"))
                    }
                    lbl.setTextColor(Color.WHITE)
                    valueTv.setTextColor(Color.parseColor("#E0E0E0"))
                }
            }
            styleRow(false)
            row.setOnFocusChangeListener { _, hasFocus -> styleRow(hasFocus) }
            row.setOnClickListener { onClick() }
            if (onLeftRight != null) {
                row.setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) { onLeftRight(-1); return@setOnKeyListener true }
                        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) { onLeftRight(1); return@setOnKeyListener true }
                    }
                    false
                }
            }
            formCol.addView(row)
            return Pair(row, valueTv)
        }

        fun promptInput(title: String, current: String, isNumeric: Boolean = false, onSave: (String) -> Unit) {
            val input = EditText(this).apply {
                setText(current)
                inputType = if (isNumeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_TEXT_VARIATION_URI
                setSelection(text.length)
            }
            AlertDialog.Builder(this)
                .setTitle(title)
                .setView(input)
                .setPositiveButton("OK") { _, _ ->
                    onSave(input.text.toString().trim())
                    saveServerSlot()
                    refreshFields()
                }
                .setNegativeButton("Annuler", null)
                .show()
        }

        val (rowServer, tvS) = addFormRow("Server Slot", "<   $serverSlot   >", {
            val next = if (serverSlot >= 5) 1 else serverSlot + 1
            loadServerSlot(next); refreshFields()
        }, { dir ->
            val next = ((serverSlot - 1 + dir + 5) % 5) + 1
            loadServerSlot(next); refreshFields()
        })
        valServer = tvS

        val (_, tvUrl) = addFormRow("Server URL", serverUrl, {
            promptInput("Server URL (ex: http://host:8080)", serverUrl) { serverUrl = it }
        })
        valUrl = tvUrl

        val (_, tvUser) = addFormRow("User name", username, {
            promptInput("User name", username) { username = it }
        })
        valUser = tvUser

        val (_, tvPass) = addFormRow("Mot de passe", password, {
            promptInput("Mot de passe", password) { password = it }
        })
        valPass = tvPass

        val (_, tvPic) = addFormRow("Logos (Picons)", "ON", {
            piconsEnabled = !piconsEnabled; saveServerSlot(); refreshFields()
        }, {
            piconsEnabled = !piconsEnabled; saveServerSlot(); refreshFields()
        })
        valPicons = tvPic

        val (_, tvEpg) = addFormRow("Guide TV (EPG)", "ON", {
            epgEnabled = !epgEnabled; saveServerSlot(); refreshFields()
        }, {
            epgEnabled = !epgEnabled; saveServerSlot(); refreshFields()
        })
        valEpg = tvEpg

        val (_, tvPar) = addFormRow("Contrôle Parental", "OFF", {
            parentalEnabled = !parentalEnabled
            saveServerSlot(); refreshFields()
        }, {
            promptInput("Nouveau code PIN (4 chiffres)", parentalPin, true) {
                if (it.isNotEmpty()) parentalPin = it
            }
        })
        valParental = tvPar

        addFormRow("📂 Charger M3U (USB)", "Parcourir USB / Fichiers", { openUsbM3uPicker() })
        addFormRow("Catégories masquées", "Restaurer tout", { restoreAllHiddenCategories() })
        addFormRow("Login (Xtream)", "Appuyez OK", {
            saveServerSlot()
            if (serverUrl.isBlank() || username.isBlank() || password.isBlank()) {
                Toast.makeText(this, "Veuillez remplir URL, User name et Mot de passe", Toast.LENGTH_LONG).show()
            } else {
                openMediaScreen("LIVE")
            }
        })

        refreshFields()

        val gearBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.26f)
            addView(createVectorIconView("GEAR", 140).apply {
                alpha = 0.5f
                layoutParams = FrameLayout.LayoutParams(dp(140), dp(140), Gravity.CENTER)
            })
        }

        content.addView(formCol)
        content.addView(gearBox)
        root.addView(content)
        rootContainer.addView(root)
        rowServer.requestFocus()
    }

    // ==================== 3. MEDIA SCREEN (15 CHANNELS + PERSISTENT PICONS) ====================

    private fun openMediaScreen(mode: String) {
        if (mode != "M3U" && (serverUrl.isBlank() || username.isBlank() || password.isBlank())) {
            Toast.makeText(this, "Configurez d'abord votre serveur Xtream ou chargez un M3U", Toast.LENGTH_SHORT).show()
            showConfigScreen()
            return
        }
        currentScreen = mode
        isFullscreen = false
        showingCategories = false
        allStreamsCache.clear()
        rootContainer.removeAllViews()

        val outerRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#181C22"))
        }

        // ---------- TOP HEADER BAR ----------
        val topHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#12151A"))
            setPadding(dp(12), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        }

        val logoBadge = TextView(this).apply {
            text = "  FLIXTRA TV  "
            setTextColor(Color.parseColor("#111111"))
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFE600"))
                cornerRadius = dp(6).toFloat()
            }
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        topHeader.addView(logoBadge)

        val countBadge = TextView(this).apply {
            text = "0"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A303A"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#4B5360"))
            }
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(12)
                marginEnd = dp(10)
            }
        }
        topHeader.addView(countBadge)

        fun addNavTab(label: String, isActive: Boolean, onClick: () -> Unit): TextView {
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isActive) Color.parseColor("#111111") else Color.parseColor("#CCCCCC"))
                setPadding(dp(10), dp(5), dp(10), dp(5))
                isClickable = true
                if (isActive) {
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#FFE600"))
                        cornerRadius = dp(6).toFloat()
                    }
                }
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener { onClick() }
            }
            topHeader.addView(tv)
            return tv
        }

        addNavTab("TV EN DIRECT", mode == "LIVE" || mode == "M3U") { if (mode != "LIVE") openMediaScreen("LIVE") }
        addNavTab("FILMS", mode == "MOVIE") { if (mode != "MOVIE") openMediaScreen("MOVIE") }
        addNavTab("SÉRIES", mode == "SERIES") { if (mode != "SERIES") openMediaScreen("SERIES") }
        addNavTab("FAVORIS", false) { openFavoritesAction?.invoke() }

        topHeader.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })

        fun addColorPill(colorHex: String, label: String, onClick: () -> Unit) {
            val pill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                setPadding(dp(6), dp(3), dp(8), dp(3))
                setOnClickListener { onClick() }
            }
            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(colorHex))
                }
                layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(5) }
            }
            val tv = TextView(this).apply {
                text = label
                setTextColor(Color.parseColor("#E0E0E0"))
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
            }
            pill.addView(dot)
            pill.addView(tv)
            topHeader.addView(pill)
        }

        addColorPill("#E53935", "Recherche") { openSearchAction?.invoke() }
        addColorPill("#43A047", "Catégories") { showCategoriesInListAction?.invoke() }
        addColorPill("#FFE600", "Favoris") { openFavoritesAction?.invoke() }
        addColorPill("#1E88E5", "Config / USB") { showConfigScreen() }

        clockTextView = TextView(this).apply {
            text = "12:45"
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, 0, 0)
        }
        topHeader.addView(clockTextView)
        uiHandler.post(clockRunnable)

        outerRoot.addView(topHeader)

        // ---------- MAIN SPLIT BODY ----------
        val mainSplit = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(4), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // LEFT PANEL (44%): 15-Channel List
        var rowHeightPx = dp(36)
        val listView = ListView(this).apply {
            setBackgroundColor(Color.parseColor("#1D2128"))
            divider = ColorDrawable(Color.parseColor("#383E4A"))
            dividerHeight = dp(1)
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.44f).apply {
                marginEnd = dp(10)
            }
        }
        mainSplit.addView(listView)

        // RIGHT PANEL (56%): Preview + Buffering Spinner + Fullscreen OSD + 4 EPG Cards
        val rightPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.56f)
        }

        val previewFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                setStroke(dp(1), Color.parseColor("#454D59"))
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.63f).apply {
                bottomMargin = dp(8)
            }
            isClickable = true
        }

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = aspectModes[aspectModeIndex].first
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        previewFrame.addView(playerView)

        bufferSpinner = ProgressBar(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER)
        }
        previewFrame.addView(bufferSpinner)

        // Fullscreen OSD Overlay Bar
        val osdBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D912151A"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(2), Color.parseColor("#FFE600"))
            }
            setPadding(dp(20), dp(12), dp(20), dp(12))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
            ).apply {
                setMargins(dp(28), 0, dp(28), dp(24))
            }
        }
        val osdTitle = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#FFE600"))
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val osdSub = TextView(this).apply {
            text = "▲▼ Zapping   |   ◄ Audio/Sous-titres   |   ► Format: 16:9 Plein   |   BACK: Retour"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(0, dp(4), 0, 0)
        }
        osdBar.addView(osdTitle)
        osdBar.addView(osdSub)
        previewFrame.addView(osdBar)

        val hideOsdRunnable = Runnable { osdBar.visibility = View.GONE }
        fun showOsdTemporarily() {
            if (!isFullscreen) return
            osdBar.visibility = View.VISIBLE
            uiHandler.removeCallbacks(hideOsdRunnable)
            uiHandler.postDelayed(hideOsdRunnable, 4000)
        }
        toggleOsdAction = {
            if (osdBar.visibility == View.VISIBLE) {
                osdBar.visibility = View.GONE
            } else {
                showOsdTemporarily()
            }
        }

        rightPanel.addView(previewFrame)

        val epgContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.37f)
        }

        fun createEpgCard(hasProgress: Boolean): Pair<TextView, TextView> {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#222730"))
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(1), Color.parseColor("#383E4A"))
                }
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    bottomMargin = dp(5)
                }
            }
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(this).apply {
                text = "● Sélectionnez une chaîne"
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val timeTv = TextView(this).apply {
                text = "--:-- / --:--"
                setTextColor(Color.parseColor("#FFE600"))
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
            }
            topRow.addView(titleTv)
            topRow.addView(timeTv)
            card.addView(topRow)

            if (hasProgress) {
                val barBg = FrameLayout(this).apply {
                    setBackgroundColor(Color.parseColor("#383E4A"))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(4)).apply {
                        topMargin = dp(5)
                    }
                }
                val barFill = View(this).apply {
                    setBackgroundColor(Color.parseColor("#FFE600"))
                    layoutParams = FrameLayout.LayoutParams(dp(220), FrameLayout.LayoutParams.MATCH_PARENT)
                }
                barBg.addView(barFill)
                card.addView(barBg)
            }
            epgContainer.addView(card)
            return Pair(titleTv, timeTv)
        }

        val (epg1Title, epg1Time) = createEpgCard(true)
        val (epg2Title, epg2Time) = createEpgCard(false)
        val (epg3Title, _) = createEpgCard(false)
        val (epg4Title, _) = createEpgCard(false)

        epg3Title.text = "● ◄ Catégories   |   ► Favoris ★   |   2x OK: Plein Écran"
        epg4Title.text = "● Plein Écran : ▲▼ Zapping  |  ◄ Audio/Sub  |  ► Format"

        rightPanel.addView(epgContainer)
        mainSplit.addView(rightPanel)
        outerRoot.addView(mainSplit)
        rootContainer.addView(outerRoot)

        initPlayer()

        fun toggleFullscreen(enable: Boolean) {
            isFullscreen = enable
            if (enable) {
                topHeader.visibility = View.GONE
                listView.visibility = View.GONE
                epgContainer.visibility = View.GONE
                mainSplit.setPadding(0, 0, 0, 0)
                rightPanel.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT
                )
                previewFrame.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT
                )
                playerView?.resizeMode = aspectModes[aspectModeIndex].first
                showOsdTemporarily()
            } else {
                osdBar.visibility = View.GONE
                topHeader.visibility = View.VISIBLE
                listView.visibility = View.VISIBLE
                epgContainer.visibility = View.VISIBLE
                mainSplit.setPadding(dp(10), dp(4), dp(10), dp(8))
                rightPanel.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.56f)
                previewFrame.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.63f).apply {
                    bottomMargin = dp(8)
                }
                playerView?.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                listView.requestFocus()
            }
        }
        exitFullscreenAction = { toggleFullscreen(false) }

        cycleAspectAction = {
            aspectModeIndex = (aspectModeIndex + 1) % aspectModes.size
            val (modeVal, label) = aspectModes[aspectModeIndex]
            playerView?.resizeMode = modeVal
            osdSub.text = "▲▼ Zapping   |   ◄ Audio/Sous-titres   |   ► Format: $label   |   BACK: Retour"
            showOsdTemporarily()
            Toast.makeText(this, "Format vidéo : $label", Toast.LENGTH_SHORT).show()
        }

        openTracksDialogAction = { showAudioSubtitleDialog() }

        previewFrame.setOnClickListener {
            if (isFullscreen) toggleOsdAction?.invoke() else toggleFullscreen(true)
        }

        // ---------- 15-CHANNEL ADAPTER WITH PERSISTENT PICONS ----------
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = if (showingCategories) categories.size else channels.size
            override fun getItem(pos: Int): Any = if (showingCategories) categories[pos] else channels[pos]
            override fun getItemId(pos: Int): Long = pos.toLong()
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup?): View {
                val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(1), dp(10), dp(1))

                    addView(TextView(this@MainActivity).apply {
                        tag = "num"
                        textSize = 15f
                        typeface = Typeface.DEFAULT_BOLD
                        layoutParams = LinearLayout.LayoutParams(dp(40), LinearLayout.LayoutParams.WRAP_CONTENT)
                    })
                    addView(ImageView(this@MainActivity).apply {
                        tag = "icon"
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        layoutParams = LinearLayout.LayoutParams(dp(54), dp(28)).apply { marginEnd = dp(8) }
                    })
                    addView(TextView(this@MainActivity).apply {
                        tag = "name"
                        textSize = 16f
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    addView(TextView(this@MainActivity).apply {
                        tag = "fav"
                        text = " ★"
                        textSize = 15f
                        visibility = View.GONE
                    })
                }

                row.layoutParams = AbsListView.LayoutParams(AbsListView.LayoutParams.MATCH_PARENT, rowHeightPx)

                val isSelected = (pos == selectedListIndex)
                val numTv = row.findViewWithTag<TextView>("num")
                val iconIv = row.findViewWithTag<ImageView>("icon")
                val nameTv = row.findViewWithTag<TextView>("name")
                val favTv = row.findViewWithTag<TextView>("fav")

                val iconH = (rowHeightPx - dp(6)).coerceAtLeast(dp(22))
                if (iconIv.layoutParams.height != iconH) {
                    iconIv.layoutParams = LinearLayout.LayoutParams(dp(54), iconH).apply {
                        marginEnd = dp(8)
                    }
                }

                if (showingCategories) {
                    val cat = categories[pos]
                    numTv.text = "${pos + 1}"
                    nameTv.text = cat.name
                    iconIv.visibility = View.GONE
                    iconIv.contentDescription = null
                    favTv.visibility = View.GONE
                } else {
                    val ch = channels[pos]
                    numTv.text = ch.num.toString()
                    nameTv.text = ch.name
                    favTv.visibility = if (isFavorite(mode, ch.id)) View.VISIBLE else View.GONE

                    val cleanIconUrl = ch.icon.trim().replace(" ", "%20")
                    if (piconsEnabled && cleanIconUrl.startsWith("http", ignoreCase = true)) {
                        iconIv.visibility = View.VISIBLE
                        if (iconIv.contentDescription != cleanIconUrl || iconIv.drawable == null) {
                            iconIv.contentDescription = cleanIconUrl
                            iconIv.load(cleanIconUrl, piconLoader) {
                                memoryCacheKey(cleanIconUrl)
                                diskCacheKey(cleanIconUrl)
                                crossfade(false)
                            }
                        }
                    } else {
                        iconIv.dispose()
                        iconIv.setImageDrawable(null)
                        iconIv.contentDescription = null
                        iconIv.visibility = View.INVISIBLE
                    }
                }

                if (isSelected) {
                    row.setBackgroundColor(Color.parseColor("#FFE600"))
                    numTv.setTextColor(Color.parseColor("#111111"))
                    nameTv.setTextColor(Color.parseColor("#111111"))
                    favTv.setTextColor(Color.parseColor("#111111"))
                } else {
                    row.setBackgroundColor(Color.parseColor("#222730"))
                    numTv.setTextColor(Color.parseColor("#D0D4DC"))
                    nameTv.setTextColor(Color.WHITE)
                    favTv.setTextColor(Color.parseColor("#FFE600"))
                }
                return row
            }
        }
        listView.adapter = adapter

        // Dynamic height calculation for EXACTLY 15 CHANNELS per screen
        listView.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h > 100) {
                val target = (h - dp(15)) / 15
                if (target != rowHeightPx && target > dp(22)) {
                    rowHeightPx = target
                    adapter.notifyDataSetChanged()
                }
            }
        }

        fun fetchAndShowEpg(ch: Channel) {
            val cal = Calendar.getInstance()
            val curH = cal.get(Calendar.HOUR_OF_DAY)
            val nextH = (curH + 1) % 24
            epg1Title.text = "● ${ch.name} — En direct"
            epg1Time.text = String.format("%02d:00 / %02d:00", curH, nextH)
            epg2Title.text = "● Programme suivant non disponible"
            epg2Time.text = "--:-- / --:--"

            if (!epgEnabled || mode != "LIVE" || ch.directUrl.isNotBlank()) return

            scope.launch(Dispatchers.IO) {
                try {
                    val url = "$serverUrl/player_api.php?username=$username&password=$password&action=get_short_epg&stream_id=${ch.id}&limit=2"
                    val body = http.newCall(Request.Builder().url(url).build()).execute().body?.string() ?: return@launch
                    val listings = JSONObject(body).optJSONArray("epg_listings") ?: return@launch
                    if (listings.length() > 0) {
                        val first = listings.getJSONObject(0)
                        val t1 = decodeBase64Safe(first.optString("title"))
                        val s1 = first.optString("start").substringAfter(" ").take(5)
                        val e1 = first.optString("end").substringAfter(" ").take(5)

                        var t2 = ""
                        var time2 = ""
                        if (listings.length() > 1) {
                            val second = listings.getJSONObject(1)
                            t2 = decodeBase64Safe(second.optString("title"))
                            val s2 = second.optString("start").substringAfter(" ").take(5)
                            val e2 = second.optString("end").substringAfter(" ").take(5)
                            time2 = "$s2 / $e2"
                        }
                        withContext(Dispatchers.Main) {
                            if (playingChannelId == ch.id) {
                                if (t1.isNotBlank()) {
                                    epg1Title.text = "● $t1"
                                    epg1Time.text = "$s1 / $e1"
                                    osdTitle.text = "${ch.num}. ${ch.name}  —  $t1"
                                }
                                if (t2.isNotBlank()) {
                                    epg2Title.text = "● Suivant : $t2"
                                    epg2Time.text = time2
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        fun playChannel(ch: Channel, indexInList: Int, allowToggleFullscreen: Boolean = true) {
            if (allowToggleFullscreen && playingChannelId == ch.id && !isFullscreen) {
                toggleFullscreen(true)
                return
            }
            playingChannelId = ch.id
            playingChannelIndex = indexInList
            retryCount = 0
            addToRecents(mode, ch)

            osdTitle.text = "${ch.num}. ${ch.name}"
            if (isFullscreen) showOsdTemporarily()
            fetchAndShowEpg(ch)

            val streamUrl = if (ch.directUrl.isNotBlank()) {
                ch.directUrl
            } else {
                when (mode) {
                    "MOVIE" -> "$serverUrl/movie/$username/$password/${ch.id}.${ch.ext}"
                    "SERIES" -> "$serverUrl/series/$username/$password/${ch.id}.${ch.ext}"
                    else -> "$serverUrl/live/$username/$password/${ch.id}.ts"
                }
            }
            lastStreamUrl = streamUrl
            exoPlayer?.apply {
                setMediaItem(MediaItem.fromUri(streamUrl))
                prepare()
                playWhenReady = true
            }
            adapter.notifyDataSetChanged()
        }

        zapChannelAction = { delta ->
            if (channels.isNotEmpty() && playingChannelIndex >= 0) {
                val nextIdx = (playingChannelIndex + delta + channels.size) % channels.size
                selectedListIndex = nextIdx
                listView.setSelection(nextIdx)
                playChannel(channels[nextIdx], nextIdx, allowToggleFullscreen = false)
            }
        }

        fun showCategoriesList() {
            if (categories.isEmpty()) return
            showingCategories = true
            countBadge.text = categories.size.toString()
            selectedListIndex = currentCatIndex.coerceIn(0, categories.size - 1)
            adapter.notifyDataSetChanged()
            listView.setSelection(selectedListIndex)
            listView.requestFocus()
        }
        showCategoriesInListAction = { showCategoriesList() }

        fun loadCategoryStreams(index: Int) {
            if (categories.isEmpty()) return
            val targetIdx = (index + categories.size) % categories.size
            val cat = categories[targetIdx]

            fun proceed() {
                showingCategories = false
                currentCatIndex = targetIdx

                if (cat.id == "FAV" || cat.id == "RECENTS") {
                    channels.clear()
                    channels.addAll(if (cat.id == "FAV") getFavorites(mode) else getRecents(mode))
                    countBadge.text = channels.size.toString()
                    selectedListIndex = if (channels.isNotEmpty()) 0 else -1
                    adapter.notifyDataSetChanged()
                    listView.setSelection(0)
                    listView.requestFocus()
                    return
                }

                if (mode == "M3U") {
                    channels.clear()
                    channels.addAll(m3uGroups[cat.name] ?: emptyList())
                    countBadge.text = channels.size.toString()
                    selectedListIndex = if (channels.isNotEmpty()) 0 else -1
                    adapter.notifyDataSetChanged()
                    listView.setSelection(0)
                    listView.requestFocus()
                    return
                }

                channels.clear()
                adapter.notifyDataSetChanged()

                scope.launch(Dispatchers.IO) {
                    val action = when (mode) {
                        "MOVIE" -> "get_vod_streams"
                        "SERIES" -> "get_series"
                        else -> "get_live_streams"
                    }
                    val url = "$serverUrl/player_api.php?username=$username&password=$password&action=$action&category_id=${cat.id}"
                    val list = fetchChannels(url, mode)
                    withContext(Dispatchers.Main) {
                        channels.clear()
                        channels.addAll(list)
                        countBadge.text = channels.size.toString()
                        selectedListIndex = if (channels.isNotEmpty()) 0 else -1
                        adapter.notifyDataSetChanged()
                        listView.setSelection(0)
                        listView.requestFocus()
                    }
                }
            }

            if (isAdultCategory(cat.name)) {
                requireParentalPin { proceed() }
            } else {
                proceed()
            }
        }

        openFavoritesAction = { loadCategoryStreams(0) }

        fun promptDeleteCategory(pos: Int) {
            if (pos !in categories.indices) return
            val cat = categories[pos]
            if (cat.id == "FAV" || cat.id == "RECENTS") {
                Toast.makeText(this, "Impossible de supprimer cette catégorie système", Toast.LENGTH_SHORT).show()
                return
            }
            AlertDialog.Builder(this)
                .setTitle("Supprimer la catégorie")
                .setMessage("Voulez-vous supprimer « ${cat.name} » de la liste ?")
                .setPositiveButton("Supprimer") { _, _ ->
                    hideCategory(mode, cat.id)
                    categories.removeAt(pos)
                    if (currentCatIndex >= categories.size) currentCatIndex = (categories.size - 1).coerceAtLeast(0)
                    selectedListIndex = pos.coerceAtMost((categories.size - 1).coerceAtLeast(0))
                    countBadge.text = categories.size.toString()
                    adapter.notifyDataSetChanged()
                    Toast.makeText(this, "Catégorie supprimée", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Annuler", null)
                .show()
        }

        openSearchAction = {
            val input = EditText(this).apply {
                hint = "Nom de la chaîne..."
                inputType = InputType.TYPE_CLASS_TEXT
            }
            AlertDialog.Builder(this)
                .setTitle("Recherche ($mode)")
                .setView(input)
                .setPositiveButton("Chercher") { _, _ ->
                    val q = input.text.toString().trim()
                    if (q.isNotEmpty()) {
                        showingCategories = false
                        scope.launch(Dispatchers.IO) {
                            if (allStreamsCache.isEmpty()) {
                                if (mode == "M3U") {
                                    m3uGroups.values.forEach { allStreamsCache.addAll(it) }
                                } else {
                                    val action = when (mode) {
                                        "MOVIE" -> "get_vod_streams"
                                        "SERIES" -> "get_series"
                                        else -> "get_live_streams"
                                    }
                                    val url = "$serverUrl/player_api.php?username=$username&password=$password&action=$action"
                                    allStreamsCache.addAll(fetchChannels(url, mode))
                                }
                            }
                            val results = allStreamsCache.filter { it.name.contains(q, ignoreCase = true) }
                                .mapIndexed { idx, ch -> ch.copy(num = idx + 1) }
                            withContext(Dispatchers.Main) {
                                channels.clear()
                                channels.addAll(results)
                                countBadge.text = results.size.toString()
                                selectedListIndex = if (channels.isNotEmpty()) 0 else -1
                                adapter.notifyDataSetChanged()
                                listView.setSelection(0)
                                listView.requestFocus()
                            }
                        }
                    }
                }
                .setNegativeButton("Annuler", null)
                .show()
        }

        listView.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                selectedListIndex = pos
                adapter.notifyDataSetChanged()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        listView.setOnItemClickListener { _, _, pos, _ ->
            selectedListIndex = pos
            if (showingCategories) {
                loadCategoryStreams(pos)
            } else if (pos in channels.indices) {
                adapter.notifyDataSetChanged()
                playChannel(channels[pos], pos)
            }
        }

        listView.setOnItemLongClickListener { _, _, pos, _ ->
            if (showingCategories) {
                promptDeleteCategory(pos)
                true
            } else if (pos in channels.indices) {
                val ch = channels[pos]
                val added = toggleFavorite(mode, ch)
                Toast.makeText(this, if (added) "★ Ajouté aux favoris" else "Retiré des favoris", Toast.LENGTH_SHORT).show()
                adapter.notifyDataSetChanged()
                true
            } else false
        }

        listView.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && !showingCategories) {
                    showCategoriesList()
                    return@setOnKeyListener true
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (showingCategories && selectedListIndex in categories.indices) {
                        promptDeleteCategory(selectedListIndex)
                        return@setOnKeyListener true
                    } else if (!showingCategories && selectedListIndex in channels.indices) {
                        val ch = channels[selectedListIndex]
                        val added = toggleFavorite(mode, ch)
                        Toast.makeText(this, if (added) "★ Ajouté aux favoris" else "Retiré des favoris", Toast.LENGTH_SHORT).show()
                        adapter.notifyDataSetChanged()
                        return@setOnKeyListener true
                    }
                }
            }
            false
        }

        if (mode == "M3U") {
            categories.clear()
            categories.add(Category("FAV", "★ FAVORIS"))
            categories.add(Category("RECENTS", "⏱ RÉCENTS"))
            m3uGroups.keys.forEachIndexed { idx, gName ->
                categories.add(Category("m3u_cat_$idx", gName))
            }
            if (categories.size > 2) loadCategoryStreams(2)
        } else {
            scope.launch(Dispatchers.IO) {
                val action = when (mode) {
                    "MOVIE" -> "get_vod_categories"
                    "SERIES" -> "get_series_categories"
                    else -> "get_live_categories"
                }
                val url = "$serverUrl/player_api.php?username=$username&password=$password&action=$action"
                val hidden = getHiddenCategories(mode)
                val cats = fetchCategories(url).filter { it.id !in hidden }
                withContext(Dispatchers.Main) {
                    categories.clear()
                    categories.add(Category("FAV", "★ FAVORIS"))
                    categories.add(Category("RECENTS", "⏱ RÉCENTS"))
                    categories.addAll(cats)
                    if (cats.isEmpty()) {
                        Toast.makeText(this@MainActivity, "Vérifiez vos identifiants Xtream", Toast.LENGTH_LONG).show()
                    } else {
                        loadCategoryStreams(2)
                    }
                }
            }
        }
    }

    // ==================== AUDIO & SUBTITLE SELECTOR ====================

    private fun showAudioSubtitleDialog() {
        val player = exoPlayer ?: return
        val options = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        for (group in player.currentTracks.groups) {
            if (group.type == C.TRACK_TYPE_AUDIO || group.type == C.TRACK_TYPE_TEXT) {
                val prefix = if (group.type == C.TRACK_TYPE_AUDIO) "🔊 Audio: " else "💬 Sous-titre: "
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    val lang = fmt.language ?: "Piste ${i + 1}"
                    val label = fmt.label?.let { " ($it)" } ?: ""
                    val selectedMark = if (group.isTrackSelected(i)) " ✓" else ""
                    options.add("$prefix$lang$label$selectedMark")
                    actions.add {
                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                            .build()
                        Toast.makeText(this, "Sélectionné : $prefix$lang", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        if (options.isEmpty()) {
            Toast.makeText(this, "Aucune piste audio/sous-titre supplémentaire", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Audio & Sous-titres")
            .setItems(options.toTypedArray()) { _, which -> actions[which].invoke() }
            .setNegativeButton("Fermer", null)
            .show()
    }

    // ==================== REMOTE KEYS (FULLSCREEN ZAPPING + COLOR KEYS) ====================

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (currentScreen in listOf("LIVE", "MOVIE", "SERIES", "M3U")) {
            if (isFullscreen) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                        zapChannelAction?.invoke(-1); return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                        zapChannelAction?.invoke(1); return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PROG_YELLOW -> {
                        cycleAspectAction?.invoke(); return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                        openTracksDialogAction?.invoke(); return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        toggleOsdAction?.invoke(); return true
                    }
                }
            } else {
                when (keyCode) {
                    KeyEvent.KEYCODE_PROG_RED -> { openSearchAction?.invoke(); return true }
                    KeyEvent.KEYCODE_PROG_GREEN -> { showCategoriesInListAction?.invoke(); return true }
                    KeyEvent.KEYCODE_PROG_YELLOW -> { openFavoritesAction?.invoke(); return true }
                    KeyEvent.KEYCODE_PROG_BLUE -> { showConfigScreen(); return true }
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ==================== XTREAM API & EXOPLAYER (WITH AUTO-RECONNECT) ====================

    private fun initPlayer() {
        releasePlayer()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
            .setUserAgent(USER_AGENT)

        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setAudioAttributes(audioAttributes, true)
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        bufferSpinner?.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                        if (state == Player.STATE_READY) retryCount = 0
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        bufferSpinner?.visibility = View.GONE
                        if (retryCount < 3 && lastStreamUrl.isNotBlank()) {
                            retryCount++
                            Toast.makeText(this@MainActivity, "Reconnexion au flux ($retryCount/3)...", Toast.LENGTH_SHORT).show()
                            uiHandler.postDelayed({
                                exoPlayer?.apply {
                                    setMediaItem(MediaItem.fromUri(lastStreamUrl))
                                    prepare()
                                    playWhenReady = true
                                }
                            }, 2000)
                        } else {
                            Toast.makeText(this@MainActivity, "Flux indisponible ou hors ligne", Toast.LENGTH_SHORT).show()
                        }
                    }
                })
            }

        playerView?.player = exoPlayer
    }

    private fun releasePlayer() {
        exoPlayer?.release()
        exoPlayer = null
    }

    private fun decodeBase64Safe(raw: String): String {
        return try {
            String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8).trim()
        } catch (_: Exception) {
            raw
        }
    }

    private fun fetchCategories(url: String): List<Category> {
        return try {
            val req = Request.Builder().url(url).build()
            val body = http.newCall(req).execute().body?.string() ?: return emptyList()
            val arr = JSONArray(body)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                Category(obj.optString("category_id"), obj.optString("category_name"))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun fetchChannels(url: String, mode: String): List<Channel> {
        return try {
            val req = Request.Builder().url(url).build()
            val body = http.newCall(req).execute().body?.string() ?: return emptyList()
            val arr = JSONArray(body)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val id = if (mode == "SERIES") obj.optString("series_id") else obj.optString("stream_id")
                val icon = if (mode == "SERIES") obj.optString("cover") else obj.optString("stream_icon")
                val ext = obj.optString("container_extension", "ts")
                Channel(i + 1, id, obj.optString("name"), icon, ext)
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isFullscreen) {
            exitFullscreenAction?.invoke()
        } else if (currentScreen in listOf("LIVE", "MOVIE", "SERIES", "M3U") && !showingCategories && categories.isNotEmpty()) {
            showCategoriesInListAction?.invoke()
        } else if (currentScreen != "HOME") {
            showHomeScreen()
        } else {
            super.onBackPressed()
        }
    }
}
