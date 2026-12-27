package ru.suetzume.ymremote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var rootLayout: LinearLayout
    private lateinit var statusDot: View
    private lateinit var hostLabel: TextView
    private lateinit var coverImage: ImageView
    private lateinit var coverPlaceholder: TextView
    private lateinit var titleText: TextView
    private lateinit var artistText: TextView
    private lateinit var sourceText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var posText: TextView
    private lateinit var durText: TextView
    private lateinit var playBtn: ImageButton
    private lateinit var prevBtn: ImageButton
    private lateinit var nextBtn: ImageButton
    private lateinit var muteBtn: ImageButton
    private lateinit var volumeBar: SeekBar
    private lateinit var volumeText: TextView
    private lateinit var footerText: TextView
    private lateinit var settingsBtn: ImageButton

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val actionExecutor = Executors.newSingleThreadExecutor()

    private var activeBaseUrl: String = ""
    private var activeMode: String = ""
    private var currentThumbKey: String = ""
    private var draggingVolume: Boolean = false
    private var polling = false
    private var lastVolSentMs = 0L

    private val prefs by lazy { getSharedPreferences("ym_remote_prefs", Context.MODE_PRIVATE) }

    private fun getLanUrl(): String =
        normalizeUrl(prefs.getString("lan_url", "http://192.168.0.16:3847") ?: "")

    private fun getTailscaleUrl(): String =
        normalizeUrl(prefs.getString("tailscale_url", "") ?: "")

    private fun getPin(): String =
        (prefs.getString("pin", "") ?: "").trim()

    private fun normalizeUrl(raw: String): String {
        var s = raw.trim().trimEnd('/')
        if (s.isNotEmpty() && !s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://$s"
        }
        return s
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling) return
            fetchState()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootLayout = findViewById(R.id.rootLayout)
        statusDot = findViewById(R.id.statusDot)
        hostLabel = findViewById(R.id.hostLabel)
        coverImage = findViewById(R.id.coverImage)
        coverPlaceholder = findViewById(R.id.coverPlaceholder)
        titleText = findViewById(R.id.titleText)
        artistText = findViewById(R.id.artistText)
        sourceText = findViewById(R.id.sourceText)
        progressBar = findViewById(R.id.progressBar)
        posText = findViewById(R.id.posText)
        durText = findViewById(R.id.durText)
        playBtn = findViewById(R.id.playBtn)
        prevBtn = findViewById(R.id.prevBtn)
        nextBtn = findViewById(R.id.nextBtn)
        muteBtn = findViewById(R.id.muteBtn)
        volumeBar = findViewById(R.id.volumeBar)
        volumeText = findViewById(R.id.volumeText)
        footerText = findViewById(R.id.footerText)
        settingsBtn = findViewById(R.id.settingsBtn)

        titleText.isSelected = true

        playBtn.setOnClickListener { sendAction("toggle") }
        prevBtn.setOnClickListener { sendAction("prev") }
        nextBtn.setOnClickListener { sendAction("next") }
        muteBtn.setOnClickListener { sendAction("mute") }
        settingsBtn.setOnClickListener { showSettingsDialog() }
        findViewById<LinearLayout>(R.id.statusPill).setOnClickListener { showSettingsDialog() }

        volumeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                volumeText.text = "$progress%"
                if (fromUser) {
                    val now = System.currentTimeMillis()
                    if (now - lastVolSentMs > 60) {
                        lastVolSentMs = now
                        sendAction("volume", progress)
                    }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                draggingVolume = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                draggingVolume = false
                sendAction("volume", seekBar?.progress ?: 50)
            }
        })
    }

    override fun onResume() {
        super.onResume()
        polling = true
        handler.post(pollRunnable)
    }

    override fun onPause() {
        polling = false
        handler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    private fun candidateEndpoints(): List<Pair<String, String>> {
        val list = mutableListOf<Pair<String, String>>()
        val lan = getLanUrl()
        val ts = getTailscaleUrl()
        if (activeBaseUrl.isNotEmpty()) {
            list.add(activeBaseUrl to activeMode)
        }
        if (lan.isNotEmpty() && lan != activeBaseUrl) {
            list.add(lan to "Wi-Fi")
        }
        if (ts.isNotEmpty() && ts != activeBaseUrl) {
            list.add(ts to "Tailscale")
        }
        return list
    }

    private fun fetchState() {
        executor.execute {
            val candidates = candidateEndpoints()
            var connected = false
            var lastError = "Нет адреса ПК"

            for ((baseUrl, mode) in candidates) {
                val t0 = System.currentTimeMillis()
                try {
                    val encodedKey = java.net.URLEncoder.encode(currentThumbKey, "UTF-8")
                    val url = URL("$baseUrl/api/state?thumbKey=$encodedKey")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 1600
                        readTimeout = 2000
                        requestMethod = "GET"
                        val pin = getPin()
                        if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                    }
                    val code = conn.responseCode
                    if (code == 401) {
                        lastError = "Неверный PIN-код"
                        conn.disconnect()
                        continue
                    }
                    if (code in 200..299) {
                        val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                        conn.disconnect()
                        val json = JSONObject(body)
                        val ms = System.currentTimeMillis() - t0
                        activeBaseUrl = baseUrl
                        activeMode = mode
                        connected = true
                        handler.post { renderState(json, mode, ms) }
                        break
                    } else {
                        lastError = "HTTP $code"
                        conn.disconnect()
                    }
                } catch (e: Exception) {
                    lastError = e.localizedMessage ?: "Нет связи"
                }
            }

            if (!connected) {
                activeBaseUrl = ""
                handler.post { renderOffline(lastError) }
            }
        }
    }

    private fun sendAction(action: String, value: Int? = null) {
        val baseUrl = activeBaseUrl.ifEmpty { getLanUrl().ifEmpty { getTailscaleUrl() } }
        if (baseUrl.isEmpty()) return

        actionExecutor.execute {
            try {
                val url = URL("$baseUrl/api/action")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 1800
                    readTimeout = 2200
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    val pin = getPin()
                    if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                }
                val payload = JSONObject().apply {
                    put("action", action)
                    if (value != null) put("value", value)
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(payload.toString())
                    it.flush()
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                    val json = JSONObject(body)
                    if (json.has("state")) {
                        val s = json.getJSONObject("state")
                        handler.post { applyQuickState(s) }
                    }
                }
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun applyQuickState(s: JSONObject) {
        val playing = s.optString("status") == "Playing"
        playBtn.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        muteBtn.setImageResource(if (s.optBoolean("muted")) R.drawable.ic_mute else R.drawable.ic_volume)
        if (!draggingVolume && s.has("volume")) {
            val v = s.optInt("volume", 50)
            volumeBar.progress = v
            volumeText.text = "$v%"
        }
    }

    private fun renderState(root: JSONObject, mode: String, pingMs: Long) {
        statusDot.setBackgroundResource(R.drawable.dot_online)
        val host = root.optString("host", "ПК")
        hostLabel.text = "$host · $mode"
        footerText.text = "Онлайн · ${pingMs} мс · $activeBaseUrl"

        val s = root.optJSONObject("state") ?: return
        if (s.optBoolean("found", false)) {
            titleText.text = s.optString("title", "Без названия")
            artistText.text = s.optString("artist", "Неизвестный исполнитель")
            sourceText.text = if (s.optBoolean("isYandex", false)) {
                "Яндекс.Музыка (ПК)"
            } else {
                s.optString("appId", "Медиасессия Windows")
            }
        } else {
            titleText.text = "Нет активного трека"
            artistText.text = "Откройте Яндекс.Музыку на ПК"
            sourceText.text = ""
        }

        applyQuickState(s)

        val posMs = s.optLong("positionMs", 0L)
        val durMs = s.optLong("durationMs", 0L)
        posText.text = formatMs(posMs)
        durText.text = formatMs(durMs)
        progressBar.progress = if (durMs > 0) ((posMs * 1000L) / durMs).toInt().coerceIn(0, 1000) else 0

        val thumbKey = s.optString("thumbKey", "")
        if (thumbKey.isNotEmpty() && !s.optBoolean("thumbnailUnchanged", false)) {
            currentThumbKey = thumbKey
            val dataUrl = s.optString("thumbnail", "")
            val bmp = decodeDataUrl(dataUrl)
            if (bmp != null) {
                coverImage.setImageBitmap(bmp)
                coverImage.visibility = View.VISIBLE
                coverPlaceholder.visibility = View.GONE
                applyAmbientGradient(bmp)
            } else {
                coverImage.visibility = View.GONE
                coverPlaceholder.visibility = View.VISIBLE
                rootLayout.setBackgroundColor(Color.parseColor("#0F0F12"))
            }
        }
    }

    private fun renderOffline(error: String) {
        statusDot.setBackgroundResource(R.drawable.dot_offline)
        hostLabel.text = "Нет связи"
        footerText.text = "$error · нажмите ⚙ для настройки"
    }

    private fun decodeDataUrl(dataUrl: String): Bitmap? {
        if (!dataUrl.startsWith("data:image")) return null
        val comma = dataUrl.indexOf(',')
        if (comma == -1) return null
        return try {
            val bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    private fun applyAmbientGradient(bmp: Bitmap) {
        try {
            val scaled = Bitmap.createScaledBitmap(bmp, 1, 1, true)
            val pixel = scaled.getPixel(0, 0)
            val r = (Color.red(pixel) * 0.42).toInt()
            val g = (Color.green(pixel) * 0.42).toInt()
            val b = (Color.blue(pixel) * 0.42).toInt()
            val topColor = Color.rgb(r, g, b)
            val bottomColor = Color.parseColor("#0B0B0D")
            rootLayout.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(topColor, Color.parseColor("#111116"), bottomColor)
            )
            window.statusBarColor = topColor
        } catch (_: Exception) {
        }
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format("%d:%02d", min, sec)
    }

    private fun showSettingsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 32, 56, 8)
        }

        val lanInput = EditText(this).apply {
            hint = "Wi-Fi (LAN) адрес, напр. http://192.168.0.16:3847"
            setText(getLanUrl())
        }
        val tsInput = EditText(this).apply {
            hint = "Tailscale адрес (для улицы), напр. http://100.x.x.x:3847"
            setText(getTailscaleUrl())
        }
        val pinInput = EditText(this).apply {
            hint = "PIN-код (если включён в config.json)"
            setText(getPin())
        }

        layout.addView(lanInput)
        layout.addView(tsInput)
        layout.addView(pinInput)

        AlertDialog.Builder(this)
            .setTitle("Подключение к ПК")
            .setMessage("Сначала пробуется Wi-Fi (LAN), если не найден — Tailscale.")
            .setView(layout)
            .setPositiveButton("Сохранить") { _, _ ->
                prefs.edit()
                    .putString("lan_url", normalizeUrl(lanInput.text.toString()))
                    .putString("tailscale_url", normalizeUrl(tsInput.text.toString()))
                    .putString("pin", pinInput.text.toString().trim())
                    .apply()
                activeBaseUrl = ""
                currentThumbKey = ""
                fetchState()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
