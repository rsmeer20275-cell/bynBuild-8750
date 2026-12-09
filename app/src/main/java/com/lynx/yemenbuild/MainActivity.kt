package com.lynx.yemenbuild

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.lynx.yemenbuild.service.BuildForegroundService
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.lynx.yemenbuild.databinding.ActivityMainBinding
import com.lynx.yemenbuild.network.GitHubClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var githubToken = ""
    private var githubUser = ""
    private var clientId = ""
    private var aiApiKey = ""
    private var selectedZipUri: Uri? = null

    private val pickZipLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedZipUri = uri
            lifecycleScope.launch {
                val checkMsg = withContext(Dispatchers.IO) {
                    val b = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    if (b != null) GitHubClient.validateZipBytes(b) else "تعذر فحص الملف"
                }
                binding.tvSelectedZip.text = "الملف: ${uri.lastPathSegment ?: "project.zip"}\n$checkMsg"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabBuild.visibility = if (item.itemId == R.id.nav_build) View.VISIBLE else View.GONE
            binding.tabTools.visibility = if (item.itemId == R.id.nav_tools) View.VISIBLE else View.GONE
            binding.tabSettings.visibility = if (item.itemId == R.id.nav_settings) View.VISIBLE else View.GONE
            true
        }

        val prefs = getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE)
        githubToken = prefs.getString("gh_token", "") ?: ""
        githubUser = prefs.getString("gh_user", "") ?: ""
        clientId = prefs.getString("gh_client_id", "") ?: ""
        aiApiKey = prefs.getString("ai_api_key", "") ?: ""
        binding.etAiApiKey.setText(aiApiKey)
        binding.etGithubToken.setText(githubToken)
        binding.etGithubClientId.setText(clientId)
        updateAccountBadge()

        binding.btnOAuthLogin.setOnClickListener {
            val cid = binding.etGithubClientId.text.toString().trim()
            if (cid.isEmpty()) {
                Toast.makeText(this, "أدخل Client ID من GitHub OAuth Apps أو استخدم Token بالأسفل", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            clientId = cid
            prefs.edit().putString("gh_client_id", cid).apply()
            lifecycleScope.launch {
                val res = GitHubClient.startDeviceFlow(cid)
                res.onSuccess { dc ->
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("ربط حساب GitHub")
                        .setMessage("انسخ هذا الرمز وأدخله في صفحة GitHub التي ستفتح الآن:\n\n${dc.userCode}")
                        .setPositiveButton("فتح GitHub") { _, _ ->
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(dc.verificationUri)))
                            pollForToken(cid, dc.deviceCode, dc.intervalSec)
                        }
                        .show()
                }.onFailure { err ->
                    Toast.makeText(this@MainActivity, "❌ ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.btnGetFreeAiKey.setOnClickListener {
            val sites = arrayOf(
                "✨ Google AI Studio (Gemini - مجاني بدون بطاقة)",
                "⚡ Groq Console (سريع جداً - مجاني بدون بطاقة)",
                "🌐 OpenRouter (:free - مجاني بدون بطاقة)",
                "🟢 NVIDIA NIM (مفتاح تجريبي مجاني)"
            )
            val urls = arrayOf(
                "https://aistudio.google.com/apikey",
                "https://console.groq.com/keys",
                "https://openrouter.ai/keys",
                "https://build.nvidia.com/"
            )
            AlertDialog.Builder(this)
                .setTitle("🔑 اختر منصة مجانية للحصول على مفتاح")
                .setItems(sites) { _, which ->
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(urls[which])))
                    Toast.makeText(this, "انسخ المفتاح ثم ألصقه في خانة مفتاح AI واضغط حفظ", Toast.LENGTH_LONG).show()
                }
                .setNegativeButton("إغلاق", null)
                .show()
        }

        binding.btnSaveToken.setOnClickListener {
            aiApiKey = binding.etAiApiKey.text.toString().trim()
            getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE).edit().putString("ai_api_key", aiApiKey).apply()
            val t = binding.etGithubToken.text.toString().trim()
            if (t.isEmpty()) return@setOnClickListener
            githubToken = t
            lifecycleScope.launch {
                val res = GitHubClient.getUsername(t)
                res.onSuccess { user ->
                    githubUser = user
                    prefs.edit().putString("gh_token", t).putString("gh_user", user).apply()
                    updateAccountBadge()
                    Toast.makeText(this@MainActivity, "✅ تم ربط حساب @$user", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(this@MainActivity, "❌ فشل التحقق: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.btnPickZip.setOnClickListener {
            pickZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
        }

        BuildForegroundService.onStatusChanged = { msg, pct, working ->
            runOnUiThread {
                binding.tvBuildLog.text = msg
                binding.progressBuild.isIndeterminate = false
                binding.progressBuild.progress = pct
                binding.tvProgressPercent.text = "$pct%"
                val vis = if (working || pct > 0) View.VISIBLE else View.GONE
                binding.progressBuild.visibility = vis
                binding.tvProgressPercent.visibility = vis
            }
        }
        if (BuildForegroundService.isWorking) {
            binding.tvBuildLog.text = BuildForegroundService.liveStatus
            binding.progressBuild.progress = BuildForegroundService.liveProgress
            binding.tvProgressPercent.text = "${BuildForegroundService.liveProgress}%"
            binding.progressBuild.visibility = View.VISIBLE
            binding.tvProgressPercent.visibility = View.VISIBLE
        }

        binding.btnCopyErrorLog.setOnClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("yemenbuild_log", binding.tvBuildLog.text.toString()))
            Toast.makeText(this, "تم نسخ السجل", Toast.LENGTH_SHORT).show()
        }

        binding.btnBatteryBypass.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                    startActivity(i)
                } else {
                    Toast.makeText(this, "✅ التطبيق مستثنى بالفعل من توفير البطارية", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnUploadAndBuild.setOnClickListener {
            val uri = selectedZipUri
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank()) {
                Toast.makeText(this, "اربط حساب GitHub أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (uri == null || repo.isEmpty()) {
                Toast.makeText(this, "اختر ملف ZIP واكتب اسم المستودع", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
            val svcIntent = Intent(this, BuildForegroundService::class.java).apply {
                action = BuildForegroundService.ACTION_START_BUILD
                putExtra(BuildForegroundService.EXTRA_TOKEN, githubToken)
                putExtra(BuildForegroundService.EXTRA_OWNER, githubUser)
                putExtra(BuildForegroundService.EXTRA_REPO, repo)
                putExtra(BuildForegroundService.EXTRA_ZIP_URI, uri.toString())
                putExtra(BuildForegroundService.EXTRA_AUTO_DL, binding.switchAutoDownload.isChecked)
                putExtra(BuildForegroundService.EXTRA_BATCH_PUSH, binding.switchBatchPush.isChecked)
            }
            saveRecentRepo(repo)
            ContextCompat.startForegroundService(this, svcIntent)
            Toast.makeText(this, "🚀 بدأ البناء في الخلفية بدون انقطاع", Toast.LENGTH_SHORT).show()
        }

        binding.btnCheckBuild.setOnClickListener {
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return@setOnClickListener
            lifecycleScope.launch {
                val res = GitHubClient.getDetailedRunProgress(githubToken, githubUser, repo)
                res.onSuccess { info ->
                    binding.progressBuild.visibility = View.VISIBLE
                    binding.tvProgressPercent.visibility = View.VISIBLE
                    binding.progressBuild.progress = info.progressPct
                    binding.tvProgressPercent.text = "${info.progressPct}%"
                    binding.tvBuildLog.text = when {
                        info.conclusion == "failure" -> "❌ فشل البناء:\n\n${info.failureDetails}"
                        info.conclusion == "success" -> "🎉 اكتمل البناء بنجاح (100%)!"
                        else -> "🔄 ${info.currentStep} (${info.progressPct}%)"
                    }
                }.onFailure { err ->
                    binding.tvBuildLog.text = "❌ ${err.message}"
                }
            }
        }

        binding.btnProjectProfiles.setOnClickListener {
            val saved = getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE).getStringSet("recent_repos", emptySet())?.toList().orEmpty()
            if (saved.isEmpty()) {
                Toast.makeText(this, "لم تحفظ مشاريع بعد — ارفع مشروعاً ليُحفظ تلقائياً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this).setTitle("📌 مشاريعي المحفوظة").setItems(saved.toTypedArray()) { _, i ->
                binding.etRepoName.setText(saved[i])
            }.show()
        }

        binding.btnCustomizeZip.setOnClickListener {
            val uri = selectedZipUri
            if (uri == null) { Toast.makeText(this, "اختر ملف ZIP أولاً", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            val box = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(40, 20, 40, 10) }
            val etName = android.widget.EditText(this).apply { hint = "اسم التطبيق الجديد (اختياري)" }
            val etId = android.widget.EditText(this).apply { hint = "معرّف الحزمة مثل com.myapp.app (اختياري)" }
            box.addView(etName); box.addView(etId)
            AlertDialog.Builder(this).setTitle("🏷️ تعديل الاسم والحزمة قبل البناء").setView(box)
                .setPositiveButton("تطبيق") { _, _ ->
                    val patched = patchZipCustomization(uri, etName.text.toString().trim(), etId.text.toString().trim(), binding.switchBuildAab.isChecked)
                    selectedZipUri = Uri.fromFile(patched)
                    binding.tvSelectedZip.text = "✅ تم تجهيز النسخة المعدلة جاهزة للرفع!"
                }.setNegativeButton("إلغاء", null).show()
        }

        binding.btnPickRepo.setOnClickListener {
            if (githubToken.isBlank()) { Toast.makeText(this, "اربط حساب GitHub أولاً", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            lifecycleScope.launch {
                val res = GitHubClient.listUserRepos(githubToken)
                res.onSuccess { repos ->
                    if (repos.isEmpty()) { Toast.makeText(this@MainActivity, "لا توجد مستودعات", Toast.LENGTH_SHORT).show(); return@onSuccess }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("📂 اختر مستودعاً")
                        .setItems(repos.toTypedArray()) { _, i -> binding.etRepoName.setText(repos[i]) }
                        .show()
                }.onFailure { Toast.makeText(this@MainActivity, "❌ ${it.message}", Toast.LENGTH_SHORT).show() }
            }
        }

        binding.btnRerunWorkflow.setOnClickListener {
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return@setOnClickListener
            lifecycleScope.launch {
                val res = GitHubClient.rerunLatestWorkflow(githubToken, githubUser, repo)
                Toast.makeText(this@MainActivity, res.getOrElse { "❌ ${it.message}" }, Toast.LENGTH_LONG).show()
            }
        }

        binding.btnAiExplainError.setOnClickListener {
            val log = binding.tvBuildLog.text.toString()
            if (log.isBlank()) return@setOnClickListener
            Toast.makeText(this, "🤖 جاري تحليل الخطأ بالذكاء الاصطناعي...", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = GitHubClient.explainErrorWithAi(log)
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("🛠️ تشخيص وإصلاح الخطأ بالـ AI")
                    .setMessage(res.getOrElse { "❌ ${it.message}" })
                    .setPositiveButton("فتح المحرر للإصلاح ✏️") { _, _ -> showQuickEditDialog() }
                    .setNegativeButton("إغلاق", null)
                    .show()
            }
        }

        binding.btnQuickEditRepo.setOnClickListener { showQuickEditDialog() }

        binding.btnBuildHistory.setOnClickListener {
            val hist = getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE).getString("build_history", "لا يوجد سجل بعد") ?: "لا يوجد سجل بعد"
            AlertDialog.Builder(this).setTitle("📜 سجل البناءات").setMessage(hist).setPositiveButton("إغلاق", null).show()
        }

        binding.btnWebToApk.setOnClickListener { showWebToApkDialog() }

        binding.btnShareApk.setOnClickListener {
            val path = getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE).getString("last_apk_path", "") ?: ""
            val f = java.io.File(path)
            if (!f.exists()) { Toast.makeText(this, "نزّل ملف APK أولاً", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, "مشاركة APK"))
        }

        binding.btnPublishRelease.setOnClickListener {
            val repo = binding.etRepoName.text.toString().trim()
            val path = getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE).getString("last_apk_path", "") ?: ""
            val f = java.io.File(path)
            if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty() || !f.exists()) {
                Toast.makeText(this, "تأكد من ربط الحساب وتنزيل APK أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Toast.makeText(this, "🔗 جاري نشر رابط تحميل مباشر على GitHub Releases...", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = GitHubClient.publishApkRelease(githubToken, githubUser, repo, f)
                res.onSuccess { url ->
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("apk_url", url))
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("🌐 تم نشر الرابط المباشر (ونسخه)")
                        .setMessage(url)
                        .setPositiveButton("مشاركة الرابط") { _, _ ->
                            val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, url) }
                            startActivity(Intent.createChooser(i, "مشاركة رابط APK"))
                        }
                        .setNegativeButton("إغلاق", null)
                        .show()
                }.onFailure { Toast.makeText(this@MainActivity, "❌ ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }

        binding.btnFullLogViewer.setOnClickListener {
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return@setOnClickListener
            Toast.makeText(this, "🔍 جاري جلب السجل الكامل...", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = GitHubClient.fetchFullJobLogs(githubToken, githubUser, repo)
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("🔍 سجل البناء الكامل")
                    .setMessage(res.getOrElse { "❌ ${it.message}" })
                    .setPositiveButton("إغلاق", null)
                    .show()
            }
        }

        binding.btnDeleteRepo.setOnClickListener {
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("🗑️ حذف المستودع")
                .setMessage("هل تريد حذف $githubUser/$repo نهائياً من GitHub؟")
                .setPositiveButton("حذف") { _, _ ->
                    lifecycleScope.launch {
                        val res = GitHubClient.deleteRepo(githubToken, githubUser, repo)
                        Toast.makeText(this@MainActivity, if (res.isSuccess) "✅ تم حذف $repo" else "❌ ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }

        binding.btnDownloadApk.setOnClickListener {
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return@setOnClickListener
            binding.progressBuild.visibility = View.VISIBLE
            binding.tvBuildLog.text = "⬇️ جاري تنزيل ملف APK..."
            lifecycleScope.launch {
                val res = GitHubClient.downloadLatestApk(githubToken, githubUser, repo, cacheDir)
                binding.progressBuild.visibility = View.GONE
                res.onSuccess { apkFile ->
                    binding.tvBuildLog.text = "✅ تم التنزيل! جاري فتح مثبت التطبيقات..."
                    saveApkToDownloads(apkFile, "${repo}.apk")
                    getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE).edit().putString("last_apk_path", apkFile.absolutePath).apply()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                        Toast.makeText(this@MainActivity, "فعّل إذن تثبيت التطبيقات من هذا المصدر ثم اضغط تنزيل مجدداً", Toast.LENGTH_LONG).show()
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                        return@onSuccess
                    }
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", apkFile)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                }.onFailure { err ->
                    binding.tvBuildLog.text = "❌ ${err.message}"
                }
            }
        }
    }

    private fun pollForToken(cid: String, deviceCode: String, intervalSec: Int) {
        lifecycleScope.launch {
            repeat(24) {
                delay((intervalSec.coerceAtLeast(5)) * 1000L)
                val tok = GitHubClient.pollDeviceToken(cid, deviceCode)
                if (tok != null) {
                    githubToken = tok
                    binding.etGithubToken.setText(tok)
                    val uRes = GitHubClient.getUsername(tok)
                    githubUser = uRes.getOrDefault("github-user")
                    getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE).edit()
                        .putString("gh_token", tok)
                        .putString("gh_user", githubUser)
                        .apply()
                    updateAccountBadge()
                    Toast.makeText(this@MainActivity, "✅ تم الربط المباشر بحساب @$githubUser", Toast.LENGTH_LONG).show()
                    return@launch
                }
            }
        }
    }

    private fun showQuickEditDialog() {
        val repo = binding.etRepoName.text.toString().trim()
        if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return
        val etPath = android.widget.EditText(this).apply {
            hint = "مسار الملف مثل app/build.gradle.kts"
            setText("app/build.gradle.kts")
        }
        AlertDialog.Builder(this)
            .setTitle("✏️ فتح ملف من GitHub")
            .setView(etPath)
            .setPositiveButton("فتح") { _, _ ->
                val p = etPath.text.toString().trim()
                lifecycleScope.launch {
                    val res = GitHubClient.fetchRepoFile(githubToken, githubUser, repo, p)
                    res.onSuccess { (sha, content) ->
                        val etCode = android.widget.EditText(this@MainActivity).apply {
                            setText(content)
                            minLines = 10
                            textSize = 11f
                        }
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("تعديل $p")
                            .setView(etCode)
                            .setPositiveButton("حفظ وبناء") { _, _ ->
                                lifecycleScope.launch {
                                    val uRes = GitHubClient.updateRepoFile(githubToken, githubUser, repo, p, etCode.text.toString(), sha)
                                    Toast.makeText(this@MainActivity, if (uRes.isSuccess) "✅ تم التعديل وبدء البناء!" else "❌ ${uRes.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                            .setNegativeButton("إلغاء", null)
                            .show()
                    }.onFailure { Toast.makeText(this@MainActivity, "❌ ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showWebToApkDialog() {
        val repo = binding.etRepoName.text.toString().trim()
        if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) {
            Toast.makeText(this, "اربط حساب GitHub واكتب اسم المستودع أولاً", Toast.LENGTH_SHORT).show()
            return
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etName = android.widget.EditText(this).apply { hint = "اسم التطبيق (مثلاً: MySite)" }
        val etUrl = android.widget.EditText(this).apply { hint = "رابط الموقع (https://...)" }
        box.addView(etName); box.addView(etUrl)
        AlertDialog.Builder(this)
            .setTitle("🌐 تحويل موقع إلى APK")
            .setView(box)
            .setPositiveButton("إنشاء وبناء") { _, _ ->
                val appName = etName.text.toString().trim().ifEmpty { "WebApp" }
                val url = etUrl.text.toString().trim().ifEmpty { "https://google.com" }
                val zipFile = createWebToApkZip(appName, url)
                selectedZipUri = Uri.fromFile(zipFile)
                binding.tvSelectedZip.text = "تم توليد مشروع Web-to-APK: $appName"
                binding.btnUploadAndBuild.performClick()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun createWebToApkZip(appName: String, targetUrl: String): java.io.File {
        val outZip = java.io.File(cacheDir, "web_to_apk.zip")
        val files = mapOf(
            ".github/workflows/build.yml" to "name: Build\non: [push]\njobs:\n  build:\n    runs-on: ubuntu-latest\n    steps:\n      - uses: actions/checkout@v4\n      - uses: actions/setup-java@v4\n        with: { java-version: '17', distribution: 'temurin' }\n      - uses: gradle/actions/setup-gradle@v4\n        with: { gradle-version: '8.6' }\n      - run: gradle assembleDebug --no-daemon\n      - uses: actions/upload-artifact@v4\n        with: { name: app-debug, path: app/build/outputs/apk/debug/*.apk }\n",
            "settings.gradle.kts" to "pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }\ndependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }\nrootProject.name = \"$appName\"\ninclude(\":app\")\n",
            "build.gradle.kts" to "plugins { id(\"com.android.application\") version \"8.4.2\" apply false; id(\"org.jetbrains.kotlin.android\") version \"1.9.24\" apply false }\n",
            "gradle.properties" to "org.gradle.jvmargs=-Xmx2048m\nandroid.useAndroidX=true\n",
            "app/build.gradle.kts" to "plugins { id(\"com.android.application\"); id(\"org.jetbrains.kotlin.android\") }\nandroid { namespace = \"com.lynx.webapp\"; compileSdk = 34; defaultConfig { applicationId = \"com.lynx.webapp\"; minSdk = 24; targetSdk = 34; versionCode = 1; versionName = \"1.0\" }; compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }; kotlinOptions { jvmTarget = \"17\" } }\ndependencies { implementation(\"androidx.appcompat:appcompat:1.6.1\") }\n",
            "app/src/main/AndroidManifest.xml" to "<?xml version=\"1.0\" encoding=\"utf-8\"?><manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"><uses-permission android:name=\"android.permission.INTERNET\"/><application android:label=\"$appName\" android:usesCleartextTraffic=\"true\"><activity android:name=\".MainActivity\" android:exported=\"true\"><intent-filter><action android:name=\"android.intent.action.MAIN\"/><category android:name=\"android.intent.category.LAUNCHER\"/></intent-filter></activity></application></manifest>",
            "app/src/main/java/com/lynx/webapp/MainActivity.kt" to "package com.lynx.webapp\nimport android.os.Bundle\nimport android.webkit.WebView\nimport android.webkit.WebViewClient\nimport androidx.appcompat.app.AppCompatActivity\nclass MainActivity : AppCompatActivity() { override fun onCreate(b: Bundle?) { super.onCreate(b); val w = WebView(this); w.settings.javaScriptEnabled = true; w.settings.domStorageEnabled = true; w.webViewClient = WebViewClient(); w.loadUrl(\"$targetUrl\"); setContentView(w) } }"
        )
        java.util.zip.ZipOutputStream(java.io.FileOutputStream(outZip)).use { zos ->
            for ((k, v) in files) {
                zos.putNextEntry(java.util.zip.ZipEntry(k))
                zos.write(v.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return outZip
    }

    private fun saveRecentRepo(repo: String) {
        val prefs = getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE)
        val set = prefs.getStringSet("recent_repos", emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(repo)
        prefs.edit().putStringSet("recent_repos", set).apply()
    }

    private fun patchZipCustomization(srcUri: Uri, newAppName: String, newAppId: String, includeAab: Boolean): java.io.File {
        val out = java.io.File(cacheDir, "customized_${System.currentTimeMillis()}.zip")
        val bytes = contentResolver.openInputStream(srcUri)?.use { it.readBytes() } ?: ByteArray(0)
        java.util.zip.ZipOutputStream(java.io.FileOutputStream(out)).use { zos ->
            java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zis ->
                var e = zis.nextEntry
                while (e != null) {
                    if (!e.isDirectory) {
                        var data = zis.readBytes()
                        val n = e.name.trimStart('/')
                        if (n.endsWith("res/values/strings.xml") && newAppName.isNotBlank()) {
                            val txt = String(data, Charsets.UTF_8).replace(Regex("<string name=\"app_name\">.*?</string>"), "<string name=\"app_name\">$newAppName</string>")
                            data = txt.toByteArray(Charsets.UTF_8)
                        }
                        if (n.endsWith("app/build.gradle.kts") && newAppId.isNotBlank()) {
                            val txt = String(data, Charsets.UTF_8).replace(Regex("applicationId = \"[^\"]+\""), "applicationId = \"$newAppId\"")
                            data = txt.toByteArray(Charsets.UTF_8)
                        }
                        if (includeAab && n.startsWith(".github/workflows/") && n.endsWith(".yml")) {
                            var txt = String(data, Charsets.UTF_8)
                            if (!txt.contains("bundleRelease")) {
                                txt = txt.replace("gradle assembleDebug --no-daemon", "gradle assembleDebug bundleRelease --no-daemon")
                            }
                            data = txt.toByteArray(Charsets.UTF_8)
                        }
                        zos.putNextEntry(java.util.zip.ZipEntry(n))
                        zos.write(data)
                        zos.closeEntry()
                    }
                    zis.closeEntry()
                    e = zis.nextEntry
                }
            }
        }
        return out
    }

    private fun saveApkToDownloads(srcFile: java.io.File, fileName: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out -> srcFile.inputStream().use { it.copyTo(out) } }
                }
            }
        } catch (_: Exception) {}
    }

    private fun updateAccountBadge() {
        binding.tvAccountBadge.text = if (githubUser.isNotBlank()) "@$githubUser ✓" else "غير مربوط"
    }
}
