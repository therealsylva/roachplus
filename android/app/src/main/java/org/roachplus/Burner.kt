package org.roachplus

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal object Burner {
    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val work = ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, ArrayBlockingQueue(16))
    private val key = "Bearer " + BuildConfig.BURNER_KEY
    private var socket: WebSocket? = null
    private var context: Context? = null
    private var retries = 0
    private var hasConnected = false
    private var notificationListener: RoachNotifications? = null
    var observer: Runnable? = null
    var active = false
        private set
    var connected = false
        private set

    fun connect(appContext: Context) {
        if (active || BuildConfig.RELAY_URL.isEmpty() || BuildConfig.BURNER_KEY.isEmpty()) return
        context = appContext
        retries = 0
        hasConnected = false
        active = true
        if (notificationListener == null) {
            NotificationListenerService.requestRebind(ComponentName(appContext, RoachNotifications::class.java))
        }
        open()
        observer?.run()
    }

    private fun open() {
        val endpoint = BuildConfig.RELAY_URL.replaceFirst("https://", "wss://") + "/device"
        val request = Request.Builder().url(endpoint).header("Authorization", key).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post {
                    if (socket !== webSocket) return@post
                    connected = true
                    hasConnected = true
                    retries = 0
                    sendNotificationSnapshot()
                    observer?.run()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    work.execute { handle(webSocket, text) }
                } catch (_: RejectedExecutionException) {
                    val id = runCatching { JSONObject(text).getString("id") }.getOrNull()
                    if (id != null) error(webSocket, id)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                dropped(webSocket, code == 1001 && reason == "Replaced")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                dropped(webSocket, response?.code == 401 || response?.code == 403)
            }
        })
    }

    private fun dropped(webSocket: WebSocket, stop: Boolean) {
        main.post {
            if (socket !== webSocket) return@post
            socket = null
            connected = false
            if (stop || (!hasConnected && retries == 5)) {
                active = false
            } else {
                val delay = ((1L shl retries) * 1000).coerceAtMost(30_000L)
                retries = (retries + 1).coerceAtMost(5)
                main.postDelayed({ if (active && socket == null) open() }, delay)
            }
            observer?.run()
        }
    }

    fun updateNotificationListener(listener: RoachNotifications) {
        notificationListener = listener
        sendNotificationSnapshot()
    }

    fun removeNotificationListener(listener: RoachNotifications) {
        if (notificationListener === listener) {
            notificationListener = null
            sendNotificationSnapshot()
        }
    }

    private fun sendNotificationSnapshot() {
        if (!connected) return
        val items = runCatching { notificationListener?.snapshot() }.getOrNull()
        notification(JSONObject()
            .put("type", "notification_snapshot")
            .put("ready", items != null)
            .put("items", items ?: JSONArray()))
    }

    fun notification(event: JSONObject) {
        if (connected) socket?.send(event.toString())
    }

    private fun handle(peer: WebSocket, text: String) {
        val event = runCatching { JSONObject(text) }.getOrNull() ?: return
        val id = event.optString("id")
        if (!id.matches(Regex("[a-f0-9]{32}"))) return
        val app = context ?: return
        try {
            check(app.mediaGranted())
            val media = SharedMedia(app)
            when (event.getString("type")) {
                "list" -> {
                    val page = event.getInt("page")
                    require(page in 0..1_000_000)
                    val folder = if (event.isNull("folder")) null else event.getString("folder")
                    val reply = media.list(page, folder).put("type", "list").put("id", id)
                    peer.send(reply.toString())
                }
                "folders" -> peer.send(JSONObject().put("type", "folders")
                    .put("id", id).put("folders", media.folders()).toString())
                "thumb" -> {
                    val file = media.file(event.getString("item"))
                    val jpeg = media.thumbnail(file).toRequestBody("image/jpeg".toMediaType())
                    upload(peer, id, file.name, jpeg)
                }
                "download" -> {
                    val file = media.file(event.getString("item"))
                    require(file.length >= 0)
                    upload(peer, id, file.name, object : RequestBody() {
                        override fun contentType() = "application/octet-stream".toMediaType()
                        override fun contentLength() = file.length
                        override fun isOneShot() = true
                        override fun writeTo(sink: BufferedSink) {
                            val input = app.contentResolver.openInputStream(file.uri)
                                ?: throw FileNotFoundException()
                            input.source().use { sink.writeAll(it) }
                        }
                    })
                }
            }
        } catch (_: Exception) {
            error(peer, id)
        }
    }

    private fun upload(peer: WebSocket, id: String, name: String, body: RequestBody) {
        val url = BuildConfig.RELAY_URL.toHttpUrl().newBuilder()
            .addPathSegment("upload").addPathSegment(id).addQueryParameter("name", name).build()
        val request = Request.Builder().url(url).header("Authorization", key).put(body).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                error(peer, id)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { if (!it.isSuccessful) error(peer, id) }
            }
        })
    }

    private fun error(peer: WebSocket, id: String) {
        peer.send(JSONObject().put("type", "error").put("id", id).toString())
    }
}
