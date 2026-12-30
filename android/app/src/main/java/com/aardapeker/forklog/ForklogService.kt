package com.aardapeker.forklog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs only between "Scan" and Stop: connects out to the PC, answers its requests, and stops itself
 * after 15 idle minutes, when Wi-Fi changes, or when the PC goes away. Never restarts by itself.
 * Logs never contain file names or contents.
 */
class ForklogService : Service() {
    @Volatile private var session: Session? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel(CHANNEL, "Forklog connection", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while your PC is connected"
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val pairing = intent.getStringExtra(EXTRA_QR)?.let(Pairing::parse)
                // must go foreground right away, before any network work
                startForeground(NOTIFICATION_ID, notification("Connecting to ${pairing?.pcName ?: "PC"}…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                session?.stop("Replaced by a new connection", notify = false)
                if (pairing == null) finish("That isn't a Forklog code") else Session(pairing).also { session = it }.begin()
            }
            ACTION_STOP -> session?.stop("You stopped Forklog") ?: finish(null)
            ACTION_RENOTIFY -> session?.let { refreshNotification(it) }
            else -> finish(null) // restarted by the system without a pairing: stay off
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        session?.stop("Forklog was closed", notify = false)
        super.onDestroy()
    }

    private fun finish(message: String?) {
        session = null
        ForklogState.set(ForklogState.Snapshot(ForklogState.Status.OFF, message = message))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun refreshNotification(s: Session) {
        val text = if (s.connected) "Connected to ${s.pairing.pcName}" else "Connecting to ${s.pairing.pcName}…"
        getSystemService(NotificationManager::class.java)!!.notify(NOTIFICATION_ID, notification(text))
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, ForklogService::class.java).setAction(ACTION_STOP), flags)
        // Android 14+ lets ongoing notifications be swiped away; put it back while Forklog runs
        val back = PendingIntent.getService(this, 2, Intent(this, ForklogService::class.java).setAction(ACTION_RENOTIFY), flags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_forklog)
            .setContentTitle("Forklog is on")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .setDeleteIntent(back)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_forklog), "Stop", stop).build())
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    /** One connection to one PC. */
    private inner class Session(val pairing: Pairing) {
        private val stopped = AtomicBoolean(false)
        @Volatile var connected = false
        @Volatile private var lastRequest = System.currentTimeMillis()
        private var socket: Socket? = null
        private var channel: Channel? = null
        private var network: Network? = null
        private var localIp: String? = null
        private val media = MediaIndex(this@ForklogService)
        private val uploads = Uploads(contentResolver)
        private val installer = Installer(this@ForklogService)
        private val cancelled: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        private val installing: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        private val work: ExecutorService = Executors.newFixedThreadPool(2)
        private val transfers: ExecutorService = Executors.newFixedThreadPool(2)
        private val timers: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
        private val cm = getSystemService(ConnectivityManager::class.java)!!
        private var wakeLock: PowerManager.WakeLock? = null
        private var wifiLock: WifiManager.WifiLock? = null

        private val watcher = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(n: Network) {
                if (n == network) stop("Wi-Fi disconnected")
            }

            override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                if (n == network && ipv4(lp)?.first != localIp) stop("Wi-Fi changed")
            }
        }

        fun begin() {
            ForklogState.set(ForklogState.Snapshot(ForklogState.Status.CONNECTING, pairing.pcName))
            val wifi = cm.activeNetwork?.takeIf { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
                ?: return stop("Connect to Wi-Fi first")
            val (ip, prefix) = cm.getLinkProperties(wifi)?.let { ipv4(it) } ?: return stop("No Wi-Fi address")
            if (!Pairing.sameSubnet(ip, pairing.host, prefix)) return stop("Your PC isn't on this Wi-Fi")
            network = wifi
            localIp = ip
            cm.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), watcher)
            Thread({ connectAndServe() }, "forklog-session").start()
        }

        private fun connectAndServe() {
            try {
                val s = network!!.socketFactory.createSocket() // over Wi-Fi only, even if mobile data is on
                socket = s
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(pairing.host, pairing.port), 5_000)
                s.soTimeout = 10_000
                val ch = Channel.phone(BufferedInputStream(s.getInputStream(), 64 * 1024), BufferedOutputStream(s.getOutputStream(), 64 * 1024), pairing.key)
                channel = ch
                ch.sendJson(JSONObject().put("t", "hello").put("v", 1).put("device", Build.MODEL).put("app", appVersion()).toString())
                val welcome = ch.read() as? Channel.Json
                if (welcome == null || JSONObject(welcome.text).optString("t") != "welcome") throw ForklogError("bad_request", "PC didn't answer")
                s.soTimeout = 90_000 // the PC answers our pings, so 90 s of silence means it's gone
                connected = true
                lastRequest = System.currentTimeMillis()
                holdLocks()
                ForklogState.set(ForklogState.Snapshot(ForklogState.Status.CONNECTED, pairing.pcName))
                refreshNotification(this)
                timers.scheduleWithFixedDelay({ tick() }, 30, 30, TimeUnit.SECONDS)
                while (!stopped.get()) handle(ch, ch.read())
            } catch (e: Exception) {
                if (!stopped.get()) {
                    Log.i(TAG, "session ended: ${e.javaClass.simpleName}")
                    val why = reason(e)
                    stop(if (connected) "Connection to ${pairing.pcName} lost ($why)" else "Couldn't connect to ${pairing.pcName} ($why). Scan a fresh code from the PC.")
                }
            }
        }

        private fun tick() {
            if (System.currentTimeMillis() - lastRequest > IDLE_MS) return stop("Stopped after 15 idle minutes")
            try { channel?.sendJson("""{"t":"ping"}""") } catch (_: Exception) { stop("Connection to ${pairing.pcName} lost") }
        }

        private fun handle(ch: Channel, frame: Channel.Frame) {
            if (frame is Channel.Chunk) {
                lastRequest = System.currentTimeMillis()
                try { uploads.write(frame.id, frame.data) || installer.write(frame.id, frame.data) } catch (e: ForklogError) { error(ch, frame.id, e) }
                return
            }
            val msg = JSONObject((frame as Channel.Json).text)
            val t = msg.optString("t")
            if (t == "pong") return
            lastRequest = System.currentTimeMillis()
            val id = msg.optInt("id", -1)
            when (t) {
                "sources" -> work.execute { guarded(ch, id) { sources(ch, id) } }
                "list" -> work.execute { guarded(ch, id) { list(ch, id, msg) } }
                "thumb" -> work.execute { guarded(ch, id) { thumb(ch, id, msg) } }
                "get" -> transfers.execute { guarded(ch, id) { get(ch, id, msg.optString("file")) } }
                "put" -> guarded(ch, id) { uploads.begin(id, msg.optString("name", "file"), msg.optLong("size", -1)) }
                "end" -> guarded(ch, id) {
                    if (installing.remove(id)) {
                        installer.finish(id)
                        ch.sendJson(JSONObject().put("t", "installing").put("id", id).toString())
                    } else {
                        ch.sendJson(JSONObject().put("t", "saved").put("id", id).put("name", uploads.finish(id)).toString())
                    }
                }
                // an update of Forklog itself; Android asks before installing and checks the signing key
                "install" -> guarded(ch, id) { installer.begin(id, msg.optLong("size", -1)); installing += id }
                "cancel" -> { cancelled += id; uploads.abort(id); installer.abort(id); installing -= id }
                else -> error(ch, id, ForklogError("bad_request", "Unknown request"))
            }
        }

        private inline fun guarded(ch: Channel, id: Int, block: () -> Unit) {
            try { block() } catch (e: ForklogError) { error(ch, id, e) } catch (e: Exception) {
                Log.w(TAG, "request failed: ${e.javaClass.simpleName}")
                // the exception's own text goes only to the paired PC (never to the log): Android's messages name the failing call, not file names
                error(ch, id, ForklogError("io", reason(e)))
            } finally { cancelled -= id }
        }

        private fun error(ch: Channel, id: Int, e: ForklogError) {
            if (id in cancelled) return
            try { ch.sendJson(JSONObject().put("t", "error").put("id", id).put("code", e.code).put("msg", e.message).toString()) } catch (_: Exception) {}
        }

        private fun sources(ch: Channel, id: Int) {
            val arr = JSONArray()
            media.sources().forEach { (s, n) -> arr.put(JSONObject().put("key", s.key).put("label", s.label).put("count", n)) }
            ch.sendJson(JSONObject().put("t", "sources").put("id", id).put("sources", arr).toString())
        }

        private fun list(ch: Channel, id: Int, msg: JSONObject) {
            val type = msg.optString("type").takeIf { it in Media.TYPES }
            val source = msg.optString("source").ifEmpty { null }
            val page = media.list(source, type, msg.optString("after").ifEmpty { null }, msg.optInt("limit", 100).coerceIn(1, 200))
            val items = JSONArray()
            page.items.forEach { e ->
                items.put(
                    JSONObject().put("id", e.id.toString()).put("name", e.name).put("size", e.size).put("mime", e.mime)
                        .put("type", e.type).put("date", e.dateMs).put("source", e.source.key)
                        .apply { if (e.width > 0) put("w", e.width).put("h", e.height) },
                )
            }
            ch.sendJson(JSONObject().put("t", "list").put("id", id).put("items", items).apply { page.next?.let { put("next", it) } }.toString())
        }

        private fun thumb(ch: Channel, id: Int, msg: JSONObject) {
            val e = media.find(msg.optString("file")) ?: throw ForklogError("not_found")
            val jpeg = media.thumbnail(e, msg.optInt("size", 256).coerceIn(64, 512)) ?: throw ForklogError("none")
            if (id in cancelled) return
            var off = 0
            while (off < jpeg.size) {
                val n = minOf(Channel.MAX_CHUNK, jpeg.size - off)
                ch.sendChunk(id, jpeg.copyOfRange(off, off + n))
                off += n
            }
            ch.sendJson(JSONObject().put("t", "done").put("id", id).put("mime", "image/jpeg").toString())
        }

        private fun get(ch: Channel, id: Int, file: String) {
            val e = media.find(file) ?: throw ForklogError("not_found")
            val input = contentResolver.openInputStream(e.uri) ?: throw ForklogError("not_found")
            ch.sendJson(JSONObject().put("t", "meta").put("id", id).put("name", e.name).put("size", e.size).put("mime", e.mime).toString())
            input.use {
                val buf = ByteArray(Channel.MAX_CHUNK)
                while (true) {
                    if (id in cancelled || stopped.get()) return
                    val n = it.read(buf)
                    if (n < 0) break
                    if (n > 0) ch.sendChunk(id, buf, n)
                    lastRequest = System.currentTimeMillis() // a long download isn't "idle"
                }
            }
            ch.sendJson(JSONObject().put("t", "done").put("id", id).toString())
        }

        private fun holdLocks() {
            wakeLock = getSystemService(PowerManager::class.java)!!.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "forklog:session").apply { acquire(4 * 60 * 60 * 1000L) }
            @Suppress("DEPRECATION")
            wifiLock = getSystemService(WifiManager::class.java)!!.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "forklog:session").apply { acquire() }
        }

        /** Safe from any thread, and only the first call counts. */
        fun stop(reason: String, notify: Boolean = true) {
            if (!stopped.compareAndSet(false, true)) return
            try { cm.unregisterNetworkCallback(watcher) } catch (_: Exception) {}
            timers.shutdownNow()
            work.shutdownNow()
            transfers.shutdownNow()
            wakeLock?.let { if (it.isHeld) it.release() }
            wifiLock?.let { if (it.isHeld) it.release() }
            Thread({
                try { channel?.sendJson(JSONObject().put("t", "bye").put("reason", reason).toString()) } catch (_: Exception) {}
                try { socket?.close() } catch (_: Exception) {}
                uploads.abortAll()
                installer.abortAll()
            }, "forklog-stop").start()
            if (session !== this) return
            if (notify) finish(reason) else {
                session = null
                ForklogState.set(ForklogState.Snapshot(ForklogState.Status.OFF, message = reason))
            }
        }
    }

    companion object {
        private const val TAG = "Forklog"
        private const val CHANNEL = "forklog"
        private const val NOTIFICATION_ID = 1
        private const val IDLE_MS = 15 * 60 * 1000L
        const val ACTION_START = "com.aardapeker.forklog.START"
        const val ACTION_STOP = "com.aardapeker.forklog.STOP"
        private const val ACTION_RENOTIFY = "com.aardapeker.forklog.RENOTIFY"
        private const val EXTRA_QR = "qr"

        fun start(ctx: Context, qr: String) =
            ctx.startForegroundService(Intent(ctx, ForklogService::class.java).setAction(ACTION_START).putExtra(EXTRA_QR, qr))

        private fun Context.appVersion(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) { "?" }

        fun stop(ctx: Context) = ctx.startService(Intent(ctx, ForklogService::class.java).setAction(ACTION_STOP))

        /** Short, human cause of a failure, e.g. "connection refused" or "IllegalArgumentException: …". */
        fun reason(e: Throwable): String = when (e) {
            is java.net.ConnectException -> "connection refused"
            is java.net.SocketTimeoutException -> "timed out"
            is java.net.NoRouteToHostException -> "no route to the PC"
            is javax.crypto.AEADBadTagException -> "wrong or old code"
            is java.io.EOFException -> "the PC closed the connection"
            else -> "${e.javaClass.simpleName}: ${e.message ?: "no details"}".take(300)
        }

        /** (address, prefix length) of the Wi-Fi's IPv4 address. */
        fun ipv4(lp: LinkProperties): Pair<String, Int>? =
            lp.linkAddresses.firstOrNull { it.address is Inet4Address }?.let { it.address.hostAddress!! to it.prefixLength }
    }
}
