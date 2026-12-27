package ru.suetzume.ymremote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MediaActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_PREV = "ru.suetzume.ymremote.ACTION_PREV"
        const val ACTION_TOGGLE = "ru.suetzume.ymremote.ACTION_TOGGLE"
        const val ACTION_NEXT = "ru.suetzume.ymremote.ACTION_NEXT"
        private val executor = Executors.newSingleThreadExecutor()
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = when (intent.action) {
            ACTION_PREV -> "prev"
            ACTION_TOGGLE -> "toggle"
            ACTION_NEXT -> "next"
            else -> return
        }

        val prefs = context.getSharedPreferences("ym_remote_prefs", Context.MODE_PRIVATE)
        val candidates = listOf(
            prefs.getString("active_url", "") ?: "",
            prefs.getString("lan_url", "http://192.168.0.16:3847") ?: "",
            prefs.getString("remote_url", "") ?: ""
        ).map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()

        val pin = (prefs.getString("pin", "") ?: "").trim()

        val pendingResult = goAsync()
        executor.execute {
            try {
                for (baseUrl in candidates) {
                    try {
                        val url = URL("$baseUrl/api/action")
                        val conn = (url.openConnection() as HttpURLConnection).apply {
                            connectTimeout = 2000
                            readTimeout = 2500
                            requestMethod = "POST"
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json; charset=utf-8")
                            if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                        }
                        val payload = JSONObject().put("action", action)
                        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                            it.write(payload.toString())
                            it.flush()
                        }
                        val code = conn.responseCode
                        conn.disconnect()
                        if (code in 200..299) {
                            break
                        }
                    } catch (_: Exception) {
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
