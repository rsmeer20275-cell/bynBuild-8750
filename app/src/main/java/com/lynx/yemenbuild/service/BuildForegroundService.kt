package com.lynx.yemenbuild.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.lynx.yemenbuild.MainActivity
import com.lynx.yemenbuild.R
import com.lynx.yemenbuild.network.GitHubClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BuildForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "yemenbuild_bg_channel"
        const val NOTIF_ID = 701
        const val ACTION_START_BUILD = "START_BUILD"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_OWNER = "owner"
        const val EXTRA_REPO = "repo"
        const val EXTRA_ZIP_URI = "zip_uri"
        const val EXTRA_AUTO_DL = "auto_dl"
        const val EXTRA_BATCH_PUSH = "batch_push"

        @Volatile var liveStatus = "جاهز"
        @Volatile var liveProgress = 0
        @Volatile var isWorking = false
        var onStatusChanged: ((String, Int, Boolean) -> Unit)? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "YemenBuild Background", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START_BUILD) return START_NOT_STICKY
        val token = intent.getStringExtra(EXTRA_TOKEN) ?: return START_NOT_STICKY
        val owner = intent.getStringExtra(EXTRA_OWNER) ?: return START_NOT_STICKY
        val repo = intent.getStringExtra(EXTRA_REPO) ?: return START_NOT_STICKY
        val uriStr = intent.getStringExtra(EXTRA_ZIP_URI) ?: return START_NOT_STICKY
        val zipUri = Uri.parse(uriStr)
        val autoDl = intent.getBooleanExtra(EXTRA_AUTO_DL, true)
        val batchPush = intent.getBooleanExtra(EXTRA_BATCH_PUSH, true)

        acquireWakeLock()
        isWorking = true
        updateStatus("⏳ جاري الرفع والبناء في الخلفية...", 5)
        startForeground(NOTIF_ID, buildNotif(liveStatus, 5))

        scope.launch {
            try {
                var repoRes = GitHubClient.ensureRepo(token, repo)
                var retryIdx = 0
                while (repoRes.isFailure && retryIdx < 3) {
                    retryIdx++
                    updateStatus("🔄 تذبذب في الشبكة، إعادة المحاولة ($retryIdx/3)...", 6)
                    delay(2000L * retryIdx)
                    repoRes = GitHubClient.ensureRepo(token, repo)
                }
                if (repoRes.isFailure) {
                    finishWith("❌ تعذر إنشاء المستودع: ${repoRes.exceptionOrNull()?.message}", 0)
                    return@launch
                }
                val zipBytes = contentResolver.openInputStream(zipUri)?.use { it.readBytes() }
                if (zipBytes == null) {
                    finishWith("❌ تعذر قراءة ملف ZIP", 0)
                    return@launch
                }
                val pushRes = if (batchPush) {
                    GitHubClient.pushZipBatchAtomic(token, owner, repo, zipBytes) { msg, pct -> updateStatus(msg, pct) }
                } else {
                    GitHubClient.pushZipToRepo(token, owner, repo, zipBytes) { msg, pct -> updateStatus(msg, pct) }
                }
                if (pushRes.isFailure) {
                    finishWith("❌ ${pushRes.exceptionOrNull()?.message}", 0)
                    return@launch
                }
                updateStatus("✅ تم رفع ${pushRes.getOrDefault(0)} ملف! جاري بدء GitHub Actions...", 52)
                repeat(60) {
                    delay(7000)
                    if (!isNetworkAvailable()) {
                        updateStatus("📡 انقطع الاتصال — بانتظار عودة الإنترنت للاستكمال...", liveProgress)
                        while (!isNetworkAvailable() && isWorking) {
                            delay(3000)
                        }
                        updateStatus("🌐 عاد الاتصال! جاري استكمال متابعة البناء...", liveProgress)
                    }
                    val info = GitHubClient.getDetailedRunProgress(token, owner, repo).getOrNull()
                    if (info != null) {
                        if (info.status == "completed") {
                            if (info.conclusion == "success") {
                                saveHistoryEntry(repo, "نجح ✅")
                                if (autoDl) {
                                    updateStatus("⬇️ اكتمل البناء! جاري التنزيل التلقائي للـ APK...", 98)
                                    val apkRes = GitHubClient.downloadLatestApk(token, owner, repo, cacheDir)
                                    apkRes.onSuccess { f ->
                                        getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE).edit().putString("last_apk_path", f.absolutePath).apply()
                                        finishWith("🎉 اكتمل البناء وتم تنزيل الـ APK تلقائياً! اضغط «تنزيل وتثبيت APK» للتثبيت.", 100)
                                    }.onFailure {
                                        finishWith("🎉 اكتمل البناء بنجاح (100%)! اضغط «تنزيل وتثبيت APK».", 100)
                                    }
                                } else {
                                    finishWith("🎉 اكتمل البناء بنجاح (100%)! اضغط «تنزيل وتثبيت APK».", 100)
                                }
                            } else {
                                saveHistoryEntry(repo, "فشل ❌")
                                finishWith("❌ فشل البناء (${info.conclusion}):\n\n${info.failureDetails}", 100)
                            }
                            return@launch
                        } else {
                            updateStatus("🔄 ${info.currentStep} (${info.progressPct}%)", info.progressPct)
                        }
                    }
                }
                finishWith("⏳ ما زال البناء قيد التنفيذ على GitHub — اضغط تحديث الحالة.", 90)
            } catch (e: Exception) {
                finishWith("❌ ${e.message}", 0)
            }
        }
        return START_STICKY
    }

    private fun updateStatus(msg: String, pct: Int = liveProgress) {
        liveStatus = msg
        liveProgress = pct
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotif(msg.lines().firstOrNull() ?: msg, pct))
        onStatusChanged?.invoke(msg, pct, isWorking)
    }

    private fun finishWith(msg: String, pct: Int = 100) {
        isWorking = false
        updateStatus(msg, pct)
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun buildNotif(text: String, pct: Int): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_build_logo)
            .setContentTitle("YemenBuild ⚡ ($pct%)")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(isWorking)
        if (isWorking) b.setProgress(100, pct, false)
        return b.build()
    }

    private fun saveHistoryEntry(repo: String, status: String) {
        val prefs = getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE)
        val prev = prefs.getString("build_history", "") ?: ""
        val time = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())
        val updated = "$time • $repo • $status\n$prev".lines().take(25).joinToString("\n")
        prefs.edit().putString("build_history", updated).apply()
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) { true }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YemenBuild::BgLock").apply {
                acquire(25 * 60 * 1000L)
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "YemenBuild::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }
}
