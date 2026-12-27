package ru.suetzume.ymremote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var offlineOverlay: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var detailText: TextView
    private lateinit var retryBtn: Button
    private lateinit var setupBtn: Button
    private lateinit var connFab: ImageButton

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("ym_remote_prefs", Context.MODE_PRIVATE) }

    private var activeBaseUrl: String = ""

    private fun getLanUrl(): String =
        normalizeUrl(prefs.getString("lan_url", "http://192.168.0.16:3847") ?: "")

    private fun getHotspotUrl(): String =
        normalizeUrl(prefs.getString("hotspot_url", "") ?: "")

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

    inner class NativeBridge {
        @JavascriptInterface
        fun openConnectionSettings() {
            handler.post { showSettingsDialog() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        offlineOverlay = findViewById(R.id.offlineOverlay)
        statusText = findViewById(R.id.statusText)
        detailText = findViewById(R.id.detailText)
        retryBtn = findViewById(R.id.retryBtn)
        setupBtn = findViewById(R.id.setupBtn)
        connFab = findViewById(R.id.connFab)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = "$userAgentString YandexMusicRemoteAndroid/0.9"
        }
        webView.setBackgroundColor(Color.BLACK)
        webView.addJavascriptInterface(NativeBridge(), "AndroidApp")
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.startsWith("http")) {
                    offlineOverlay.visibility = View.GONE
                    // Keep connFab hidden when UI loads cleanly — connection settings live inside the gear menu
                    connFab.visibility = View.GONE
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    showOffline("Нет связи с ПК", error?.description?.toString() ?: "Проверь адрес и запуск pc-agent")
                }
            }
        }

        retryBtn.setOnClickListener { resolveAndLoad() }
        setupBtn.setOnClickListener { showSettingsDialog() }
        connFab.setOnClickListener { showSettingsDialog() }
        connFab.setOnLongClickListener {
            resolveAndLoad()
            true
        }

        resolveAndLoad()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    private fun checkUrlAlive(baseUrl: String, timeoutMs: Int = 1400): Boolean {
        return try {
            val conn = (URL("$baseUrl/api/info").openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
            }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        } catch (_: Exception) {
            false
        }
    }

    private fun discoverPcViaUdp(): String? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 1300
            }
            val payload = "YM_REMOTE_DISCOVER".toByteArray(Charsets.UTF_8)

            // Global broadcast
            try {
                socket.send(DatagramPacket(payload, payload.size, InetAddress.getByName("255.255.255.255"), 3848))
            } catch (_: Exception) {}

            // Per-interface broadcast (critical for Android Hotspot / tethering!)
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces != null && ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    for (ia in iface.interfaceAddresses) {
                        val bcast = ia.broadcast ?: continue
                        try {
                            socket.send(DatagramPacket(payload, payload.size, bcast, 3848))
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}

            val buf = ByteArray(1024)
            val reply = DatagramPacket(buf, buf.size)
            socket.receive(reply)
            val text = String(reply.data, 0, reply.length, Charsets.UTF_8)
            val json = JSONObject(text)
            if (json.optString("service") == "yandex-music-remote") {
                val port = json.optInt("port", 3847)
                val ip = reply.address.hostAddress ?: return null
                "http://$ip:$port"
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun resolveAndLoad() {
        statusText.text = "Подключение к ПК…"
        detailText.text = "Проверяю Wi-Fi, точку доступа и SIM-интернет…"
        offlineOverlay.visibility = View.VISIBLE
        connFab.visibility = View.GONE

        executor.execute {
            var foundUrl = ""
            val tried = mutableListOf<String>()

            // 1. Try saved Wi-Fi (LAN)
            val lan = getLanUrl()
            if (lan.isNotEmpty()) {
                tried.add("Wi-Fi")
                if (checkUrlAlive(lan, 1300)) foundUrl = lan
            }

            // 2. Try saved Hotspot URL
            if (foundUrl.isEmpty()) {
                val hotspot = getHotspotUrl()
                if (hotspot.isNotEmpty() && hotspot != lan) {
                    tried.add("Точка доступа")
                    if (checkUrlAlive(hotspot, 1300)) foundUrl = hotspot
                }
            }

            // 3. Auto-discover PC on active Wi-Fi or Phone Hotspot via UDP 3848!
            if (foundUrl.isEmpty()) {
                handler.post { detailText.text = "Автопоиск ПК в Wi-Fi / точке доступа…" }
                val discovered = discoverPcViaUdp()
                if (discovered != null && checkUrlAlive(discovered, 1600)) {
                    foundUrl = discovered
                    prefs.edit().putString("hotspot_url", discovered).apply()
                }
            }

            // 4. Fallback to SIM-internet (Cloudflare HTTPS or Tailscale)
            if (foundUrl.isEmpty()) {
                val remote = getRemoteUrl()
                if (remote.isNotEmpty() && remote != lan) {
                    tried.add("SIM-интернет")
                    handler.post { detailText.text = "Подключаюсь через SIM-интернет…" }
                    if (checkUrlAlive(remote, 2600)) foundUrl = remote
                }
            }

            handler.post {
                if (foundUrl.isNotEmpty()) {
                    activeBaseUrl = foundUrl
                    prefs.edit().putString("active_url", foundUrl).apply()
                    val pin = getPin()
                    val target = if (pin.isNotEmpty()) "$foundUrl/?pin=${java.net.URLEncoder.encode(pin, "UTF-8")}" else foundUrl
                    webView.loadUrl(target)
                } else {
                    showOffline(
                        "Нет связи с ПК",
                        "Проверено: ${tried.joinToString(", ")} + автопоиск.\nУбедись, что на ПК запущен start.bat (или start-internet.bat) и разрешены порты 3847/3848 в брандмауэре."
                    )
                }
            }
        }
    }

    private fun showOffline(title: String, detail: String) {
        statusText.text = title
        detailText.text = detail
        offlineOverlay.visibility = View.VISIBLE
        connFab.visibility = View.GONE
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
        val hotspotInput = EditText(this).apply {
            hint = "Точка доступа (найдётся само по UDP или впиши IP)"
            setText(getHotspotUrl())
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
        layout.addView(hotspotInput)
        layout.addView(remoteInput)
        layout.addView(pinInput)

        AlertDialog.Builder(this)
            .setTitle("Подключение к ПК")
            .setMessage("Порядок: Wi-Fi → Точка доступа → Автопоиск в сети → SIM-интернет.")
            .setView(layout)
            .setPositiveButton("Сохранить и подключиться") { _, _ ->
                prefs.edit()
                    .putString("lan_url", normalizeUrl(lanInput.text.toString()))
                    .putString("hotspot_url", normalizeUrl(hotspotInput.text.toString()))
                    .putString("remote_url", normalizeUrl(remoteInput.text.toString()))
                    .putString("pin", pinInput.text.toString().trim())
                    .apply()
                resolveAndLoad()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
