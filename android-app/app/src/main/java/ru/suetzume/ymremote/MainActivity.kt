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
import java.net.HttpURLConnection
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
            userAgentString = "$userAgentString YandexMusicRemoteAndroid/0.8"
        }
        webView.setBackgroundColor(Color.BLACK)
        webView.addJavascriptInterface(NativeBridge(), "AndroidApp")
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.startsWith("http")) {
                    offlineOverlay.visibility = View.GONE
                    connFab.visibility = View.VISIBLE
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

    private fun resolveAndLoad() {
        statusText.text = "Подключение к ПК…"
        detailText.text = "Проверяю Wi-Fi и SIM-интернет…"
        offlineOverlay.visibility = View.VISIBLE
        connFab.visibility = View.GONE

        val candidates = mutableListOf<Pair<String, String>>()
        val lan = getLanUrl()
        val remote = getRemoteUrl()
        if (lan.isNotEmpty()) candidates.add(lan to "Wi-Fi")
        if (remote.isNotEmpty() && remote != lan) candidates.add(remote to "SIM-интернет")

        if (candidates.isEmpty()) {
            showOffline("Укажи адрес ПК", "Нажми «Настройки подключения» и введи Wi-Fi или Cloudflare URL.")
            return
        }

        executor.execute {
            var foundUrl = ""
            var lastErr = "ПК недоступен"
            for ((baseUrl, mode) in candidates) {
                try {
                    val conn = (URL("$baseUrl/api/info").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 2000
                        readTimeout = 2200
                        requestMethod = "GET"
                    }
                    val code = conn.responseCode
                    conn.disconnect()
                    if (code in 200..299) {
                        foundUrl = baseUrl
                        break
                    } else {
                        lastErr = "$mode: HTTP $code"
                    }
                } catch (e: Exception) {
                    lastErr = "$mode: ${e.localizedMessage ?: "нет ответа"}"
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
                    showOffline("Нет связи с ПК", "$lastErr\nУбедись, что запущен start.bat или start-internet.bat.")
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
            .setPositiveButton("Сохранить и подключиться") { _, _ ->
                prefs.edit()
                    .putString("lan_url", normalizeUrl(lanInput.text.toString()))
                    .putString("remote_url", normalizeUrl(remoteInput.text.toString()))
                    .putString("pin", pinInput.text.toString().trim())
                    .apply()
                resolveAndLoad()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
