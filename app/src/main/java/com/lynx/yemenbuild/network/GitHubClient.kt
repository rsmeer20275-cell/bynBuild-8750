package com.lynx.yemenbuild.network

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.ZipInputStream

data class DeviceCodeResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val intervalSec: Int
)

object GitHubClient {

    private const val API = "https://api.github.com"

    suspend fun startDeviceFlow(clientId: String): Result<DeviceCodeResponse> = withContext(Dispatchers.IO) {
        try {
            val form = "client_id=${URLEncoder.encode(clientId, "UTF-8")}&scope=${URLEncoder.encode("repo workflow", "UTF-8")}"
            val conn = (URL("https://github.com/login/device/code").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            OutputStreamWriter(conn.outputStream).use { it.write(form) }
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val obj = JSONObject(body)
            val dc = obj.optString("device_code")
            if (dc.isBlank()) return@withContext Result.failure(Exception(obj.optString("error_description", body)))
            Result.success(
                DeviceCodeResponse(
                    deviceCode = dc,
                    userCode = obj.getString("user_code"),
                    verificationUri = obj.getString("verification_uri"),
                    intervalSec = obj.optInt("interval", 5)
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun pollDeviceToken(clientId: String, deviceCode: String): String? = withContext(Dispatchers.IO) {
        try {
            val form = "client_id=${URLEncoder.encode(clientId, "UTF-8")}&device_code=${URLEncoder.encode(deviceCode, "UTF-8")}&grant_type=urn:ietf:params:oauth:grant-type:device_code"
            val conn = (URL("https://github.com/login/oauth/access_token").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            OutputStreamWriter(conn.outputStream).use { it.write(form) }
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val obj = JSONObject(body)
            obj.optString("access_token", "").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getUsername(token: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/user", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: $body"))
            Result.success(JSONObject(body).getString("login"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun ensureRepo(token: String, repoName: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().put("name", repoName).put("auto_init", false).put("private", false)
            val conn = openApi("$API/user/repos", "POST", token).apply { doOutput = true }
            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
            val code = conn.responseCode
            conn.disconnect()
            // 201 created, 422 already exists
            if (code == 201 || code == 422) Result.success(true)
            else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun isTextSourcePath(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in setOf("kt", "java", "xml", "kts", "gradle", "yml", "yaml", "properties", "json", "md", "txt", "pro", "gitignore", "bat", "sh")
    }

    private fun fetchRemoteTreeShas(token: String, owner: String, repo: String, treeSha: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        try {
            val conn = openApi("$API/repos/$owner/$repo/git/trees/$treeSha?recursive=1", "GET", token)
            if (conn.responseCode in 200..299) {
                val arr = JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("tree")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        if (o.optString("type") == "blob") {
                            map[o.optString("path")] = o.optString("sha")
                        }
                    }
                }
            }
            conn.disconnect()
        } catch (_: Exception) {
        }
        return map
    }

    private fun uploadBlobWithRetry(token: String, owner: String, repo: String, bytes: ByteArray, retries: Int = 3): String? {
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val bPayload = JSONObject().put("content", b64).put("encoding", "base64").toString()
        repeat(retries) { attempt ->
            try {
                val bConn = openApi("$API/repos/$owner/$repo/git/blobs", "POST", token).apply { doOutput = true }
                OutputStreamWriter(bConn.outputStream, Charsets.UTF_8).use { it.write(bPayload) }
                val code = bConn.responseCode
                if (code in 200..299) {
                    val sha = JSONObject(bConn.inputStream.bufferedReader().readText()).getString("sha")
                    bConn.disconnect()
                    return sha
                }
                bConn.disconnect()
            } catch (_: Exception) {
            }
            if (attempt < retries - 1) Thread.sleep(700L * (attempt + 1))
        }
        return null
    }

    suspend fun pushZipBatchAtomic(
        token: String,
        owner: String,
        repo: String,
        zipBytes: ByteArray,
        onProgress: suspend (String, Int) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            withContext(Dispatchers.Main) { onProgress("⚡ فحص حالة المستودع...", 5) }
            val refConn = openApi("$API/repos/$owner/$repo/git/ref/heads/main", "GET", token)
            if (refConn.responseCode != 200) {
                refConn.disconnect()
                return@withContext pushZipToRepo(token, owner, repo, zipBytes, onProgress)
            }
            val headSha = JSONObject(refConn.inputStream.bufferedReader().readText()).getJSONObject("object").getString("sha")
            refConn.disconnect()

            val cConn = openApi("$API/repos/$owner/$repo/git/commits/$headSha", "GET", token)
            val baseTreeSha = JSONObject(cConn.inputStream.bufferedReader().readText()).getJSONObject("tree").getString("sha")
            cConn.disconnect()

            val remoteShas = fetchRemoteTreeShas(token, owner, repo, baseTreeSha)

            val entries = mutableListOf<Pair<String, ByteArray>>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var e = zis.nextEntry
                while (e != null) {
                    if (!e.isDirectory) entries.add(e.name.trimStart('/') to zis.readBytes())
                    zis.closeEntry()
                    e = zis.nextEntry
                }
            }

            val treeArr = JSONArray()
            var skipped = 0
            var inlineTextCount = 0
            var binaryUploaded = 0

            for ((idx, pair) in entries.withIndex()) {
                val (path, bytes) = pair
                val localSha = gitBlobSha1(bytes)
                if (remoteShas[path] == localSha) {
                    skipped++
                    continue
                }
                if (isTextSourcePath(path) && bytes.size < 350_000) {
                    treeArr.put(
                        JSONObject()
                            .put("path", path)
                            .put("mode", "100644")
                            .put("type", "blob")
                            .put("content", String(bytes, Charsets.UTF_8))
                    )
                    inlineTextCount++
                } else {
                    withContext(Dispatchers.Main) {
                        onProgress("📦 رفع ملف ثنائي (${idx + 1}/${entries.size}): $path", 15 + ((idx * 25) / entries.size.coerceAtLeast(1)))
                    }
                    val blobSha = uploadBlobWithRetry(token, owner, repo, bytes)
                        ?: return@withContext pushZipToRepo(token, owner, repo, zipBytes, onProgress)
                    treeArr.put(JSONObject().put("path", path).put("mode", "100644").put("type", "blob").put("sha", blobSha))
                    binaryUploaded++
                }
            }

            if (treeArr.length() == 0) {
                withContext(Dispatchers.Main) { onProgress("✅ كل الملفات (${entries.size}) محدثة بالفعل — لا حاجة لإعادة الرفع!", 50) }
                return@withContext Result.success(0)
            }

            withContext(Dispatchers.Main) {
                onProgress("🚀 إرسال دفعة واحدة (${treeArr.length()} ملف متغير، تخطي $skipped متطابق)...", 42)
            }

            val tPayload = JSONObject().put("base_tree", baseTreeSha).put("tree", treeArr).toString()
            val tConn = openApi("$API/repos/$owner/$repo/git/trees", "POST", token).apply { doOutput = true }
            OutputStreamWriter(tConn.outputStream, Charsets.UTF_8).use { it.write(tPayload) }
            val tCode = tConn.responseCode
            val tBody = (if (tCode in 200..299) tConn.inputStream else tConn.errorStream)?.bufferedReader()?.readText().orEmpty()
            tConn.disconnect()
            if (tCode !in 200..299) {
                return@withContext pushZipToRepo(token, owner, repo, zipBytes, onProgress)
            }
            val newTreeSha = JSONObject(tBody).getString("sha")

            val cmPayload = JSONObject()
                .put("message", "Turbo batch update via YemenBuild v1.6.2 ($inlineTextCount text, $binaryUploaded bin, $skipped skipped)")
                .put("tree", newTreeSha)
                .put("parents", JSONArray().put(headSha))
                .toString()
            val cmConn = openApi("$API/repos/$owner/$repo/git/commits", "POST", token).apply { doOutput = true }
            OutputStreamWriter(cmConn.outputStream, Charsets.UTF_8).use { it.write(cmPayload) }
            val newCommitSha = JSONObject(cmConn.inputStream.bufferedReader().readText()).getString("sha")
            cmConn.disconnect()

            val pPayload = JSONObject().put("sha", newCommitSha).put("force", true).toString()
            val pConn = openApi("$API/repos/$owner/$repo/git/refs/heads/main", "PATCH", token).apply { doOutput = true }
            OutputStreamWriter(pConn.outputStream, Charsets.UTF_8).use { it.write(pPayload) }
            val pCode = pConn.responseCode
            pConn.disconnect()
            if (pCode !in 200..299) return@withContext Result.failure(Exception("فشل تحديث الفرع main (HTTP $pCode)"))

            Result.success(treeArr.length())
        } catch (e: Exception) {
            pushZipToRepo(token, owner, repo, zipBytes, onProgress)
        }
    }

    suspend fun pushZipToRepo(
        token: String,
        owner: String,
        repo: String,
        zipBytes: ByteArray,
        onProgress: suspend (String, Int) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val entries = mutableListOf<Pair<String, ByteArray>>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        entries.add(entry.name.trimStart('/') to zis.readBytes())
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            // Always upload .github/workflows/* LAST so GitHub Actions only triggers after all Gradle/source files exist!
            val orderedEntries = entries.sortedBy { if (it.first.startsWith(".github/")) 1 else 0 }
            var count = 0
            for ((path, bytes) in orderedEntries) {
                count++
                val pct = (count * 50) / entries.size.coerceAtLeast(1)
                withContext(Dispatchers.Main) { onProgress("📤 رفع ($count/${entries.size}): $path", pct) }

                var uploaded = false
                var lastErr = ""
                for (attempt in 1..6) {
                    try {
                        val existingSha = getFileSha(token, owner, repo, path)
                        val localBlobSha = gitBlobSha1(bytes)
                        if (existingSha != null && existingSha == localBlobSha) {
                            uploaded = true
                            break
                        }
                        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                        val payload = JSONObject().apply {
                            put("message", "Upload $path via YemenBuild")
                            put("content", b64)
                            if (existingSha != null) put("sha", existingSha)
                        }
                        val conn = openApi("$API/repos/$owner/$repo/contents/$path", "PUT", token).apply { doOutput = true }
                        OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                        val code = conn.responseCode
                        val err = if (code !in 200..299) conn.errorStream?.bufferedReader()?.readText().orEmpty() else ""
                        conn.disconnect()
                        if (code in 200..299) {
                            uploaded = true
                            break
                        }
                        lastErr = "HTTP $code: $err"
                        if (code in 400..499 && code != 409 && code != 429) break
                    } catch (e: Exception) {
                        lastErr = e.message ?: "انقطع الاتصال"
                        withContext(Dispatchers.Main) { onProgress("📡 انقطع الاتصال أثناء $path — إعادة المحاولة ($attempt/6)...", pct) }
                        kotlinx.coroutines.delay(3500)
                    }
                }
                if (!uploaded) {
                    return@withContext Result.failure(Exception("تعذر رفع $path: $lastErr"))
                }
            }
            Result.success(count)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun gitBlobSha1(bytes: ByteArray): String {
        val header = "blob ${bytes.size} ".toByteArray(Charsets.US_ASCII)
        val md = java.security.MessageDigest.getInstance("SHA-1")
        md.update(header)
        md.update(bytes)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun getFileSha(token: String, owner: String, repo: String, path: String): String? {
        return try {
            val conn = openApi("$API/repos/$owner/$repo/contents/$path", "GET", token)
            if (conn.responseCode != 200) { conn.disconnect(); return null }
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            JSONObject(body).optString("sha", "").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    data class RunProgressInfo(
        val runId: Long,
        val status: String,
        val conclusion: String,
        val currentStep: String,
        val progressPct: Int,
        val failureDetails: String
    )

    suspend fun getDetailedRunProgress(token: String, owner: String, repo: String): Result<RunProgressInfo> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/runs?per_page=1", "GET", token)
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val runs = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) {
                return@withContext Result.success(RunProgressInfo(0L, "waiting", "", "في انتظار بدء GitHub Actions...", 52, ""))
            }
            val r = runs.getJSONObject(0)
            val runId = r.optLong("id")
            val status = r.optString("status")
            val conclusion = r.optString("conclusion", "")

            var stepText = status
            var pct = if (status == "completed") 100 else 60
            var failedJobId = 0L
            var failedStepName = ""

            try {
                val jConn = openApi("$API/repos/$owner/$repo/actions/runs/$runId/jobs", "GET", token)
                val jBody = jConn.inputStream.bufferedReader().readText()
                jConn.disconnect()
                val jobs = JSONObject(jBody).optJSONArray("jobs") ?: JSONArray()
                if (jobs.length() > 0) {
                    val job = jobs.getJSONObject(0)
                    val jobId = job.optLong("id")
                    val steps = job.optJSONArray("steps") ?: JSONArray()
                    val totalSteps = steps.length().coerceAtLeast(1)
                    var doneCount = 0
                    for (i in 0 until steps.length()) {
                        val st = steps.getJSONObject(i)
                        val stStatus = st.optString("status")
                        val stConc = st.optString("conclusion", "")
                        val stName = st.optString("name", "")
                        if (stStatus == "completed") doneCount++
                        if (stStatus == "in_progress") stepText = "⚙️ $stName"
                        if (stConc == "failure") {
                            failedJobId = jobId
                            failedStepName = stName
                        }
                    }
                    if (status != "completed") {
                        pct = (55 + (doneCount * 40) / totalSteps).coerceIn(55, 95)
                    }
                }
            } catch (_: Exception) {}

            var failureLog = ""
            if (conclusion == "failure" && failedJobId > 0L) {
                failureLog = fetchJobErrorSnippet(token, owner, repo, failedJobId, failedStepName)
            }
            Result.success(RunProgressInfo(runId, status, conclusion, stepText, pct, failureLog))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun fetchJobErrorSnippet(token: String, owner: String, repo: String, jobId: Long, stepName: String): String {
        return try {
            var conn = openApi("$API/repos/$owner/$repo/actions/jobs/$jobId/logs", "GET", token)
            conn.instanceFollowRedirects = false
            var code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location").orEmpty()
                conn.disconnect()
                if (loc.isBlank()) return "تعذر قراءة رابط سجل الخطأ (Location فارغ)"
                conn = (URL(loc).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                code = conn.responseCode
            }
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.readText().orEmpty()
                conn.disconnect()
                return "تعذر تحميل سجل الخطأ (HTTP $code): ${err.take(200)}"
            }
            val raw = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val errorLines = raw.lines().filter { l ->
                l.contains("e: ") || l.contains("ERROR") || l.contains("FAILED") ||
                l.contains("Exception") || l.contains("Unresolved") || l.contains("##[error]")
            }.takeLast(18)
            val header = if (stepName.isNotBlank()) "الخطوة الفاشلة: $stepName\n\n" else ""
            header + if (errorLines.isNotEmpty()) errorLines.joinToString("\n") else raw.lines().takeLast(18).joinToString("\n")
        } catch (e: Exception) {
            "الخطوة الفاشلة: $stepName (تعذر جلب التفاصيل: ${e.message})"
        }
    }

    suspend fun getLatestRunStatus(token: String, owner: String, repo: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/runs?per_page=1", "GET", token)
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val runs = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) return@withContext Result.success("لا يوجد تشغيل بناء بعد.")
            val r = runs.getJSONObject(0)
            val status = r.optString("status")
            val conclusion = r.optString("conclusion", "قيد التنفيذ")
            val id = r.optLong("id")
            Result.success("تشغيل #$id • الحالة: $status • النتيجة: $conclusion")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadLatestApk(token: String, owner: String, repo: String, outDir: File): Result<File> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/artifacts?per_page=10", "GET", token)
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val arts = JSONObject(body).optJSONArray("artifacts") ?: JSONArray()
            var dlUrl = ""
            for (i in 0 until arts.length()) {
                val a = arts.getJSONObject(i)
                if (!a.optBoolean("expired", false)) {
                    dlUrl = a.getString("archive_download_url")
                    break
                }
            }
            if (dlUrl.isBlank()) return@withContext Result.failure(Exception("لا يوجد APK متاح للتنزيل حالياً."))

            val dlConn = openApi(dlUrl, "GET", token).apply {
                instanceFollowRedirects = false
                readTimeout = 60000
            }
            val code = dlConn.responseCode
            val zipBytes = if (code in 300..399) {
                val redirectUrl = dlConn.getHeaderField("Location")
                dlConn.disconnect()
                val cdnConn = (URL(redirectUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 90000
                }
                val b = cdnConn.inputStream.readBytes()
                cdnConn.disconnect()
                b
            } else {
                val b = dlConn.inputStream.readBytes()
                dlConn.disconnect()
                b
            }

            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name.endsWith(".apk")) {
                        val apkFile = File(outDir, "built_app_${System.currentTimeMillis()}.apk")
                        apkFile.writeBytes(zis.readBytes())
                        return@withContext Result.success(apkFile)
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            Result.failure(Exception("لم يتم العثور على ملف APK داخل الـ Artifact."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun listUserRepos(token: String): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/user/repos?sort=updated&per_page=30", "GET", token)
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val arr = JSONArray(body)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val n = arr.getJSONObject(i).optString("name")
                if (n.isNotBlank()) list.add(n)
            }
            Result.success(list)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun rerunLatestWorkflow(token: String, owner: String, repo: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/runs?per_page=1", "GET", token)
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val runs = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) return@withContext Result.failure(Exception("لا يوجد تشغيل سابق لإعادته."))
            val runId = runs.getJSONObject(0).getLong("id")
            val rConn = openApi("$API/repos/$owner/$repo/actions/runs/$runId/rerun", "POST", token).apply { doOutput = true }
            OutputStreamWriter(rConn.outputStream).use { it.write("") }
            val code = rConn.responseCode
            rConn.disconnect()
            if (code in 200..299) Result.success("⚡ تم إعادة تشغيل البناء #$runId")
            else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun fetchRepoFile(token: String, owner: String, repo: String, path: String): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/contents/$path", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: الملف غير موجود"))
            val obj = JSONObject(body)
            val sha = obj.getString("sha")
            val contentB64 = obj.getString("content").replace("\n", "")
            val text = String(Base64.decode(contentB64, Base64.DEFAULT), Charsets.UTF_8)
            Result.success(sha to text)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateRepoFile(token: String, owner: String, repo: String, path: String, text: String, sha: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val payload = JSONObject().apply {
                put("message", "Edit $path via YemenBuild")
                put("content", b64)
                put("sha", sha)
            }
            val conn = openApi("$API/repos/$owner/$repo/contents/$path", "PUT", token).apply { doOutput = true }
            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) Result.success(true) else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteRepo(token: String, owner: String, repo: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo", "DELETE", token)
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) Result.success(true) else Result.failure(Exception("HTTP $code (تأكد من صلاحية delete_repo)"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun discoverNativeGeminiModels(apiKey: String): List<String> {
        val defaults = mutableListOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-3-flash", "gemini-2.5-flash-lite")
        try {
            val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 10000
                setRequestProperty("x-goog-api-key", apiKey.trim())
            }
            if (conn.responseCode in 200..299) {
                val arr = JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("models")
                conn.disconnect()
                if (arr != null) {
                    val found = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val m = arr.getJSONObject(i)
                        val name = m.optString("name", "").removePrefix("models/")
                        val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                        if (methods.contains("generateContent") && name.contains("flash", true)) {
                            found.add(name)
                        }
                    }
                    if (found.isNotEmpty()) {
                        val ordered = found.sortedByDescending { it.contains("2.5") || it.contains("3.") }
                        return (ordered + defaults).distinct()
                    }
                }
            } else {
                conn.disconnect()
            }
        } catch (_: Exception) {}
        return defaults
    }

    suspend fun explainErrorWithAi(logText: String, aiKey: String = ""): Result<String> = withContext(Dispatchers.IO) {
        val k = aiKey.trim()
        if (k.isBlank()) {
            return@withContext Result.failure(Exception("أضف مفتاح Gemini (AQ. / AIza) أو Groq (gsk_) أو OpenRouter (sk-or-) في تبويب «الحساب والإعداد»."))
        }
        val sysPrompt = "أنت خبير Android وGradle وKotlin. اشرح سبب خطأ البناء التالي بالعربية باختصار واذكر السطر والحل الدقيق."
        if (k.startsWith("AQ.") || k.startsWith("AIza")) {
            val models = discoverNativeGeminiModels(k)
            var lastErr: Exception? = null
            for (model in models) {
                try {
                    val payload = JSONObject().apply {
                        put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
                        put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", logText.take(4000))))))
                    }
                    val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 15000
                        readTimeout = 35000
                        doOutput = true
                        setRequestProperty("x-goog-api-key", k)
                        setRequestProperty("Content-Type", "application/json")
                    }
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }
                    val code = conn.responseCode
                    val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                    conn.disconnect()
                    if (code in 200..299) {
                        val txt = JSONObject(body).getJSONArray("candidates").getJSONObject(0)
                            .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
                        return@withContext Result.success(txt.trim())
                    }
                    lastErr = Exception("Gemini HTTP $code: ${body.take(200)}")
                } catch (e: Exception) {
                    lastErr = e
                }
            }
            return@withContext Result.failure(lastErr ?: Exception("تعذر الاتصال بـ Gemini"))
        }

        val (endpoint, models) = when {
            k.startsWith("gsk_") -> "https://api.groq.com/openai/v1/chat/completions" to listOf("openai/gpt-oss-120b", "llama-3.3-70b-versatile")
            k.startsWith("sk-or-") -> "https://openrouter.ai/api/v1/chat/completions" to listOf("openrouter/free", "meta-llama/llama-3.3-70b-instruct:free")
            k.startsWith("nvapi-") -> "https://integrate.api.nvidia.com/v1/chat/completions" to listOf("meta/llama-3.3-70b-instruct")
            else -> "https://openrouter.ai/api/v1/chat/completions" to listOf("openrouter/free")
        }
        var lastErr: Exception? = null
        for (model in models) {
            try {
                val payload = JSONObject().apply {
                    put("model", model)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", sysPrompt))
                        put(JSONObject().put("role", "user").put("content", logText.take(3500)))
                    })
                }
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15000
                    readTimeout = 35000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $k")
                    setRequestProperty("Content-Type", "application/json")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                conn.disconnect()
                if (code in 200..299) {
                    val content = JSONObject(body).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
                    return@withContext Result.success(content.trim())
                }
                lastErr = Exception("HTTP $code: ${body.take(180)}")
            } catch (e: Exception) {
                lastErr = e
            }
        }
        Result.failure(lastErr ?: Exception("تعذر تحليل الخطأ"))
    }

    fun validateZipBytes(zipBytes: ByteArray): String {
        var hasSettings = false
        var hasWorkflow = false
        var fileCount = 0
        val braceErrors = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    fileCount++
                    val n = entry.name.trimStart('/')
                    if (n == "settings.gradle" || n == "settings.gradle.kts") hasSettings = true
                    if (n.startsWith(".github/workflows/") && (n.endsWith(".yml") || n.endsWith(".yaml"))) hasWorkflow = true
                    if (n.endsWith(".kt")) {
                        val txt = String(zis.readBytes(), Charsets.UTF_8)
                        if (txt.count { it == '{' } != txt.count { it == '}' }) braceErrors.add(n)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        val issues = mutableListOf<String>()
        if (!hasSettings) issues.add("• لا يوجد settings.gradle.kts في جذر الـ ZIP")
        if (!hasWorkflow) issues.add("• لا يوجد .github/workflows/build.yml")
        if (braceErrors.isNotEmpty()) issues.add("• عدم توازن أقواس {} في: ${braceErrors.joinToString()}")
        return if (issues.isEmpty()) "✅ فحص ZIP سليم ($fileCount ملف)" else "⚠️ تنبيهات قبل الرفع:\n" + issues.joinToString("\n")
    }

    suspend fun fetchFullJobLogs(token: String, owner: String, repo: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/runs?per_page=1", "GET", token)
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val runs = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) return@withContext Result.failure(Exception("لا يوجد تشغيل بعد"))
            val runId = runs.getJSONObject(0).getLong("id")
            val jConn = openApi("$API/repos/$owner/$repo/actions/runs/$runId/jobs", "GET", token)
            val jBody = jConn.inputStream.bufferedReader().readText()
            jConn.disconnect()
            val jobs = JSONObject(jBody).optJSONArray("jobs") ?: JSONArray()
            if (jobs.length() == 0) return@withContext Result.failure(Exception("لا توجد مهام"))
            val jobId = jobs.getJSONObject(0).getLong("id")
            var lConn = openApi("$API/repos/$owner/$repo/actions/jobs/$jobId/logs", "GET", token)
            lConn.instanceFollowRedirects = false
            var lCode = lConn.responseCode
            if (lCode in 300..399) {
                val loc = lConn.getHeaderField("Location").orEmpty()
                lConn.disconnect()
                if (loc.isBlank()) return@withContext Result.failure(Exception("رابط السجل فارغ"))
                lConn = (URL(loc).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                lCode = lConn.responseCode
            }
            if (lCode !in 200..299) {
                val err = lConn.errorStream?.bufferedReader()?.readText().orEmpty()
                lConn.disconnect()
                return@withContext Result.failure(Exception("HTTP $lCode: ${err.take(200)}"))
            }
            val raw = lConn.inputStream.bufferedReader().readText()
            lConn.disconnect()
            Result.success(raw.takeLast(12000))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun publishApkRelease(token: String, owner: String, repo: String, apkFile: File): Result<String> = withContext(Dispatchers.IO) {
        try {
            val tag = "v-${System.currentTimeMillis() / 1000}"
            val payload = JSONObject().apply {
                put("tag_name", tag)
                put("name", "$repo $tag")
                put("body", "Built with YemenBuild ⚡")
            }.toString()
            val conn = openApi("$API/repos/$owner/$repo/releases", "POST", token).apply { doOutput = true }
            OutputStreamWriter(conn.outputStream).use { it.write(payload) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: $body"))
            val relObj = JSONObject(body)
            val uploadUrl = relObj.getString("upload_url").substringBefore("{") + "?name=${apkFile.name}"
            val uConn = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15000
                readTimeout = 60000
                setRequestProperty("Authorization", "Bearer ${token.trim()}")
                setRequestProperty("Content-Type", "application/vnd.android.package-archive")
            }
            uConn.outputStream.use { it.write(apkFile.readBytes()) }
            val uCode = uConn.responseCode
            val uBody = (if (uCode in 200..299) uConn.inputStream else uConn.errorStream)?.bufferedReader()?.readText().orEmpty()
            uConn.disconnect()
            if (uCode !in 200..299) return@withContext Result.failure(Exception("فشل رفع الـ APK (HTTP $uCode)"))
            val dlUrl = JSONObject(uBody).optString("browser_download_url", relObj.optString("html_url"))
            Result.success(dlUrl)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun openApi(urlStr: String, method: String, token: String): HttpURLConnection {
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20000
            readTimeout = 45000
            setRequestProperty("Authorization", "Bearer ${token.trim()}")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Connection", "keep-alive")
        }
    }
}
