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
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.load
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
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
        .readTimeout(20, TimeUnit.SECONDS)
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
    private var selectedListIndex = -1
    private var playingChannelId = ""
    private var showingCategories = false

    // Callbacks for Back button
    private var exitFullscreenAction: (() -> Unit)? = null
    private var showCategoriesInListAction: (() -> Unit)? = null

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
            text = "12:10"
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
            Triple("TV", "TV/Radio") { openMediaScreen("LIVE") },
            Triple("MOVIE", "MOVIE") { openMediaScreen("MOVIE") },
            Triple("SERIES", "SERIES") { openMediaScreen("SERIES") },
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
            text = "Xtream IPTV"
            setTextColor(Color.parseColor("#042A2B"))
            textSize = 20f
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
            setPadding(dp(40), dp(70), dp(40), dp(30))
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
        lateinit var valEpg: TextView

        fun refreshFields() {
            valServer.text = "<   $serverSlot   >"
            valUrl.text = if (serverUrl.isEmpty()) "http://server:port" else serverUrl
            valUser.text = if (username.isEmpty()) "—" else username
            valPass.text = if (password.isEmpty()) "—" else password
            valPicons.text = if (piconsEnabled) "ON" else "OFF"
            valEpg.text = if (epgEnabled) "ON" else "OFF"
        }

        fun addFormRow(label: String, initialValue: String, onClick: () -> Unit, onLeftRight: ((Int) -> Unit)? = null): Pair<LinearLayout, TextView> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setPadding(dp(24), dp(12), dp(24), dp(12))
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
                lp.setMargins(0, dp(4), 0, dp(4))
                layoutParams = lp
            }
            val lbl = TextView(this).apply {
                text = label
                textSize = 18f
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.42f)
            }
            val valueTv = TextView(this).apply {
                text = initialValue
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.58f)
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

        val (_, tvEpg) = addFormRow("EPG", "ON", {
            epgEnabled = !epgEnabled; saveServerSlot(); refreshFields()
        }, {
            epgEnabled = !epgEnabled; saveServerSlot(); refreshFields()
        })
        valEpg = tvEpg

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

    // ==================== 3. LIVE TV / MOVIE / SERIES (15 ITEMS, BLACK BG, BIG PREVIEW, BACK->CATEGORIES) ====================

    private fun openMediaScreen(mode: String) {
        if (serverUrl.isBlank() || username.isBlank() || password.isBlank()) {
            Toast.makeText(this, "Configurez d'abord votre serveur Xtream", Toast.LENGTH_SHORT).show()
            showConfigScreen()
            return
        }
        currentScreen = mode
        isFullscreen = false
        showingCategories = false
        rootContainer.removeAllViews()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
        }

        // LEFT PANEL (55%): Black Background, exactly 15 rows visible
        val leftPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.55f)
        }

        val groupHeader = TextView(this).apply {
            text = "<Group [1/1]> Chargement..."
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(Color.parseColor("#111111"))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            isClickable = true
        }
        leftPanel.addView(groupHeader)

        var rowHeightPx = dp(40)
        val listView = ListView(this).apply {
            setBackgroundColor(Color.BLACK)
            divider = ColorDrawable(Color.parseColor("#2A2A2A"))
            dividerHeight = dp(1)
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        leftPanel.addView(listView)

        // Vertical divider between left & right panels
        val vDivider = View(this).apply {
            setBackgroundColor(Color.parseColor("#2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT)
        }

        // RIGHT PANEL (45%): Black Background + Larger Preview Screen
        val rightPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.45f)
        }

        val statusBar = createStatusBar()
        rightPanel.addView(statusBar)

        // Larger Preview Screen matching the red box
        val previewFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                setStroke(dp(2), Color.parseColor("#888888"))
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.62f)
            lp.setMargins(dp(8), dp(2), dp(8), dp(8))
            layoutParams = lp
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

        val activeTitleTv = TextView(this).apply {
            text = "Sélectionnez une chaîne"
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(4), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.38f)
        }
        rightPanel.addView(activeTitleTv)

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            setOnClickListener { showConfigScreen() }
        }
        val dot = TextView(this).apply {
            text = "● "
            setTextColor(Color.parseColor("#22D43B"))
            textSize = 18f
        }
        val cfgTxt = TextView(this).apply {
            text = "Configuration"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        }
        footer.addView(dot)
        footer.addView(cfgTxt)
        rightPanel.addView(footer)

        root.addView(leftPanel)
        root.addView(vDivider)
        root.addView(rightPanel)
        rootContainer.addView(root)

        initPlayer()

        fun toggleFullscreen(enable: Boolean) {
            isFullscreen = enable
            if (enable) {
                leftPanel.visibility = View.GONE
                vDivider.visibility = View.GONE
                rightPanel.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT
                )
                statusBar.visibility = View.GONE
                activeTitleTv.visibility = View.GONE
                footer.visibility = View.GONE
                previewFrame.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT
                )
                playerView?.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            } else {
                leftPanel.visibility = View.VISIBLE
                vDivider.visibility = View.VISIBLE
                rightPanel.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.45f)
                statusBar.visibility = View.VISIBLE
                activeTitleTv.visibility = View.VISIBLE
                footer.visibility = View.VISIBLE
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.62f)
                lp.setMargins(dp(8), dp(2), dp(8), dp(8))
                previewFrame.layoutParams = lp
                playerView?.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                listView.requestFocus()
            }
        }
        exitFullscreenAction = { toggleFullscreen(false) }

        previewFrame.setOnClickListener { toggleFullscreen(!isFullscreen) }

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
                        textSize = 17f
                        typeface = Typeface.DEFAULT_BOLD
                        layoutParams = LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.WRAP_CONTENT)
                    })
                    addView(ImageView(this@MainActivity).apply {
                        tag = "icon"
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        layoutParams = LinearLayout.LayoutParams(dp(58), dp(32)).apply { marginEnd = dp(10) }
                    })
                    addView(TextView(this@MainActivity).apply {
                        tag = "play"
                        text = "▶ "
                        textSize = 15f
                        setTextColor(Color.parseColor("#FF1744"))
                        visibility = View.GONE
                    })
                    addView(TextView(this@MainActivity).apply {
                        tag = "name"
                        textSize = 17f
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                }

                // Force exact height so 15 items fit on screen
                row.layoutParams = AbsListView.LayoutParams(AbsListView.LayoutParams.MATCH_PARENT, rowHeightPx)

                val isSelected = (pos == selectedListIndex)
                val numTv = row.findViewWithTag<TextView>("num")
                val iconIv = row.findViewWithTag<ImageView>("icon")
                val playTv = row.findViewWithTag<TextView>("play")
                val nameTv = row.findViewWithTag<TextView>("name")

                // Resize icon height dynamically to fit row nicely
                iconIv.layoutParams = LinearLayout.LayoutParams(dp(60), (rowHeightPx - dp(6)).coerceAtLeast(dp(24))).apply {
                    marginEnd = dp(10)
                }

                if (showingCategories) {
                    val cat = categories[pos]
                    numTv.text = "${pos + 1}"
                    nameTv.text = cat.name
                    iconIv.visibility = View.GONE
                    playTv.visibility = View.GONE
                } else {
                    val ch = channels[pos]
                    numTv.text = ch.num.toString()
                    nameTv.text = ch.name
                    playTv.visibility = if (ch.id == playingChannelId) View.VISIBLE else View.GONE

                    if (piconsEnabled && ch.icon.isNotBlank()) {
                        iconIv.visibility = View.VISIBLE
                        iconIv.load(ch.icon) { crossfade(false) }
                    } else {
                        iconIv.visibility = View.GONE
                    }
                }

                if (isSelected) {
                    row.background = GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(Color.parseColor("#18C900"), Color.parseColor("#00BFE8"))
                    )
                    numTv.setTextColor(Color.BLACK)
                    nameTv.setTextColor(Color.BLACK)
                } else {
                    row.background = ColorDrawable(Color.BLACK)
                    numTv.setTextColor(Color.parseColor("#BBBBBB"))
                    nameTv.setTextColor(Color.WHITE)
                }
                return row
            }
        }
        listView.adapter = adapter

        // Calculate exact row height for 15 visible channels once ListView is laid out
        listView.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h > 100) {
                val target = (h - dp(15)) / 15
                if (target != rowHeightPx && target > dp(24)) {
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
            activeTitleTv.text = ch.name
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
            groupHeader.text = "CATEGORIES [${categories.size}]"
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
            groupHeader.text = "<Group [${currentCatIndex + 1}/${categories.size}]>  ${cat.name}"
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
                    selectedListIndex = if (channels.isNotEmpty()) 0 else -1
                    adapter.notifyDataSetChanged()
                    listView.setSelection(0)
                    listView.requestFocus()
                }
            }
        }

        groupHeader.setOnClickListener {
            if (showingCategories) loadCategoryStreams(currentCatIndex)
            else showCategoriesList()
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
            } else {
                adapter.notifyDataSetChanged()
                playChannel(channels[pos])
            }
        }

        listView.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && !showingCategories) {
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    loadCategoryStreams(currentCatIndex - 1)
                    return@setOnKeyListener true
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    loadCategoryStreams(currentCatIndex + 1)
                    return@setOnKeyListener true
                }
            }
            false
        }

        // Load Categories
        scope.launch(Dispatchers.IO) {
            val action = when (mode) {
                "MOVIE" -> "get_vod_categories"
                "SERIES" -> "get_series_categories"
                else -> "get_live_categories"
            }
            val url = "$serverUrl/player_api.php?username=$username&password=$password&action=$action"
            val cats = fetchCategories(url)
            withContext(Dispatchers.Main) {
                categories.clear()
                categories.addAll(cats)
                if (categories.isEmpty()) {
                    groupHeader.text = "Erreur connexion serveur"
                    Toast.makeText(this@MainActivity, "Vérifiez vos identifiants Xtream", Toast.LENGTH_LONG).show()
                } else {
                    loadCategoryStreams(0)
                }
            }
        }
    }

    // ==================== XTREAM API & EXOPLAYER ====================

    private fun initPlayer() {
        releasePlayer()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
            .setUserAgent("IPTVSmartersPlayer")

        exoPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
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
