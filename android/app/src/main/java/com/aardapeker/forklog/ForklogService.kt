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
            ACTION_SCREEN -> session?.screenAnswer(
                intent.getIntExtra(EXTRA_CODE, 0),
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(EXTRA_DATA),
            )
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
        val text = when {
            s.sharing -> "Showing your screen on ${s.pairing.pcName}"
            s.connected -> "Connected to ${s.pairing.pcName}"
            else -> "Connecting to ${s.pairing.pcName}…"
        }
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
        @Volatile private var screenRequest: Int? = null
        @Volatile private var screen: ScreenStream? = null
        val sharing get() = screen != null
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
                // small, so slow Wi-Fi makes the screen encoder drop frames instead of queueing seconds of video
                s.sendBufferSize = 256 * 1024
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
            if (sharing) lastRequest = System.currentTimeMillis() // watching the screen isn't idle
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
                "input" -> guarded(ch, id) {
                    control(msg)
                    ch.sendJson(JSONObject().put("t", "ok").put("id", id).toString())
                }
                "screen" -> if (msg.optBoolean("on")) askScreen(ch, id) else if (id == screenRequest) stopScreen("Stopped from the PC")
                "cancel" -> {
                    cancelled += id
                    uploads.abort(id)
                    installer.abort(id)
                    installing -= id
                    if (id == screenRequest) stopScreen("Stopped from the PC")
                }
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

        // ---- screen (phase 2)

        /** Android needs the user's OK for every capture: a notification (and the app, if it's in front) asks for it. */
        private fun askScreen(ch: Channel, id: Int) {
            stopScreen(null)
            screenRequest = id
            ch.sendJson(JSONObject().put("t", "screen").put("id", id).put("state", "asking").toString())
            val consent = Intent(this@ForklogService, ScreenConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { startActivity(consent) } catch (_: Exception) {} // works when Forklog is on screen
            val nm = getSystemService(NotificationManager::class.java)!!
            nm.createNotificationChannel(NotificationChannel(SCREEN_CHANNEL, "Screen requests from the PC", NotificationManager.IMPORTANCE_HIGH))
            nm.notify(
                SCREEN_NOTIFICATION,
                Notification.Builder(this@ForklogService, SCREEN_CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_forklog)
                    .setContentTitle("${pairing.pcName} wants to see your screen")
                    .setContentText("Tap to allow it")
                    .setContentIntent(PendingIntent.getActivity(this@ForklogService, 3, consent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                    .setAutoCancel(true)
                    .build(),
            )
        }

        fun screenAnswer(code: Int, data: Intent?) {
            getSystemService(NotificationManager::class.java)!!.cancel(SCREEN_NOTIFICATION)
            val id = screenRequest ?: return
            val ch = channel ?: return
            // this runs on the main thread, where Android forbids network writes: replies go through [work]
            if (code != android.app.Activity.RESULT_OK || data == null) {
                screenRequest = null
                later { error(ch, id, ForklogError("denied", "Not allowed on the phone")) }
                return
            }
            try {
                // Android 14+: the mediaProjection type is added after the user's OK, before the projection is made
                startForeground(
                    NOTIFICATION_ID, notification("Showing your screen on ${pairing.pcName}"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
                val projection = getSystemService(android.media.projection.MediaProjectionManager::class.java)!!.getMediaProjection(code, data)
                    ?: throw ForklogError("denied", "Android didn't allow the capture")
                val s = ScreenStream(
                    this@ForklogService, projection,
                    // the size must reach the PC before the first frame, so the encoder thread sends it
                    onReady = { w, h -> ch.sendJson(JSONObject().put("t", "screen").put("id", id).put("state", "on").put("w", w).put("h", h).toString()) },
                    send = { ch.sendChunk(id, it) },
                    onEnd = { reason -> stopScreen(reason) },
                )
                screen = s
                s.start()
                refreshNotification(this)
            } catch (e: Exception) {
                Log.w(TAG, "screen failed: ${e.javaClass.simpleName}")
                stopScreen(null)
                later { error(ch, id, e as? ForklogError ?: ForklogError("io", "Couldn't start the screen: ${reason(e)}")) }
            }
        }

        /** Ends sharing; tells the PC why unless [reason] is null. */
        private fun stopScreen(reason: String?) {
            val s = screen
            screen = null
            s?.stop()
            val id = screenRequest
            screenRequest = null
            if (id != null && reason != null) {
                later { channel?.sendJson(JSONObject().put("t", "done").put("id", id).put("reason", reason).toString()) }
            }
            if (s != null && !stopped.get()) {
                // drop the mediaProjection type again
                try {
                    startForeground(NOTIFICATION_ID, notification("Connected to ${pairing.pcName}"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                } catch (_: Exception) {}
            }
        }

        // ---- control (phase 3)

        /** A tap, swipe, scroll, system button or text from the PC. Only while the screen is shared, so it's always visible. */
        private fun control(msg: JSONObject) {
            val s = screen ?: throw ForklogError("no_screen", "Share the screen first, then control it")
            val c = ForklogControl.get()
            when (msg.optString("a")) {
                "tap" -> point(c, s, msg, "x", "y")?.let { (x, y) -> c.tap(x, y) }
                "long" -> point(c, s, msg, "x", "y")?.let { (x, y) -> c.tap(x, y, 650) }
                "swipe" -> {
                    val a = point(c, s, msg, "x", "y") ?: return
                    val b = point(c, s, msg, "x2", "y2") ?: return
                    c.swipe(a.first, a.second, b.first, b.second, msg.optLong("ms", 300))
                }
                "scroll" -> {
                    val (x, y) = point(c, s, msg, "x", "y") ?: return
                    val h = c.screenSize().second.toFloat()
                    // wheel down (dy > 0) shows what's further down: the finger moves up
                    val to = (y - Integer.signum(msg.optInt("dy")) * h * 0.22f).coerceIn(1f, h - 1f)
                    c.swipe(x, y, x, to, 220)
                }
                "key" -> c.key(msg.optString("k"))
                "text" -> c.type(msg.optString("s").take(4000))
                else -> throw ForklogError("bad_request", "Unknown input")
            }
        }

        /**
         * A point given as 0..1 of the video → real screen pixels. The video keeps its size when the phone rotates,
         * so the picture is letterboxed inside it; this undoes that. Null for points on the black bars.
         */
        private fun point(c: ForklogControl, s: ScreenStream, msg: JSONObject, kx: String, ky: String): Pair<Float, Float>? {
            val (dw, dh) = c.screenSize()
            val sw = s.width.toFloat()
            val sh = s.height.toFloat()
            val scale = minOf(sw / dw, sh / dh)
            val ox = (sw - dw * scale) / 2
            val oy = (sh - dh * scale) / 2
            val x = (msg.optDouble(kx, -1.0).toFloat() * sw - ox) / scale
            val y = (msg.optDouble(ky, -1.0).toFloat() * sh - oy) / scale
            if (x < 0 || y < 0 || x > dw || y > dh) return null
            return x to y
        }

        /** Off the calling thread (which may be the main thread), ignoring a session that's already closing. */
        private fun later(block: () -> Unit) {
            try { work.execute { try { block() } catch (_: Exception) {} } } catch (_: Exception) {}
        }

        private fun holdLocks() {
            wakeLock = getSystemService(PowerManager::class.java)!!.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "forklog:session").apply { acquire(4 * 60 * 60 * 1000L) }
            @Suppress("DEPRECATION")
            wifiLock = getSystemService(WifiManager::class.java)!!.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "forklog:session").apply { acquire() }
        }

        /** Safe from any thread, and only the first call counts. */
        fun stop(reason: String, notify: Boolean = true) {
            if (!stopped.compareAndSet(false, true)) return
            screen?.stop()
            screen = null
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
        const val ACTION_SCREEN = "com.aardapeker.forklog.SCREEN"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val SCREEN_CHANNEL = "screen"
        private const val SCREEN_NOTIFICATION = 3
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
