package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import com.example.PromptChatApp
import com.example.R
import com.example.data.db.Message
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

class BatchForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            running.set(true) // no-op
            stopFlag.set(true)
            updateNotification("إيقاف...", lastDone.get(), lastTotal.get())
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf()
            return START_NOT_STICKY
        }
        if (running.get()) return START_STICKY
        startForeground(NOTIF_ID, buildNotification("بدء المعالجة...", 0, 0))
        running.set(true)
        stopFlag.set(false)
        job = scope.launch { runBatch(intent) }
        return START_STICKY
    }

    private suspend fun runBatch(intent: Intent?) {
        val app = application as PromptChatApp
        val container = app.container
        val prefs = getSharedPreferences("srt_batch_prefs", Context.MODE_PRIVATE)
        val cfg = getSharedPreferences("srt_batch_cfg", Context.MODE_PRIVATE)

        val treeUriStr = cfg.getString("treeUri", null)
        val promptText = cfg.getString("prompt", "") ?: ""
        val modelNameRaw = cfg.getString("model", "gemini-2.5-flash") ?: "gemini-2.5-flash"
        val models = (cfg.getString("models", null)?.split("\n")?.map { it.trim() }?.filter { it.isNotBlank() }?.distinct()
            ?: listOf(modelNameRaw)).ifEmpty { listOf("gemini-2.5-flash") }
        val keysCount = cfg.getInt("keysCount", 0)
        val rpm = cfg.getInt("rpm", 0)
        val conversationId = cfg.getLong("conversationId", -1L)

        val allKeys = container.encryptedKeyManager.getApiKeys()
        val keys = if (keysCount > 0) allKeys.take(keysCount) else allKeys
        if (keys.isEmpty() || treeUriStr.isNullOrBlank() || conversationId <= 0) {
            finishWith("لا توجد مفاتيح/مجلد/محادثة")
            return
        }
        val treeUri = Uri.parse(treeUriStr)
        val files = listFiles(treeUri)
        if (files.isEmpty()) { finishWith("لا توجد ملفات"); return }

        val progressKey = "progress_${conversationId}_${treeUriStr}"
        val startIndex = prefs.getInt(progressKey, 0).coerceIn(0, files.size)
        val total = files.size
        lastTotal.set(total)
        val concurrency = max(1, keys.size) // default: 1 per key
        val sem = Semaphore(concurrency)
        val keyIndex = AtomicInteger(0)
        val okCount = AtomicInteger(0)
        val doneCount = AtomicInteger(0)
        val stopped = AtomicBoolean(false)
        val rateMutex = Mutex()
        var nextAllowedAt = 0L
        val minIntervalMs = if (rpm > 0) (60_000L / rpm) else 0L

        suspend fun waitRateSlot() {
            if (minIntervalMs <= 0) return
            rateMutex.withLock {
                val now = System.currentTimeMillis()
                val waitMs = (nextAllowedAt - now).coerceAtLeast(0)
                nextAllowedAt = maxOf(now, nextAllowedAt) + minIntervalMs
                if (waitMs > 0) delay(waitMs)
            }
        }

        updateNotification("جاري المعالجة...", startIndex, total)

        val jobs = (startIndex until files.size).map { i ->
            scope.async(Dispatchers.IO) {
                sem.acquire()
                try {
                    if (stopped.get() || stopFlag.get()) return@async
                    val (name, uri) = files[i]
                    val content = runCatching { contentResolver.openInputStream(uri)?.bufferedReader()?.readText()?.take(30000).orEmpty() }.getOrDefault("")
                    val id = name.substringBeforeLast('.')
                    if (content.isBlank()) {
                        val d = doneCount.incrementAndGet(); prefs.edit().putInt(progressKey, startIndex + d).apply(); updateNotification("تخطي ${name}", startIndex + d, total); return@async
                    }
                    val userText = promptText + "\n\nاسم الملف: ${name}\n\nvideo_id:${id}\n\nمحتوى الملف:\n" + content
                    container.database.messageDao().insertMessage(Message(conversationId = conversationId, role = "user", content = "[ملف] ${name}"))
                    var sent = false
                    var modelIdx = 0
                    while (!sent && modelIdx < models.size && !stopped.get() && !stopFlag.get()) {
                        val modelName = models[modelIdx]
                        var tries = 0
                        var modelExhausted429 = 0
                        while (!sent && tries < keys.size && !stopped.get() && !stopFlag.get()) {
                            val key = keys[Math.floorMod(keyIndex.getAndIncrement(), keys.size)]
                            tries++
                            waitRateSlot()
                            val full = StringBuilder()
                            val err = runCatching {
                                container.geminiChatService.streamChatResponse(
                                    apiKey = key,
                                    modelName = modelName,
                                    promptSystemInstruction = "",
                                    history = emptyList(),
                                    currentUserMessage = userText
                                ).collect { chunk -> full.append(chunk) }
                            }.exceptionOrNull()
                            if (err == null && full.isNotBlank()) {
                                val answer = full.toString()
                                container.database.messageDao().insertMessage(Message(conversationId = conversationId, role = "model", content = answer))
                                saveResultJson(treeUri, id, answer)
                                syncDoneIdToGithub(id)
                                okCount.incrementAndGet(); sent = true
                                val d = doneCount.incrementAndGet(); lastDone.set(startIndex + d)
                                prefs.edit().putInt(progressKey, startIndex + d).apply()
                                updateNotification("تم ${startIndex + d}/$total", startIndex + d, total)
                            } else {
                                val msg = (err?.message ?: "empty") + " " + (err?.cause?.message ?: "")
                                val lower = msg.lowercase()
                                val isRate = lower.contains("429") || lower.contains("quota") || lower.contains("resource_exhausted") || lower.contains("rate limit") || lower.contains("too many requests")
                                val isBadKey = lower.contains("403") || lower.contains("permission_denied") || lower.contains("api key not valid") || lower.contains("invalid api key") || lower.contains("free tier is not available") || lower.contains("project unavailable") || lower.contains("api_key_invalid") || lower.contains("unregistered callers")
                                val isTemp = lower.contains("503") || lower.contains("overloaded") || lower.contains("unavailable") || lower.contains("timeout") || lower.contains("temporarily")
                                val isParse = lower.contains("missingfieldexception") || lower.contains("serializationexception") || (lower.contains("serialization") && lower.contains("field"))
                                if (isRate) { modelExhausted429++; continue }
                                if (isBadKey || isParse) { continue } // skip bad key / bad error payload
                                if (isTemp) { continue }
                                container.database.messageDao().insertMessage(Message(conversationId = conversationId, role = "model", content = "خطأ: ${msg.take(500)}"))
                                stopped.set(true); break
                            }
                        }
                        if (!sent && modelExhausted429 >= keys.size) {
                            modelIdx++ // try next model
                            continue
                        }
                        if (!sent) break
                    }
                    if (!sent && !stopped.get()) stopped.set(true)
                } finally {
                    sem.release()
                }
            }
        }
        jobs.awaitAll()
        val done = doneCount.get()
        val msg = if (stopped.get() || stopFlag.get()) "توقف ${startIndex + done}/$total (يمكن الاستئناف)" else "اكتمل $total/$total"
        finishWith(msg)
    }

    private fun listFiles(treeUri: Uri): List<Pair<String, Uri>> {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val items = mutableListOf<Pair<String, Uri>>()
        contentResolver.query(childrenUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (c.moveToNext()) {
                val id = if (idIdx >= 0) c.getString(idIdx) else null
                val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null
                if (id != null && name != null && mime != DocumentsContract.Document.MIME_TYPE_DIR) {
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext in listOf("srt", "vtt", "txt", "json")) {
                        items.add(name to DocumentsContract.buildDocumentUriUsingTree(treeUri, id))
                    }
                }
            }
        }
        return items.sortedBy { it.first }
    }

    private fun syncDoneIdToGithub(id: String) {
        runCatching {
            val app = application as PromptChatApp
            val km = app.container.encryptedKeyManager
            val token = km.getGithubToken()
            val repo = km.getGithubRepo()
            val path = km.getGithubPath()
            if (token.isBlank() || repo.isBlank() || path.isBlank()) return
            val api = "https://api.github.com/repos/${repo}/contents/${path}"
            val client = okhttp3.OkHttpClient()
            // get existing
            val getReq = okhttp3.Request.Builder().url(api)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .build()
            var sha: String? = null
            var ids = mutableListOf<String>()
            client.newCall(getReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string() ?: ""
                    val j = org.json.JSONObject(body)
                    sha = j.optString("sha", null)
                    val contentB64 = j.optString("content", "").replace("\n", "")
                    if (contentB64.isNotBlank()) {
                        val decoded = String(android.util.Base64.decode(contentB64, android.util.Base64.DEFAULT))
                        try {
                            val arr = org.json.JSONArray(decoded)
                            for (i in 0 until arr.length()) ids.add(arr.optString(i))
                        } catch (_: Exception) {
                            ids = decoded.lines().map { it.trim() }.filter { it.isNotBlank() }.toMutableList()
                        }
                    }
                }
            }
            if (id !in ids) ids.add(id)
            val newContent = org.json.JSONArray(ids).toString()
            val b64 = android.util.Base64.encodeToString(newContent.toByteArray(), android.util.Base64.NO_WRAP)
            val payload = org.json.JSONObject().apply {
                put("message", "Update done_ids (${ids.size})")
                put("content", b64)
                if (!sha.isNullOrBlank()) put("sha", sha)
            }
            val putReq = okhttp3.Request.Builder().url(api)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .put(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(putReq).execute().close()
        }
    }

    private fun saveResultJson(treeUri: Uri, id: String, answer: String) {
        runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            var resultsFolderId: String? = null
            contentResolver.query(childrenUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (c.moveToNext()) {
                    val n = if (nIdx >= 0) c.getString(nIdx) else null
                    val m = if (mIdx >= 0) c.getString(mIdx) else null
                    val idv = if (idIdx >= 0) c.getString(idIdx) else null
                    if (n == "SRT_QA_results" && m == DocumentsContract.Document.MIME_TYPE_DIR) { resultsFolderId = idv; break }
                }
            }
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val targetFolderUri = if (resultsFolderId != null) DocumentsContract.buildDocumentUriUsingTree(treeUri, resultsFolderId)
            else DocumentsContract.createDocument(contentResolver, parentDocUri, DocumentsContract.Document.MIME_TYPE_DIR, "SRT_QA_results") ?: parentDocUri
            val outName = "$id.json"
            val targetChildren = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getDocumentId(targetFolderUri))
            contentResolver.query(targetChildren, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID); val nIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (c.moveToNext()) {
                    val n = if (nIdx >= 0) c.getString(nIdx) else null; val idv = if (idIdx >= 0) c.getString(idIdx) else null
                    if (n == outName && idv != null) { DocumentsContract.deleteDocument(contentResolver, DocumentsContract.buildDocumentUriUsingTree(treeUri, idv)); break }
                }
            }
            val outUri = DocumentsContract.createDocument(contentResolver, targetFolderUri, "application/json", outName)
            if (outUri != null) contentResolver.openOutputStream(outUri, "wt")?.use { it.write(answer.toByteArray()) }
        }
    }

    private fun finishWith(msg: String) {
        updateNotification(msg, lastDone.get(), lastTotal.get())
        running.set(false)
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun buildNotification(text: String, done: Int, total: Int): Notification {
        val channelId = "batch_progress"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(channelId, "Batch progress", NotificationManager.IMPORTANCE_LOW))
        }
        val title = if (total > 0) "SRT Batch: $done/$total" else "SRT Batch"
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(running.get())
            .setProgress(total, done, total == 0)
            .build()
    }

    private fun updateNotification(text: String, done: Int, total: Int) {
        lastDone.set(done); lastTotal.set(total)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text, done, total))
    }

    override fun onDestroy() {
        stopFlag.set(true)
        job?.cancel()
        running.set(false)
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.example.action.STOP_BATCH"
        const val NOTIF_ID = 2201
        val running = AtomicBoolean(false)
        val stopFlag = AtomicBoolean(false)
        val lastDone = AtomicInteger(0)
        val lastTotal = AtomicInteger(0)
    }
}
