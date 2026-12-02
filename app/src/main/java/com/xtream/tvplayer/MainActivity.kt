package com.xtream.tvplayer

import android.app.AlertDialog
import android.content.Context
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.*
import android.widget.*
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.dispose
import coil.load
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit

data class Category(val id: String, val name: String)
data class Channel(val num: Int, val id: String, val name: String, val icon: String, val ext: String = "ts")

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private val scope = MainScope()
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private lateinit var rootContainer: FrameLayout
    private var exoPlayer: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private var isFullscreen = false
    private var currentScreen = "HOME" // HOME, CONFIG, LIVE, MOVIE, SERIES

    // Server config state
    private var serverSlot = 1
    private var serverUrl = ""
    private var username = ""
    private var password = ""
    private var piconsEnabled = true
    private var epgEnabled = true

    // Live / VOD Data
    private var categories = mutableListOf<Category>()
    private var currentCatIndex = 0
    private var channels = mutableListOf<Channel>()
    private var allStreamsCache = mutableListOf<Channel>()
    private var selectedListIndex = -1
    private var playingChannelId = ""
    private var showingCategories = false

    // Callbacks
    private var exitFullscreenAction: (() -> Unit)? = null
    private var showCategoriesInListAction: (() -> Unit)? = null
    private var openSearchAction: (() -> Unit)? = null
    private var openFavoritesAction: (() -> Unit)? = null

    // Clock handler
    private val clockHandler = Handler(Looper.getMainLooper())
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
            clockHandler.postDelayed(this, 10000)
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

        loadServerSlot(1)
        rootContainer = FrameLayout(this)
        setContentView(rootContainer)
        showHomeScreen()
        clockHandler.post(clockRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        clockHandler.removeCallbacks(clockRunnable)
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
    }

    private fun saveServerSlot() {
        val prefs = getSharedPreferences("xtream_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("url_$serverSlot", serverUrl.trim().trimEnd('/'))
            .putString("user_$serverSlot", username.trim())
            .putString("pass_$serverSlot", password.trim())
            .putBoolean("picons_$serverSlot", piconsEnabled)
            .putBoolean("epg_$serverSlot", epgEnabled)
            .apply()
    }

    // ==================== FAVORITES & HIDDEN CATEGORIES ====================

    private fun getFavorites(mode: String): MutableList<Channel> {
        val prefs = getSharedPreferences("xtream_favs", Context.MODE_PRIVATE)
        val raw = prefs.getString("fav_$mode", "[]") ?: "[]"
        val list = mutableListOf<Channel>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(Channel(i + 1, o.optString("id"), o.optString("name"), o.optString("icon"), o.optString("ext", "ts")))
            }
        } catch (_: Exception) {}
        return list
    }

    private fun saveFavorites(mode: String, list: List<Channel>) {
        val arr = JSONArray()
        list.forEach { ch ->
            arr.put(JSONObject().apply {
                put("id", ch.id)
                put("name", ch.name)
                put("icon", ch.icon)
                put("ext", ch.ext)
            })
        }
        getSharedPreferences("xtream_favs", Context.MODE_PRIVATE)
            .edit().putString("fav_$mode", arr.toString()).apply()
    }

    private fun isFavorite(mode: String, id: String): Boolean {
        return getFavorites(mode).any { it.id == id }
    }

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
        saveFavorites(mode, list)
        return added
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

    // ==================== CUSTOM BACKGROUNDS & ICONS ====================

    private fun createStreakBackground(): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            paint.shader = LinearGradient(0f, 0f, w, h,
                intArrayOf(Color.parseColor("#0B0F1A"), Color.parseColor("#070B2B"), Color.parseColor("#0A1045")),
                null, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, w, h, paint)

            paint.shader = LinearGradient(0f, h * 0.2f, w, h * 0.9f,
                intArrayOf(Color.TRANSPARENT, Color.argb(140, 20, 45, 255), Color.argb(180, 40, 20, 220), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP)
            val path = Path().apply {
                moveTo(0f, h * 0.35f)
                lineTo(w * 0.9f, h)
                lineTo(w, h)
                lineTo(w, h * 0.55f)
                lineTo(w * 0.25f, 0f)
                lineTo(0f, 0f)
                close()
            }
            canvas.drawPath(path, paint)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    private fun createStatusBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(dp(8), dp(4), dp(12), dp(4))
        }
        val weather = TextView(this).apply {
            text = "☀ 16 °C  "
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
        }
        dateTextView = TextView(this).apply {
            text = "Mercredi\n02/12/2026"
            setTextColor(Color.parseColor("#E0E6FF"))
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(8), 0)
        }
        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#D4C830"))
            layoutParams = LinearLayout.LayoutParams(dp(3), dp(26))
        }
        clockTextView = TextView(this).apply {
            text = "14:39"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, 0, 0)
        }
        bar.addView(weather)
        bar.addView(dateTextView)
        bar.addView(divider)
        bar.addView(clockTextView)
        clockHandler.post(clockRunnable)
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
                    val holeP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#3A4754") }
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

        val layout = FrameLayout(this).apply { background = createStreakBackground() }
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
                    cornerRadius = dp(4).toFloat()
                    if (focused) {
                        colors = intArrayOf(Color.parseColor("#00F0D0"), Color.parseColor("#00B8D4"))
                        setStroke(dp(3), Color.parseColor("#80FFF5"))
                    } else {
                        setColor(Color.argb(170, 55, 70, 82))
                        setStroke(dp(1), Color.argb(150, 200, 220, 235))
                    }
                }
                box.background = bg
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

        val root = FrameLayout(this).apply { background = createStreakBackground() }

        val topBar = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(56), Gravity.TOP
            )
        }
        val titleTab = TextView(this).apply {
            text = "FLIXTRA TV — Configuration"
            setTextColor(Color.parseColor("#042A2B"))
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1CE89B"))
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
            setPadding(dp(40), dp(64), dp(40), dp(24))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val formCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.72f)
        }

        lateinit var valServer: TextView
        lateinit var valUrl: TextView
        lateinit var valUser: TextView
        lateinit var valPass: TextView
        lateinit var valPicons: TextView

        fun refreshFields() {
            valServer.text = "<   $serverSlot   >"
            valUrl.text = if (serverUrl.isEmpty()) "http://server:port" else serverUrl
            valUser.text = if (username.isEmpty()) "—" else username
            valPass.text = if (password.isEmpty()) "—" else password
            valPicons.text = if (piconsEnabled) "ON" else "OFF"
        }

        fun addFormRow(label: String, initialValue: String, onClick: () -> Unit, onLeftRight: ((Int) -> Unit)? = null): Pair<LinearLayout, TextView> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setPadding(dp(24), dp(10), dp(24), dp(10))
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46))
                lp.setMargins(0, dp(4), 0, dp(4))
                layoutParams = lp
            }
            val lbl = TextView(this).apply {
                text = label
                textSize = 17f
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.44f)
            }
            val valueTv = TextView(this).apply {
                text = initialValue
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.56f)
            }
            row.addView(lbl)
            row.addView(valueTv)

            fun styleRow(focused: Boolean) {
                if (focused) {
                    row.background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(Color.parseColor("#9CF2FF"), Color.parseColor("#54D2FF"))
                    ).apply {
                        cornerRadius = dp(10).toFloat()
                        setStroke(dp(2), Color.WHITE)
                    }
                    lbl.setTextColor(Color.parseColor("#0B2433"))
                    valueTv.setTextColor(Color.parseColor("#0B2433"))
                } else {
                    row.background = ColorDrawable(Color.argb(40, 255, 255, 255))
                    lbl.setTextColor(Color.parseColor("#D8E6FF"))
                    valueTv.setTextColor(Color.WHITE)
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

        fun promptInput(title: String, current: String, isPassword: Boolean = false, onSave: (String) -> Unit) {
            val input = EditText(this).apply {
                setText(current)
                inputType = if (isPassword) InputType.TYPE_CLASS_TEXT else InputType.TYPE_TEXT_VARIATION_URI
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

        val (rowServer, tvS) = addFormRow("Server", "<   $serverSlot   >", {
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
            promptInput("Mot de passe", password, true) { password = it }
        })
        valPass = tvPass

        val (_, tvPic) = addFormRow("Picons", "ON", {
            piconsEnabled = !piconsEnabled; saveServerSlot(); refreshFields()
        }, {
            piconsEnabled = !piconsEnabled; saveServerSlot(); refreshFields()
        })
        valPicons = tvPic

        addFormRow("Catégories masquées", "Restaurer tout", {
            restoreAllHiddenCategories()
        })

        addFormRow("Login", "Appuyez OK", {
            saveServerSlot()
            if (serverUrl.isBlank() || username.isBlank() || password.isBlank()) {
                Toast.makeText(this, "Veuillez remplir URL, User name et Mot de passe", Toast.LENGTH_LONG).show()
            } else {
                openMediaScreen("LIVE")
            }
        })

        refreshFields()

        val gearBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.28f)
            addView(createVectorIconView("GEAR", 150).apply {
                alpha = 0.7f
                layoutParams = FrameLayout.LayoutParams(dp(150), dp(150), Gravity.CENTER)
            })
        }

        content.addView(formCol)
        content.addView(gearBox)
        root.addView(content)
        rootContainer.addView(root)
        rowServer.requestFocus()
    }

    // ==================== 3. FLIXTRA TV INTERFACE ====================

    private fun openMediaScreen(mode: String) {
        if (serverUrl.isBlank() || username.isBlank() || password.isBlank()) {
            Toast.makeText(this, "Configurez d'abord votre serveur Xtream", Toast.LENGTH_SHORT).show()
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
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#0B1648"), Color.parseColor("#102878"), Color.parseColor("#0C1D60"))
            )
        }

        // ---------- TOP HEADER BAR ----------
        val topHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0A1542"))
            setPadding(dp(12), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        }

        val logoBadge = TextView(this).apply {
            text = "  FLIXTRA TV  "
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1D5BFF"))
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
                setColor(Color.parseColor("#1B368A"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#3B64D4"))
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
                setTextColor(if (isActive) Color.WHITE else Color.parseColor("#B8C8F0"))
                setPadding(dp(10), dp(5), dp(10), dp(5))
                isClickable = true
                if (isActive) {
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#1A5CFF"))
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

        addNavTab("TV EN DIRECT", mode == "LIVE") { if (mode != "LIVE") openMediaScreen("LIVE") }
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
                setTextColor(Color.parseColor("#DCE6FF"))
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
            }
            pill.addView(dot)
            pill.addView(tv)
            topHeader.addView(pill)
        }

        addColorPill("#E53935", "Trier / Recherche") { openSearchAction?.invoke() }
        addColorPill("#43A047", "Catégories") { showCategoriesInListAction?.invoke() }
        addColorPill("#FDD835", "Favoris") { openFavoritesAction?.invoke() }
        addColorPill("#1E88E5", "Menu / Listes") { showConfigScreen() }

        val directBadge = TextView(this).apply {
            text = "● Direct"
            setTextColor(Color.parseColor("#44E878"))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#12245E"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#2A4496"))
            }
            setPadding(dp(8), dp(3), dp(8), dp(3))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
        }
        topHeader.addView(directBadge)

        clockTextView = TextView(this).apply {
            text = "14:39"
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
        }
        topHeader.addView(clockTextView)
        clockHandler.post(clockRunnable)

        outerRoot.addView(topHeader)

        // ---------- MAIN SPLIT BODY ----------
        val mainSplit = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(4), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        var rowHeightPx = dp(54)
        val listView = ListView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            divider = ColorDrawable(Color.TRANSPARENT)
            dividerHeight = dp(4)
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.44f).apply {
                marginEnd = dp(10)
            }
        }
        mainSplit.addView(listView)

        val rightPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.56f)
        }

        val previewFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                setStroke(dp(1), Color.parseColor("#2C4CB8"))
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.63f).apply {
                bottomMargin = dp(8)
            }
            isClickable = true
        }

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        previewFrame.addView(playerView)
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
                    setColor(Color.parseColor("#0D1E5E"))
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(1), Color.parseColor("#2847B2"))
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
                text = "● Programme non disponible"
                setTextColor(Color.parseColor("#DCE6FF"))
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val timeTv = TextView(this).apply {
                text = "--:-- / --:--"
                setTextColor(Color.parseColor("#A5B8E8"))
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
            }
            topRow.addView(titleTv)
            topRow.addView(timeTv)
            card.addView(topRow)

            if (hasProgress) {
                val barBg = FrameLayout(this).apply {
                    setBackgroundColor(Color.parseColor("#1D337A"))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(4)).apply {
                        topMargin = dp(5)
                    }
                }
                val barFill = View(this).apply {
                    setBackgroundColor(Color.parseColor("#3AA0FF"))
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

        epg3Title.text = "● ◄ Catégories   |   ► Favoris ★"
        epg4Title.text = "● Dans Catégories : ► Supprimer une catégorie"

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
                playerView?.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            } else {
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

        previewFrame.setOnClickListener { toggleFullscreen(!isFullscreen) }

        // ---------- 10-CHANNEL ADAPTER ----------
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = if (showingCategories) categories.size else channels.size
            override fun getItem(pos: Int): Any = if (showingCategories) categories[pos] else channels[pos]
            override fun getItemId(pos: Int): Long = pos.toLong()
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup?): View {
                val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(2), dp(10), dp(2))

                    addView(TextView(this@MainActivity).apply {
                        tag = "num"
                        textSize = 19f
                        typeface = Typeface.DEFAULT_BOLD
                        layoutParams = LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.WRAP_CONTENT)
                    })
                    addView(ImageView(this@MainActivity).apply {
                        tag = "icon"
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        layoutParams = LinearLayout.LayoutParams(dp(76), dp(40)).apply { marginEnd = dp(10) }
                    })
                    addView(TextView(this@MainActivity).apply {
                        tag = "name"
                        textSize = 21f
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    addView(TextView(this@MainActivity).apply {
                        tag = "fav"
                        text = " ★"
                        textSize = 19f
                        setTextColor(Color.parseColor("#FFD600"))
                        visibility = View.GONE
                    })
                }

                row.layoutParams = AbsListView.LayoutParams(AbsListView.LayoutParams.MATCH_PARENT, rowHeightPx)

                val isSelected = (pos == selectedListIndex)
                val numTv = row.findViewWithTag<TextView>("num")
                val iconIv = row.findViewWithTag<ImageView>("icon")
                val nameTv = row.findViewWithTag<TextView>("name")
                val favTv = row.findViewWithTag<TextView>("fav")

                iconIv.dispose()
                iconIv.setImageDrawable(null)

                val iconH = (rowHeightPx - dp(6)).coerceAtLeast(dp(34))
                iconIv.layoutParams = LinearLayout.LayoutParams(dp(76), iconH).apply {
                    marginEnd = dp(10)
                }

                if (showingCategories) {
                    val cat = categories[pos]
                    numTv.text = "${pos + 1}"
                    nameTv.text = cat.name
                    iconIv.visibility = View.GONE
                    favTv.visibility = View.GONE
                } else {
                    val ch = channels[pos]
                    numTv.text = ch.num.toString()
                    nameTv.text = ch.name
                    favTv.visibility = if (isFavorite(mode, ch.id)) View.VISIBLE else View.GONE

                    if (piconsEnabled && ch.icon.isNotBlank()) {
                        iconIv.visibility = View.VISIBLE
                        iconIv.load(ch.icon) {
                            crossfade(false)
                            placeholder(ColorDrawable(Color.TRANSPARENT))
                            error(ColorDrawable(Color.TRANSPARENT))
                            fallback(ColorDrawable(Color.TRANSPARENT))
                        }
                    } else {
                        iconIv.visibility = View.INVISIBLE
                    }
                }

                if (isSelected) {
                    row.background = GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(Color.parseColor("#C2CDD8"), Color.parseColor("#E3EBF2"))
                    ).apply {
                        cornerRadius = dp(6).toFloat()
                        setStroke(dp(1), Color.WHITE)
                    }
                    numTv.setTextColor(Color.parseColor("#0D1528"))
                    nameTv.setTextColor(Color.parseColor("#0D1528"))
                } else {
                    row.background = GradientDrawable().apply {
                        setColor(Color.parseColor("#102266"))
                        cornerRadius = dp(6).toFloat()
                        setStroke(dp(1), Color.parseColor("#2A4AB8"))
                    }
                    numTv.setTextColor(Color.parseColor("#B5C8F5"))
                    nameTv.setTextColor(Color.WHITE)
                }
                return row
            }
        }
        listView.adapter = adapter

        listView.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h > 100) {
                val target = (h - dp(40)) / 10
                if (target != rowHeightPx && target > dp(32)) {
                    rowHeightPx = target
                    adapter.notifyDataSetChanged()
                }
            }
        }

        fun playChannel(ch: Channel) {
            if (playingChannelId == ch.id && !isFullscreen) {
                toggleFullscreen(true)
                return
            }
            playingChannelId = ch.id

            val cal = Calendar.getInstance()
            val curH = cal.get(Calendar.HOUR_OF_DAY)
            val nextH = (curH + 1) % 24
            val nextH2 = (curH + 2) % 24
            epg1Title.text = "● ${ch.name} — Diffusion en direct"
            epg1Time.text = String.format("%02d:00 / %02d:00", curH, nextH)
            epg2Title.text = "● Suite des programmes sur ${ch.name}"
            epg2Time.text = String.format("%02d:00 / %02d:00", nextH, nextH2)

            val streamUrl = when (mode) {
                "MOVIE" -> "$serverUrl/movie/$username/$password/${ch.id}.${ch.ext}"
                "SERIES" -> "$serverUrl/series/$username/$password/${ch.id}.${ch.ext}"
                else -> "$serverUrl/live/$username/$password/${ch.id}.ts"
            }
            exoPlayer?.apply {
                setMediaItem(MediaItem.fromUri(streamUrl))
                prepare()
                playWhenReady = true
            }
            adapter.notifyDataSetChanged()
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
            showingCategories = false
            currentCatIndex = (index + categories.size) % categories.size
            val cat = categories[currentCatIndex]

            if (cat.id == "FAV") {
                channels.clear()
                channels.addAll(getFavorites(mode))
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

        openFavoritesAction = { loadCategoryStreams(0) }

        fun promptDeleteCategory(pos: Int) {
            if (pos !in categories.indices) return
            val cat = categories[pos]
            if (cat.id == "FAV") {
                Toast.makeText(this, "Impossible de supprimer les Favoris", Toast.LENGTH_SHORT).show()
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
                                val action = when (mode) {
                                    "MOVIE" -> "get_vod_streams"
                                    "SERIES" -> "get_series"
                                    else -> "get_live_streams"
                                }
                                val url = "$serverUrl/player_api.php?username=$username&password=$password&action=$action"
                                allStreamsCache.addAll(fetchChannels(url, mode))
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
                playChannel(channels[pos])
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
                categories.addAll(cats)
                if (cats.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Vérifiez vos identifiants Xtream", Toast.LENGTH_LONG).show()
                } else {
                    loadCategoryStreams(1)
                }
            }
        }
    }

    // ==================== REMOTE COLOR KEYS ====================

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (currentScreen in listOf("LIVE", "MOVIE", "SERIES") && !isFullscreen) {
            when (keyCode) {
                KeyEvent.KEYCODE_PROG_RED -> { openSearchAction?.invoke(); return true }
                KeyEvent.KEYCODE_PROG_GREEN -> { showCategoriesInListAction?.invoke(); return true }
                KeyEvent.KEYCODE_PROG_YELLOW -> { openFavoritesAction?.invoke(); return true }
                KeyEvent.KEYCODE_PROG_BLUE -> { showConfigScreen(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ==================== XTREAM API & EXOPLAYER (AUDIO FIX INCLUDED) ====================

    private fun initPlayer() {
        releasePlayer()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
            .setUserAgent("IPTVSmartersPlayer")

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

        exoPlayer?.trackSelectionParameters = exoPlayer!!.trackSelectionParameters
            .buildUpon()
            .setExceedAudioConstraintsIfNecessary(true)
            .build()

        playerView?.player = exoPlayer
    }

    private fun releasePlayer() {
        exoPlayer?.release()
        exoPlayer = null
    }

    private fun fetchCategories(url: String): List<Category> {
        return try {
            val req = Request.Builder().url(url).header("User-Agent", "IPTVSmartersPlayer").build()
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
            val req = Request.Builder().url(url).header("User-Agent", "IPTVSmartersPlayer").build()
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
        } else if (currentScreen in listOf("LIVE", "MOVIE", "SERIES") && !showingCategories && categories.isNotEmpty()) {
            showCategoriesInListAction?.invoke()
        } else if (currentScreen != "HOME") {
            showHomeScreen()
        } else {
            super.onBackPressed()
        }
    }
}
