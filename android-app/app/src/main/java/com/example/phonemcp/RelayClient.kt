package com.example.phonemcp

import android.os.Build
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object RelayClient {
    private val client = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webSocket: WebSocket? = null
    private var shouldReconnect = false
    private var lastUrl = ""
    private var lastToken = ""

    var currentStatus: String = "Disconnected"
        private set

    var onStatusChange: ((String) -> Unit)? = null

    private var pingRunnable: Runnable? = null

    /** Losing the link forgets Allow-all and cancels a waiting question (ported from MuseDive). */
    private fun onLinkDown() {
        pingRunnable = null
        mainHandler.post {
            ActionGuard.reset()
            ApprovalGate.cancelAll()
            PhoneControlService.instance?.refreshBubble()
        }
    }

    private fun updateStatus(status: String) {
        currentStatus = status
        onStatusChange?.invoke(status)
        mainHandler.post { PhoneControlService.instance?.refreshBubble() }
    }

    fun connect(baseWsUrl: String, token: String) {
        disconnect()
        shouldReconnect = true
        lastUrl = baseWsUrl
        lastToken = token
        openSocket()
    }

    fun disconnect() {
        shouldReconnect = false
        onLinkDown()
        webSocket?.close(1000, "User disconnected")
        webSocket = null
        updateStatus("Disconnected")
    }

    private fun openSocket() {
        val device = URLEncoder.encode("${Build.MANUFACTURER} ${Build.MODEL}", "UTF-8")
        val sep = if (lastUrl.contains("?")) "&" else "?"
        val encodedToken = URLEncoder.encode(lastToken, "UTF-8")
        val fullUrl = "$lastUrl${sep}token=$encodedToken&device=$device"

        val request = Request.Builder().url(fullUrl).build()
        updateStatus("Connecting...")

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                updateStatus("Connected")
                pingRunnable = object : Runnable {
                    override fun run() {
                        if (this !== pingRunnable) return
                        runCatching { webSocket.send(JSONObject().put("type", "heartbeat").toString()) }
                        mainHandler.postDelayed(this, 20_000L)
                    }
                }.also { mainHandler.postDelayed(it, 20_000L) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleCommand(webSocket, text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onLinkDown()
                updateStatus("Error: ${t.message ?: "connection failed"}")
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onLinkDown()
                updateStatus("Closed: $reason")
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        mainHandler.postDelayed({
            if (shouldReconnect) openSocket()
        }, 5000)
    }

    private fun handleCommand(ws: WebSocket, raw: String) {
        val req = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return
        }

        val id = req.optString("id", "")
        val action = req.optString("action", "")
        val params = req.optJSONObject("params") ?: JSONObject()

        val service = PhoneControlService.instance
        if (service == null) {
            val err = JSONObject()
                .put("id", id)
                .put("ok", false)
                .put("error", "Accessibility Service is disabled on the phone.")
            ws.send(err.toString())
            return
        }

        mainHandler.post {
            service.handleRemote(action, params) { resp ->
                mainHandler.post { runCatching { ws.send(resp.put("id", id).toString()) } }
            }
        }
    }
}
