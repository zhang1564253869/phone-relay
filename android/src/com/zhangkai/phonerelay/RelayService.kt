package com.zhangkai.phonerelay

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.*
import android.os.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class RelaySettings private constructor(val server: String, val token: String) {
    fun save(c: Context) {
        preferences(c).edit()
            .putString("server", server)
            .putString("token", token)
            .apply()
    }

    companion object {
        fun preferences(c: Context) = c.getSharedPreferences("relay", Context.MODE_PRIVATE)

        @Synchronized
        fun device(c: Context): String {
            val prefs = preferences(c)
            return prefs.getString("device", null) ?: UUID.randomUUID().toString().also { deviceId ->
                prefs.edit().putString("device", deviceId).apply()
            }
        }

        fun load(c: Context) = runCatching {
            val prefs = preferences(c)
            parse(prefs.getString("server", "").orEmpty(), prefs.getString("token", "").orEmpty())
        }.getOrNull()

        fun parse(server: String, token: String): RelaySettings {
            val address = server.trim().trimEnd('/')
            val uri = runCatching { URI(address) }.getOrNull()
            require(
                uri != null && !uri.host.isNullOrBlank() &&
                    uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                    (uri.port == -1 || uri.port in 1..65535) &&
                    (uri.scheme.equals("https", true) ||
                        (uri.scheme.equals("http", true) &&
                            uri.host.lowercase() in setOf("localhost", "127.0.0.1", "[::1]", "::1")))
            ) {
                "请输入 HTTPS 地址，本机调试可使用回环 HTTP"
            }
            require(token.isNotBlank() && token.all { it.code in 32..126 } && token == token.trim()) {
                "token 必须是可打印的 HTTP 头值"
            }
            return RelaySettings(address, token)
        }
    }
}

internal fun commandSuccess(data: Any = JSONObject()) =
    JSONObject().put("ok", true).put("data", data)

internal fun commandFailure(reason: String) =
    JSONObject().put("ok", false).put("data", JSONObject().put("reason", reason))

class RelayService : Service() {
    companion object {
        @Volatile
        var running = false
            private set

        @Volatile
        var connectionStatus = "已停止"
            private set

        var starting = false
            private set
        private var current: RelayService? = null

        fun start(c: Context) {
            if (running || starting) return
            starting = true
            try {
                c.startForegroundService(Intent(c, RelayService::class.java))
            } catch (_: RuntimeException) {
                starting = false
                connectionStatus = "系统拒绝启动前台服务"
                android.widget.Toast.makeText(c, connectionStatus, 1).show()
            }
            Ball.stateChanged()
        }

        fun stop(c: Context) {
            current?.active = false
            c.stopService(Intent(c, RelayService::class.java))
        }
    }

    @Volatile
    private var active = false

    @Volatile
    private var connection: HttpURLConnection? = null

    private val worker = Executors.newSingleThreadExecutor()
    private val canceller = ScheduledThreadPoolExecutor(2).apply { removeOnCancelPolicy = true }
    private val monitor = Object()
    private var version = 0L
    private var cm: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private lateinit var deviceId: String

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        starting = false
        if (active) return START_STICKY
        try {
            val channelId = "phone_relay"
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channelId, "Muse 中继服务", NotificationManager.IMPORTANCE_LOW)
            )
            val openAppIntent = PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(this, channelId)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle("Muse Phone Relay")
                .setContentText("远程执行器正在运行")
                .setContentIntent(openAppIntent)
                .apply {
                    if (Build.VERSION.SDK_INT >= 31)
                        setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
                .addAction(Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                    "停止", PendingIntent.getBroadcast(this, 1, Intent(this, StopRelay::class.java),
                        PendingIntent.FLAG_IMMUTABLE)
                ).build())
                .setOngoing(true)
                .build()
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (_: RuntimeException) {
            connectionStatus = "系统拒绝启动前台服务"
            android.widget.Toast.makeText(this, connectionStatus, 1).show()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val settings = RelaySettings.load(this)
        if (settings == null) {
            connectionStatus = "配置无效"
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        deviceId = RelaySettings.device(this)
        active = true
        running = true
        connectionStatus = "正在连接中继"
        current = this
        Ball.stateChanged()

        val manager = getSystemService(ConnectivityManager::class.java)
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            private var network: Network? = null

            override fun onAvailable(n: Network) {
                if (network != null && network != n) disconnect()
                network = n
                synchronized(monitor) {
                    version++
                    monitor.notifyAll()
                }
            }

            override fun onLost(n: Network) {
                if (network == n) {
                    network = null
                    disconnect()
                }
            }
        }
        try {
            manager.registerDefaultNetworkCallback(networkCallback)
            cm = manager
            callback = networkCallback
        } catch (_: RuntimeException) { }
        worker.execute { loop(settings) }
        return START_STICKY
    }

    private fun disconnect() {
        val currentConnection = connection ?: return
        try {
            canceller.execute { runCatching { currentConnection.disconnect() } }
        } catch (_: RejectedExecutionException) { }
    }

    override fun onDestroy() {
        val wasRunning = current === this
        if (wasRunning) current = null
        active = false
        callback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        disconnect()
        synchronized(monitor) { monitor.notifyAll() }
        worker.shutdownNow()
        canceller.shutdown()
        running = false
        if (wasRunning) connectionStatus = "已停止"
        stopForeground(STOP_FOREGROUND_REMOVE)
        Ball.stateChanged()
        super.onDestroy()
    }

    private fun status(s: String) {
        mainExecutor.execute {
            if (active) connectionStatus = s
        }
    }

    private fun pause(ms: Long, generation: Long) {
        synchronized(monitor) {
            if (active && version == generation && ms > 0) monitor.wait(ms)
        }
    }

    private class HttpStatus(val code: Int) : IOException("HTTP $code")

    private fun request(
        s: RelaySettings,
        path: String,
        body: JSONObject?,
        limitMs: Long
    ): JSONObject? {
        val url = URL(s.server + path)
        val httpConnection = (if (url.protocol == "http") {
            url.openConnection(Proxy.NO_PROXY)
        } else {
            url.openConnection()
        }) as HttpURLConnection
        connection = httpConnection
        var reusable = false
        var timeoutGuard: ScheduledFuture<*>? = null
        try {
            if (!active || Thread.currentThread().isInterrupted) throw InterruptedException()
            val budgetMs = limitMs.coerceIn(1L, 35000L)
            timeoutGuard = canceller.schedule(
                {
                    runCatching { httpConnection.disconnect() }
                    Unit
                },
                budgetMs,
                TimeUnit.MILLISECONDS
            )
            httpConnection.instanceFollowRedirects = false
            httpConnection.useCaches = false
            httpConnection.connectTimeout = minOf(10000L, budgetMs).toInt()
            httpConnection.readTimeout = minOf(30000L, budgetMs).toInt()
            httpConnection.setRequestProperty("X-Auth-Token", s.token)
            httpConnection.setRequestProperty("X-Relay-Device", deviceId)
            if (body != null) {
                val requestBytes = body.toString().toByteArray(Charsets.UTF_8)
                if (requestBytes.size > 8 * 1024 * 1024) throw HttpStatus(413)
                httpConnection.requestMethod = "POST"
                httpConnection.doOutput = true
                httpConnection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                httpConnection.setFixedLengthStreamingMode(requestBytes.size)
                httpConnection.outputStream.use { it.write(requestBytes) }
            }

            val responseCode = httpConnection.responseCode
            if (responseCode == 204 && body == null) {
                httpConnection.inputStream.close()
                reusable = true
                return null
            }
            if (responseCode != 200) {
                val contentLength = httpConnection.contentLengthLong
                if (contentLength in 0L..4096L) {
                    runCatching {
                        httpConnection.errorStream?.use { input ->
                            val buffer = ByteArray(512)
                            var remainingBytes = contentLength.toInt()
                            while (remainingBytes > 0) {
                                val bytesRead = input.read(buffer, 0, minOf(remainingBytes, buffer.size))
                                if (bytesRead < 0) break
                                remainingBytes -= bytesRead
                            }
                            reusable = remainingBytes == 0
                        }
                    }
                }
                throw HttpStatus(responseCode)
            }

            val responseBytes = ByteArrayOutputStream()
            httpConnection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val bytesRead = input.read(buffer)
                    if (bytesRead < 0) break
                    if (responseBytes.size() + bytesRead > 256 * 1024) throw IOException("响应过大")
                    responseBytes.write(buffer, 0, bytesRead)
                }
            }
            val responseText = Charsets.UTF_8.newDecoder()
                .decode(java.nio.ByteBuffer.wrap(responseBytes.toByteArray()))
            val reply = JSONObject(responseText.toString())
            if (body != null && reply.opt("ok") != true) throw IOException("无效回执")
            reusable = true
            return reply
        } finally {
            timeoutGuard?.cancel(false)
            connection = null
            if (!reusable || !active) runCatching { httpConnection.disconnect() }
        }
    }

    private fun executeCommand(
        service: PhoneAccessibilityService,
        item: JSONObject,
        expires: Long
    ): JSONObject {
        val executor = Executors.newSingleThreadExecutor()
        val defaultFailureReason = "执行异常，操作状态未知"
        return try {
            val future = executor.submit<JSONObject> {
                service.execute(item.getJSONObject("cmd"), expires) { active && !executor.isShutdown }
            }
            future.get(75, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            commandFailure("执行超时，状态未知")
        } catch (error: ExecutionException) {
            commandFailure(error.cause?.message ?: error.message ?: defaultFailureReason)
        } catch (interruption: InterruptedException) {
            throw interruption
        } catch (error: Exception) {
            commandFailure(error.message ?: defaultFailureReason)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun loop(s: RelaySettings) {
        val initialRetryDelayMs = 1000L
        var pendingResult: JSONObject? = null
        var resultDeadlineMs = 0L
        var postAttempts = 0
        var retryDelayMs = initialRetryDelayMs
        try {
            while (active && !Thread.currentThread().isInterrupted) {
                var generation = 0L
                try {
                    generation = synchronized(monitor) { version }
                    val resultToPost = pendingResult
                    if (resultToPost != null) {
                        val remainingMs = resultDeadlineMs - SystemClock.elapsedRealtime()
                        if (remainingMs > 0 && postAttempts < 5) {
                            postAttempts++
                            request(s, "/phone/result", resultToPost, remainingMs)
                        }
                        pendingResult = null
                        retryDelayMs = initialRetryDelayMs
                        continue
                    }

                    val accessibilityService = PhoneAccessibilityService.instance
                    if (accessibilityService == null) {
                        status("等待无障碍服务连接")
                        pause(1000, generation)
                        continue
                    }

                    val pollStartedAtMs = SystemClock.elapsedRealtime()
                    val polledItem = request(s, "/phone/poll", null, 35000)
                    if (!active) return
                    retryDelayMs = initialRetryDelayMs
                    status("中继已连接")
                    if (polledItem == null) continue

                    val commandId = polledItem.getString("id")
                    val commandDeadlineMs =
                        pollStartedAtMs + polledItem.optLong("validForMs", 60000).coerceIn(0, 60000)
                    val wakeLock = runCatching {
                        getSystemService(PowerManager::class.java)
                            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonerelay:command")
                            .also { it.acquire(70000) }
                    }.getOrNull()
                    val result = try {
                        executeCommand(accessibilityService, polledItem, commandDeadlineMs)
                    } finally {
                        runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                    }
                    pendingResult = result.put("id", commandId)
                    postAttempts = 0
                    resultDeadlineMs = SystemClock.elapsedRealtime() + 60000
                } catch (interruption: InterruptedException) {
                    throw interruption
                } catch (error: Throwable) {
                    if (!active) return
                    val responseCode = (error as? HttpStatus)?.code
                    val failedResult = pendingResult
                    if (failedResult != null && responseCode != null) {
                        if (responseCode == 413 && failedResult.optBoolean("ok")) {
                            pendingResult = commandFailure("结果超过中继限制")
                                .put("id", failedResult.getString("id"))
                        } else if (responseCode in 400..499 && responseCode !in listOf(408, 429)) {
                            pendingResult = null
                        }
                    }

                    status(if (responseCode == null) "网络异常，等待重试" else "中继返回 HTTP $responseCode")
                    val remainingMs = resultDeadlineMs - SystemClock.elapsedRealtime()
                    val waitMs = if (pendingResult == null) retryDelayMs else minOf(retryDelayMs, remainingMs)
                    pause(waitMs, generation)
                    retryDelayMs = minOf(30000L, retryDelayMs * 2)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}