package ru.suetzume.ymremote

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    companion object {
        private const val CHANNEL_ID = "ym_remote_playback"
        private const val NOTIF_ID = 1001
        private const val REQ_POST_NOTIF = 42
    }

    private lateinit var rootLayout: LinearLayout
    private lateinit var statusDot: View
    private lateinit var hostLabel: TextView
    private lateinit var coverImage: ImageView
    private lateinit var coverPlaceholder: TextView
    private lateinit var titleText: TextView
    private lateinit var artistText: TextView
    private lateinit var sourceText: TextView
    private lateinit var progressSeekBar: SeekBar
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
    private val pollExecutor = Executors.newSingleThreadExecutor()
    private val actionExecutor = Executors.newSingleThreadExecutor()
    private val sseRunning = AtomicBoolean(false)
    private var sseThread: Thread? = null
    private var sseConn: HttpURLConnection? = null
    private var sseActive = false

    private var activeBaseUrl: String = ""
    private var activeMode: String = ""
    private var currentThumbKey: String = ""
    private var currentCoverBitmap: Bitmap? = null
    private var currentDurationMs: Long = 0L
    private var currentTitle: String = ""
    private var currentArtist: String = ""
    private var currentPlaying: Boolean = false
    private var draggingVolume: Boolean = false
    private var draggingSeek: Boolean = false
    private var polling = false
    private var lastVolSentMs = 0L

    private val prefs by lazy { getSharedPreferences("ym_remote_prefs", Context.MODE_PRIVATE) }

    private fun getLanUrl(): String =
        normalizeUrl(prefs.getString("lan_url", "http://192.168.0.16:3847") ?: "")

    private fun getRemoteUrl(): String {
        val current = prefs.getString("remote_url", "") ?: ""
        val legacy = prefs.getString("tailscale_url", "") ?: ""
        return normalizeUrl(current.ifEmpty { legacy })
    }

    private fun getPin(): String =
        (prefs.getString("pin", "") ?: "").trim()

    private fun normalizeUrl(raw: String): String {
        var s = raw.trim().trimEnd('/')
        if (s.isNotEmpty() && !s.startsWith("http://") && !s.startsWith("https://")) {
            s = if (s.contains("trycloudflare.com") || s.contains("ngrok")) "https://$s" else "http://$s"
        }
        return s
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling) return
            if (!sseActive) {
                fetchState()
            }
            handler.postDelayed(this, 1800)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        createNotificationChannel()
        requestNotificationPermissionIfNeeded()

        rootLayout = findViewById(R.id.rootLayout)
        statusDot = findViewById(R.id.statusDot)
        hostLabel = findViewById(R.id.hostLabel)
        coverImage = findViewById(R.id.coverImage)
        coverPlaceholder = findViewById(R.id.coverPlaceholder)
        titleText = findViewById(R.id.titleText)
        artistText = findViewById(R.id.artistText)
        sourceText = findViewById(R.id.sourceText)
        progressSeekBar = findViewById(R.id.progressSeekBar)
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

        progressSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && currentDurationMs > 0) {
                    val targetMs = (progress.toLong() * currentDurationMs) / 1000L
                    posText.text = formatMs(targetMs)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                draggingSeek = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                draggingSeek = false
                if (currentDurationMs > 0) {
                    val progress = seekBar?.progress ?: 0
                    val targetMs = (progress.toLong() * currentDurationMs) / 1000L
                    sendAction("seek", targetMs)
                }
            }
        })

        volumeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                volumeText.text = "$progress%"
                if (fromUser) {
                    val now = System.currentTimeMillis()
                    if (now - lastVolSentMs > 60) {
                        lastVolSentMs = now
                        sendAction("volume", progress.toLong())
                    }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                draggingVolume = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                draggingVolume = false
                sendAction("volume", (seekBar?.progress ?: 50).toLong())
            }
        })
    }

    override fun onResume() {
        super.onResume()
        polling = true
        handler.post(pollRunnable)
        startSseLoop()
    }

    override fun onPause() {
        polling = false
        handler.removeCallbacks(pollRunnable)
        stopSseLoop()
        super.onPause()
    }

    private fun modeLabelFor(url: String, defaultLabel: String): String {
        return when {
            url.contains("trycloudflare.com") -> "SIM-интернет"
            url.contains("://100.") -> "Tailscale"
            url.startsWith("https://") -> "Интернет"
            else -> defaultLabel
        }
    }

    private fun candidateEndpoints(): List<Pair<String, String>> {
        val list = mutableListOf<Pair<String, String>>()
        val lan = getLanUrl()
        val remote = getRemoteUrl()
        if (activeBaseUrl.isNotEmpty()) {
            list.add(activeBaseUrl to activeMode)
        }
        if (lan.isNotEmpty() && lan != activeBaseUrl) {
            list.add(lan to modeLabelFor(lan, "Wi-Fi"))
        }
        if (remote.isNotEmpty() && remote != activeBaseUrl) {
            list.add(remote to modeLabelFor(remote, "SIM-интернет"))
        }
        return list
    }

    private fun startSseLoop() {
        if (sseRunning.getAndSet(true)) return
        sseThread = Thread {
            while (sseRunning.get()) {
                val baseUrl = activeBaseUrl
                if (baseUrl.isEmpty()) {
                    sseActive = false
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                    continue
                }

                try {
                    val url = URL("$baseUrl/api/events")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 3000
                        readTimeout = 25000
                        requestMethod = "GET"
                        setRequestProperty("Accept", "text/event-stream")
                        val pin = getPin()
                        if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                    }
                    sseConn = conn
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        sseActive = false
                        conn.disconnect()
                        Thread.sleep(2000)
                        continue
                    }

                    sseActive = true
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (sseRunning.get()) {
                            line = reader.readLine() ?: break
                            if (line.startsWith("data:")) {
                                val raw = line.substring(5).trim()
                                if (raw.startsWith("{")) {
                                    try {
                                        val json = JSONObject(raw)
                                        handler.post { renderState(json, activeMode, 0L, true) }
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    sseActive = false
                    try { sseConn?.disconnect() } catch (_: Exception) {}
                    sseConn = null
                }

                if (sseRunning.get()) {
                    try { Thread.sleep(1800) } catch (_: InterruptedException) { break }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun stopSseLoop() {
        sseRunning.set(false)
        sseActive = false
        try { sseConn?.disconnect() } catch (_: Exception) {}
        sseThread?.interrupt()
        sseThread = null
    }

    private fun fetchState() {
        pollExecutor.execute {
            val candidates = candidateEndpoints()
            var connected = false
            var lastError = "Нет адреса ПК"

            for ((baseUrl, mode) in candidates) {
                val t0 = System.currentTimeMillis()
                try {
                    val encodedKey = java.net.URLEncoder.encode(currentThumbKey, "UTF-8")
                    val url = URL("$baseUrl/api/state?thumbKey=$encodedKey")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 2000
                        readTimeout = 2500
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
                        val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                        conn.disconnect()
                        val json = JSONObject(body)
                        val ms = System.currentTimeMillis() - t0
                        activeBaseUrl = baseUrl
                        activeMode = mode
                        prefs.edit().putString("active_url", baseUrl).apply()
                        connected = true
                        handler.post { renderState(json, mode, ms, false) }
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

    private fun sendAction(action: String, value: Long? = null) {
        val baseUrl = activeBaseUrl.ifEmpty { getLanUrl().ifEmpty { getRemoteUrl() } }
        if (baseUrl.isEmpty()) return

        actionExecutor.execute {
            try {
                val url = URL("$baseUrl/api/action")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 2200
                    readTimeout = 2800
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
                    val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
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
        currentPlaying = s.optString("status") == "Playing"
        playBtn.setImageResource(if (currentPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        muteBtn.setImageResource(if (s.optBoolean("muted")) R.drawable.ic_mute else R.drawable.ic_volume)
        if (!draggingVolume && s.has("volume")) {
            val v = s.optInt("volume", 50)
            volumeBar.progress = v
            volumeText.text = "$v%"
        }
        updateMediaNotification()
    }

    private fun renderState(root: JSONObject, mode: String, pingMs: Long, isSse: Boolean) {
        statusDot.setBackgroundResource(R.drawable.dot_online)
        val host = root.optString("host", "ПК")
        hostLabel.text = if (mode.isNotEmpty()) "$host · $mode" else host
        footerText.text = if (isSse) {
            "Онлайн (SSE реального времени) · $activeBaseUrl"
        } else {
            "Онлайн · ${pingMs} мс · $activeBaseUrl"
        }

        val s = root.optJSONObject("state") ?: return
        if (s.optBoolean("found", false)) {
            currentTitle = s.optString("title", "Без названия")
            currentArtist = s.optString("artist", "Неизвестный исполнитель")
            titleText.text = currentTitle
            artistText.text = currentArtist
            sourceText.text = if (s.optBoolean("isYandex", false)) {
                "Яндекс.Музыка (ПК)"
            } else {
                s.optString("appId", "Медиасессия Windows")
            }
        } else {
            currentTitle = "Нет активного трека"
            currentArtist = "Откройте Яндекс.Музыку на ПК"
            titleText.text = currentTitle
            artistText.text = currentArtist
            sourceText.text = ""
        }

        val posMs = s.optLong("positionMs", 0L)
        currentDurationMs = s.optLong("durationMs", 0L)
        if (!draggingSeek) {
            posText.text = formatMs(posMs)
            progressSeekBar.progress = if (currentDurationMs > 0) {
                ((posMs * 1000L) / currentDurationMs).toInt().coerceIn(0, 1000)
            } else 0
        }
        durText.text = formatMs(currentDurationMs)

        val thumbKey = s.optString("thumbKey", "")
        if (thumbKey.isNotEmpty() && !s.optBoolean("thumbnailUnchanged", false)) {
            val dataUrl = s.optString("thumbnail", "")
            if (dataUrl.isNotEmpty()) {
                currentThumbKey = thumbKey
                val bmp = decodeDataUrl(dataUrl)
                if (bmp != null) {
                    currentCoverBitmap = bmp
                    coverImage.setImageBitmap(bmp)
                    coverImage.visibility = View.VISIBLE
                    coverPlaceholder.visibility = View.GONE
                    applyAmbientGradient(bmp)
                }
            } else if (thumbKey != currentThumbKey) {
                currentThumbKey = thumbKey
                currentCoverBitmap = null
                coverImage.visibility = View.GONE
                coverPlaceholder.visibility = View.VISIBLE
                rootLayout.setBackgroundColor(Color.parseColor("#0F0F12"))
            }
        }

        applyQuickState(s)
    }

    private fun renderOffline(error: String) {
        statusDot.setBackgroundResource(R.drawable.dot_offline)
        hostLabel.text = "Нет связи"
        footerText.text = "$error · нажмите ⚙ для настройки"
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Управление Яндекс.Музыкой",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Плеер на экране блокировки и в шторке уведомлений"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_POST_NOTIF
                )
            }
        }
    }

    private fun pendingReceiverIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, MediaActionReceiver::class.java).apply { this.action = action }
        return PendingIntent.getBroadcast(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun updateMediaNotification() {
        if (currentTitle.isEmpty()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val playPauseIcon = if (currentPlaying) R.drawable.ic_pause else R.drawable.ic_play
        val playPauseLabel = if (currentPlaying) "Пауза" else "Пуск"

        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(currentTitle)
            .setContentText(currentArtist)
            .setSubText("Яндекс.Музыка (ПК)")
            .setLargeIcon(currentCoverBitmap)
            .setContentIntent(openAppIntent)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(currentPlaying)
            .addAction(R.drawable.ic_prev, "Назад", pendingReceiverIntent(MediaActionReceiver.ACTION_PREV, 1))
            .addAction(playPauseIcon, playPauseLabel, pendingReceiverIntent(MediaActionReceiver.ACTION_TOGGLE, 2))
            .addAction(R.drawable.ic_next, "Вперёд", pendingReceiverIntent(MediaActionReceiver.ACTION_NEXT, 3))
            .setStyle(MediaStyle().setShowActionsInCompactView(0, 1, 2))
            .build()

        try {
            NotificationManagerCompat.from(this).notify(NOTIF_ID, notif)
        } catch (_: SecurityException) {
        }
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
            hint = "Wi-Fi (LAN): http://192.168.0.16:3847"
            setText(getLanUrl())
        }
        val remoteInput = EditText(this).apply {
            hint = "SIM-интернет (Cloudflare HTTPS или Tailscale)"
            setText(getRemoteUrl())
        }
        val pinInput = EditText(this).apply {
            hint = "PIN-код (если включён в config.json)"
            setText(getPin())
        }

        layout.addView(lanInput)
        layout.addView(remoteInput)
        layout.addView(pinInput)

        AlertDialog.Builder(this)
            .setTitle("Подключение к ПК")
            .setMessage("Сначала пробуется Wi-Fi (LAN), если не дома — автоматически SIM-интернет (Cloudflare / Tailscale).")
            .setView(layout)
            .setPositiveButton("Сохранить") { _, _ ->
                prefs.edit()
                    .putString("lan_url", normalizeUrl(lanInput.text.toString()))
                    .putString("remote_url", normalizeUrl(remoteInput.text.toString()))
                    .putString("pin", pinInput.text.toString().trim())
                    .apply()
                activeBaseUrl = ""
                currentThumbKey = ""
                stopSseLoop()
                fetchState()
                startSseLoop()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
