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
        preferences(c).edit().putString("server", server).putString("token", token).apply()
    }

    companion object {
        fun preferences(c: Context) = c.getSharedPreferences("relay", Context.MODE_PRIVATE)

        @Synchronized fun device(c: Context): String {
            val p = preferences(c)
            return p.getString("device", null) ?: UUID.randomUUID().toString().also {
                p.edit().putString("device", it).apply()
            }
        }

        fun load(c: Context) = runCatching {
            val p = preferences(c)
            parse(p.getString("server", "").orEmpty(), p.getString("token", "").orEmpty())
        }.getOrNull()

        fun parse(server: String, token: String): RelaySettings {
            val address = server.trim().trimEnd('/')
            val u = runCatching { URI(address) }.getOrNull()
            require(u != null && !u.host.isNullOrBlank() && u.rawUserInfo == null &&
                u.rawQuery == null && u.rawFragment == null && (u.port == -1 || u.port in 1..65535) &&
                (u.scheme.equals("https", true) || (u.scheme.equals("http", true) &&
                u.host.lowercase() in setOf("localhost", "127.0.0.1", "[::1]", "::1")))) {
                "请输入 HTTPS 地址，本机调试可使用回环 HTTP"
            }
            require(token.isNotBlank() && token.all { it.code in 32..126 } && token == token.trim()) {
                "token 必须是可打印的 HTTP 头值"
            }
            return RelaySettings(address, token)
        }
    }
}

internal fun commandSuccess(data: Any = JSONObject()) = JSONObject().put("ok", true).put("data", data)
internal fun commandFailure(reason: String) =
    JSONObject().put("ok", false).put("data", JSONObject().put("reason", reason))

class RelayService : Service() {
    companion object {
        @Volatile var running = false
            private set
        @Volatile var connectionStatus = "已停止"
            private set
    }

    @Volatile private var active = false
    @Volatile private var connection: HttpURLConnection? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val canceller = ScheduledThreadPoolExecutor(2).apply { removeOnCancelPolicy = true }
    private val monitor = Object()
    private var version = 0L
    private var cm: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private lateinit var deviceId: String

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (active) return START_STICKY
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("phone_relay", "Muse 中继服务", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE)
            val note = Notification.Builder(this, "phone_relay")
                .setSmallIcon(android.R.drawable.ic_menu_share).setContentTitle("Muse Phone Relay")
                .setContentText("远程执行器正在运行").setContentIntent(open).setOngoing(true).build()
            startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (_: RuntimeException) {
            connectionStatus = "系统拒绝启动前台服务"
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
        val manager = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var network: Network? = null
            override fun onAvailable(n: Network) {
                if (network != null && network != n) disconnect()
                network = n
                synchronized(monitor) { version++; monitor.notifyAll() }
            }

            override fun onLost(n: Network) {
                if (network == n) {
                    network = null
                    disconnect()
                }
            }
        }
        try {
            manager.registerDefaultNetworkCallback(cb)
            cm = manager
            callback = cb
        } catch (_: RuntimeException) { }
        worker.execute { loop(settings) }
        return START_STICKY
    }

    private fun disconnect() {
        val c = connection ?: return
        try { canceller.execute { runCatching { c.disconnect() } } }
        catch (_: RejectedExecutionException) { }
    }

    override fun onDestroy() {
        val wasRunning = active
        active = false
        callback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        disconnect()
        synchronized(monitor) { monitor.notifyAll() }
        worker.shutdownNow()
        canceller.shutdown()
        running = false
        if (wasRunning) connectionStatus = "已停止"
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun status(s: String) {
        mainExecutor.execute { if (active) connectionStatus = s }
    }

    private fun pause(ms: Long, generation: Long) {
        synchronized(monitor) {
            if (active && version == generation && ms > 0) monitor.wait(ms)
        }
    }

    private class HttpStatus(val code: Int) : IOException("HTTP $code")

    private fun request(s: RelaySettings, path: String, body: JSONObject?, limitMs: Long): JSONObject? {
        val url = URL(s.server + path)
        val c = (if (url.protocol == "http") url.openConnection(Proxy.NO_PROXY)
                 else url.openConnection()) as HttpURLConnection
        connection = c
        var reusable = false
        var guard: ScheduledFuture<*>? = null
        try {
            if (!active || Thread.currentThread().isInterrupted) throw InterruptedException()
            val budget = limitMs.coerceIn(1L, 35000L)
            guard = canceller.schedule({ runCatching { c.disconnect() }; Unit }, budget, TimeUnit.MILLISECONDS)
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = minOf(10000L, budget).toInt()
            c.readTimeout = minOf(30000L, budget).toInt()
            c.setRequestProperty("X-Auth-Token", s.token)
            c.setRequestProperty("X-Relay-Device", deviceId)
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                if (bytes.size > 8 * 1024 * 1024) throw HttpStatus(413)
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }

            val code = c.responseCode
            if (code == 204 && body == null) {
                c.inputStream.close()
                reusable = true
                return null
            }
            if (code != 200) {
                val len = c.contentLengthLong
                if (len in 0L..4096L) runCatching {
                    c.errorStream?.use { input ->
                        val buf = ByteArray(512)
                        var left = len.toInt()
                        while (left > 0) {
                            val n = input.read(buf, 0, minOf(left, buf.size))
                            if (n < 0) break
                            left -= n
                        }
                        reusable = left == 0
                    }
                }
                throw HttpStatus(code)
            }

            val bytes = ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (bytes.size() + n > 256 * 1024) throw IOException("响应过大")
                    bytes.write(buf, 0, n)
                }
            }
            val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray()))
            val reply = JSONObject(text.toString())
            if (body != null && reply.opt("ok") != true) throw IOException("无效回执")
            reusable = true
            return reply
        } finally {
            guard?.cancel(false)
            connection = null
            if (!reusable || !active) runCatching { c.disconnect() }
        }
    }

    private fun executeCommand(service: PhoneAccessibilityService, item: JSONObject, expires: Long): JSONObject {
        val executor = Executors.newSingleThreadExecutor()
        return try {
            val future = executor.submit<JSONObject> {
                service.execute(item.getJSONObject("cmd"), expires) { active && !executor.isShutdown }
            }
            future.get(75, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            commandFailure("执行超时，状态未知")
        } catch (e: ExecutionException) {
            commandFailure(e.cause?.message ?: e.message ?: "执行异常，操作状态未知")
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            commandFailure(e.message ?: "执行异常，操作状态未知")
        } finally {
            executor.shutdownNow()
        }
    }

    private fun loop(s: RelaySettings) {
        var post: JSONObject? = null
        var until = 0L
        var attempts = 0
        var delay = 1000L
        try {
            while (active && !Thread.currentThread().isInterrupted) {
                var generation = 0L
                try {
                    generation = synchronized(monitor) { version }
                    val payload = post
                    if (payload != null) {
                        val left = until - SystemClock.elapsedRealtime()
                        if (left > 0 && attempts < 5) {
                            attempts++
                            request(s, "/phone/result", payload, left)
                        }
                        post = null
                        delay = 1000
                        continue
                    }

                    val service = PhoneAccessibilityService.instance
                    if (service == null) {
                        status("等待无障碍服务连接")
                        pause(1000, generation)
                        continue
                    }
                    val before = SystemClock.elapsedRealtime()
                    val item = request(s, "/phone/poll", null, 35000)
                    if (!active) return
                    delay = 1000
                    status("中继已连接")
                    if (item == null) continue

                    val id = item.getString("id")
                    val expires = before + item.optLong("validForMs", 60000).coerceIn(0, 60000)
                    val lock = runCatching {
                        getSystemService(PowerManager::class.java).newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK, "phonerelay:command").also { it.acquire(70000) }
                    }.getOrNull()
                    val result = try {
                        executeCommand(service, item, expires)
                    } finally {
                        runCatching { if (lock?.isHeld == true) lock.release() }
                    }
                    post = result.put("id", id)
                    attempts = 0
                    until = SystemClock.elapsedRealtime() + 60000
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Throwable) {
                    if (!active) return
                    val code = (e as? HttpStatus)?.code
                    val p = post
                    if (p != null && code == 413 && p.optBoolean("ok")) {
                        post = commandFailure("结果超过中继限制").put("id", p.getString("id"))
                    } else if (p != null && code != null && code in 400..499 && code !in listOf(408, 429)) {
                        post = null
                    }
                    status(if (code == null) "网络异常，等待重试" else "中继返回 HTTP $code")
                    val left = until - SystemClock.elapsedRealtime()
                    pause(if (post == null) delay else minOf(delay, left), generation)
                    delay = minOf(30000L, delay * 2)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
