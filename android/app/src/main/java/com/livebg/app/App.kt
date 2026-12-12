package com.livebg.app

import android.Manifest
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.widget.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("live", Context.MODE_PRIVATE)
    fun get(c: Context, k: String): String = sp(c).getString(k, "") ?: ""
    fun put(c: Context, k: String, v: String) = sp(c).edit().putString(k, v).apply()
    fun auto(c: Context): Boolean = sp(c).getBoolean("auto", true)
    fun setAuto(c: Context, v: Boolean) = sp(c).edit().putBoolean("auto", v).apply()
}

object Api {
    fun call(c: Context, method: String, path: String, body: JSONObject? = null): JSONObject {
        val base = Prefs.get(c, "server").trim().trimEnd('/')
        val conn = URL(base + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.setRequestProperty("x-api-key", Prefs.get(c, "apikey").trim())
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.readText() ?: "{}"
            if (code !in 200..299) throw Exception("HTTP $code: $text")
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}

class LiveService : Service() {

    companion object {
        const val ACTION_STOP = "com.livebg.app.STOP_LIVE"
        const val CH = "live_status"
        const val NID = 1
        @Volatile var running = false

        fun start(c: Context) {
            c.startForegroundService(Intent(c, LiveService::class.java))
        }

        fun describe(s: JSONObject): String = when (s.optString("state")) {
            "live" -> "LIVE • " + fmt(s.optLong("uptimeSec"))
            "starting" -> "Starting…"
            "reconnecting" -> "Reconnecting to YouTube… (retry " + s.optInt("restarts") + ")"
            else -> "Live is OFF"
        }

        private fun fmt(sec: Long): String =
            String.format("%d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60)
    }

    @Volatile private var alive = false
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CH, "Live status", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopLiveFromNotification()
            return START_STICKY
        }
        val n = build("Starting…")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NID, n)
        }
        if (!alive) {
            alive = true
            running = true
            acquireLocks()
            Thread { loop() }.start()
        }
        return START_STICKY
    }

    private fun loop() {
        var fails = 0
        while (alive) {
            var wait = 10_000L
            try {
                val s = Api.call(this, "GET", "/status")
                fails = 0
                show(describe(s))
                if (s.optString("state") == "offline") {
                    shutdown()
                    return
                }
            } catch (e: Exception) {
                fails++
                show("No internet/server – Reconnecting… ($fails)")
                wait = minOf(60_000L, 5_000L * (1L shl minOf(fails - 1, 4)))
            }
            try { Thread.sleep(wait) } catch (e: InterruptedException) { return }
        }
    }

    private fun stopLiveFromNotification() {
        Thread {
            try {
                Api.call(this, "POST", "/stop")
                shutdown()
            } catch (e: Exception) {
                show("Stop failed – check internet, tap Stop Live again")
            }
        }.start()
    }

    private fun shutdown() {
        alive = false
        running = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!Prefs.auto(this)) {
            alive = false
            running = false
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        alive = false
        running = false
        try { wake?.release() } catch (e: Exception) {}
        try { wifi?.release() } catch (e: Exception) {}
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "livebg:wake").also { it.acquire() }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "livebg:wifi").also { it.acquire() }
    }

    private fun show(text: String) {
        getSystemService(NotificationManager::class.java).notify(NID, build(text))
    }

    private fun build(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, LiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val action = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop Live", stop
        ).build()
        return Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("YouTube Live")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(action)
            .build()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs.auto(c) || Prefs.get(c, "server").isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
        try { LiveService.start(c) } catch (e: Exception) {}
    }
}

class MainActivity : Activity() {
    private lateinit var status: TextView
    private val h = Handler(Looper.getMainLooper())
    private val fields = LinkedHashMap<String, EditText>()
    private var polling = false

    private val poll = object : Runnable {
        override fun run() {
            if (!polling) return
            refresh()
            h.postDelayed(this, 3000)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 60, 40, 40)
        }
        status = TextView(this).apply { textSize = 20f; text = "Status: …" }
        root.addView(status)

        addField(root, "server", "Server URL (https://yt-nm8d.onrender.com)")
        addField(root, "apikey", "API Key")
        addField(root, "rtmp", "YouTube Stream URL/Key (rtmp://a.rtmp.youtube.com/live2/KEY)")
        addField(root, "source", "Video link (direct .mp4 URL)")

        val sw = Switch(this).apply {
            text = "Auto Live After Close"
            isChecked = Prefs.auto(this@MainActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setAuto(this@MainActivity, v) }
        }
        root.addView(sw)

        root.addView(Button(this).apply {
            text = "Start Live"
            setOnClickListener { startLive() }
        })
        root.addView(Button(this).apply {
            text = "Stop Live"
            setOnClickListener { stopLive() }
        })
        root.addView(Button(this).apply {
            text = "Battery Optimization: Allow"
            setOnClickListener { batterySettings() }
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun addField(root: LinearLayout, key: String, hint: String) {
        val e = EditText(this).apply {
            this.hint = hint
            setText(Prefs.get(this@MainActivity, key))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        fields[key] = e
        root.addView(e)
    }

    private fun saveFields() {
        fields.forEach { (k, e) -> Prefs.put(this, k, e.text.toString().trim()) }
    }

    private fun toast(m: String) = runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_LONG).show() }

    private fun startLive() {
        saveFields()
        val body = JSONObject()
            .put("rtmpUrl", Prefs.get(this, "rtmp"))
            .put("sourceUrl", Prefs.get(this, "source"))
        Thread {
            try {
                Api.call(this, "POST", "/start", body)
                runOnUiThread { LiveService.start(this) }
                toast("Live started")
            } catch (e: Exception) {
                toast("Start failed: " + e.message)
            }
        }.start()
    }

    private fun stopLive() {
        saveFields()
        Thread {
            try {
                Api.call(this, "POST", "/stop")
                runOnUiThread { stopService(Intent(this, LiveService::class.java)) }
                toast("Live stopped")
            } catch (e: Exception) {
                toast("Stop failed (live still running): " + e.message)
            }
        }.start()
    }

    private fun batterySettings() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } else {
            toast("Already allowed. On Xiaomi/Oppo/Vivo also enable Autostart and 'No restrictions'.")
        }
    }

    private fun refresh() {
        saveFields()
        Thread {
            try {
                val s = Api.call(this, "GET", "/status")
                val txt = LiveService.describe(s)
                val err = s.optString("lastError")
                runOnUiThread {
                    status.text = "Status: $txt" + if (err.isNotEmpty() && s.optString("state") != "live") "\n$err" else ""
                    if (s.optString("state") != "offline" && !LiveService.running && Prefs.auto(this)) {
                        LiveService.start(this)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Status: No internet/server – Reconnecting…" }
            }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        polling = true
        h.post(poll)
    }

    override fun onPause() {
        polling = false
        h.removeCallbacks(poll)
        super.onPause()
    }
}
