package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.di.AppContainer
import com.example.data.db.Message
import com.example.data.remote.ModelFamily
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

data class FileRow(
    val name: String,
    val id: String,
    val uri: Uri,
    val status: String = "pending", // pending,running,ok,error,429
    val code: String = "",
    val model: String = ""
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(container: AppContainer) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("srt_batch_prefs", android.content.Context.MODE_PRIVATE) }
    val cfg = remember { context.getSharedPreferences("srt_batch_cfg", android.content.Context.MODE_PRIVATE) }

    var folderUri by remember { mutableStateOf<Uri?>(cfg.getString("treeUri", null)?.let { Uri.parse(it) }) }
    var folderName by remember { mutableStateOf(folderUri?.lastPathSegment?.substringAfterLast(':') ?: "") }
    var rows by remember { mutableStateOf(listOf<FileRow>()) }
    var running by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf("") }
    var promptText by remember { mutableStateOf(cfg.getString("prompt", "") ?: "") }
    var rpmText by remember { mutableStateOf(cfg.getInt("rpm", 10).toString()) }
    var keysCountText by remember { mutableStateOf(cfg.getInt("keysCount", 0).toString()) }
    var showModels by remember { mutableStateOf(false) }
    var stopFlag by remember { mutableStateOf(false) }

    val cachedModels by container.database.cachedModelDao().getAllCachedModels().collectAsState(initial = emptyList())
    val defaultModel by container.userPreferencesRepository.defaultModelFlow.collectAsState(initial = "")
    var selectedModels by remember { mutableStateOf(setOf<String>()) }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Exception) {}
            folderUri = uri
            folderName = uri.lastPathSegment?.substringAfterLast(':') ?: uri.toString()
            cfg.edit().putString("treeUri", uri.toString()).apply()
            statusMsg = "تم اختيار المجلد"
        }
    }

    fun scanFiles(): List<FileRow> {
        val tree = folderUri ?: return emptyList()
        val docId = DocumentsContract.getTreeDocumentId(tree)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val items = mutableListOf<FileRow>()
        context.contentResolver.query(childrenUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (c.moveToNext()) {
                val id = if (idIdx >= 0) c.getString(idIdx) else null
                val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null
                if (id != null && name != null && mime != DocumentsContract.Document.MIME_TYPE_DIR) {
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext in listOf("srt","vtt","txt")) {
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        val vid = name.substringBeforeLast('.').let { if (it.endsWith(".ar-orig")) it.removeSuffix(".ar-orig") else it }
                        items.add(FileRow(name=name, id=vid, uri=fileUri))
                    }
                }
            }
        }
        return items.sortedBy { it.name }
    }

    fun updateRow(index: Int, transform: (FileRow) -> FileRow) {
        rows = rows.toMutableList().also { if (index in it.indices) it[index] = transform(it[index]) }
    }

    val total = rows.size
    val done = rows.count { it.status == "ok" }
    val failed = rows.count { it.status == "error" }
    val runningCount = rows.count { it.status == "running" }
    val remaining = total - done

    var showSettings by remember { mutableStateOf(false) }
    if (showSettings) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { showSettings = false }) {
            Surface(modifier = Modifier.fillMaxSize(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { showSettings = false }) { Text("إغلاق") }
                    }
                    Box(Modifier.fillMaxSize()) { SettingsScreen(container = container) }
                }
            }
        }
    }
    Scaffold(topBar = { TopAppBar(title = { Text("SRT QA Dashboard") }, actions = { TextButton(onClick={ showSettings=true }) { Text("الإعدادات") } }) }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { folderPicker.launch(null) }, enabled = !running) { Text("اختيار مجلد") }
                Button(onClick = {
                    rows = scanFiles()
                    statusMsg = "تم اكتشاف ${rows.size} ملف"
                }, enabled = !running) { Text("فحص") }
                Text(folderName.ifBlank { "لم يتم اختيار مجلد" }, fontSize = 12.sp)
            }

            OutlinedTextField(value = promptText, onValueChange = { promptText = it; cfg.edit().putString("prompt", it).apply() }, label = { Text("البرومبت") }, modifier = Modifier.fillMaxWidth().height(120.dp), maxLines = 6)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = keysCountText, onValueChange = { keysCountText = it.filter(Char::isDigit).take(3) }, label = { Text("عدد المفاتيح (0=الكل)") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(value = rpmText, onValueChange = { rpmText = it.filter(Char::isDigit).take(3) }, label = { Text("RPM") }, modifier = Modifier.weight(1f), singleLine = true)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showModels = !showModels }) { Text(if (showModels) "إخفاء النماذج" else "اختيار النماذج") }
                val mlabel = if (selectedModels.isEmpty()) "النموذج: ${defaultModel.ifBlank { "gemini-2.5-flash" }}" else "${selectedModels.size} نماذج"
                Text(mlabel, fontSize = 12.sp)
            }
            if (showModels) {
                val modelNames = if (cachedModels.isEmpty()) listOf("gemini-2.5-flash","gemini-2.5-pro") else cachedModels.map { it.name }
                Column(Modifier.height(140.dp).verticalScroll(rememberScrollState())) {
                    modelNames.take(100).forEach { mn ->
                        val checked = mn in selectedModels
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = checked, onCheckedChange = { on -> selectedModels = if (on) selectedModels + mn else selectedModels - mn })
                            Text(mn, fontSize = 12.sp)
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {
                    if (rows.isEmpty()) { statusMsg = "افحص المجلد أولاً"; return@Button }
                    val allKeys = container.encryptedKeyManager.getApiKeys()
                    if (allKeys.isEmpty()) { statusMsg = "لا توجد مفاتيح"; return@Button }
                    val keysN = keysCountText.toIntOrNull()?.let { if (it <= 0) allKeys.size else it.coerceAtMost(allKeys.size) } ?: allKeys.size
                    val keys = allKeys.take(keysN)
                    val models = if (selectedModels.isNotEmpty()) selectedModels.toList() else listOf(defaultModel.ifBlank { "gemini-2.5-flash" })
                    val rpm = rpmText.toIntOrNull()?.coerceAtLeast(0) ?: 0
                    val minInterval = if (rpm > 0) 60_000L / rpm else 0L
                    val tree = folderUri ?: return@Button
                    stopFlag = false
                    running = true
                    statusMsg = "بدأ..."
                    val keyProgress = "progress_dashboard_${tree}"
                    val startIndex = prefs.getInt(keyProgress, 0).coerceIn(0, rows.size)
                    scope.launch {
                        val keyIndex = AtomicInteger(0)
                        val doneCount = AtomicInteger(0)
                        val sem = Semaphore(max(1, keys.size))
                        val rateMutex = Mutex()
                        var nextAllowedAt = 0L
                        val jobs = rows.indices.drop(startIndex).map { idx ->
                            async(Dispatchers.IO) {
                                sem.acquire()
                                try {
                                    if (stopFlag) return@async
                                    updateRow(idx) { it.copy(status = "running") }
                                    val row = rows[idx]
                                    val content = runCatching { context.contentResolver.openInputStream(row.uri)?.bufferedReader()?.readText()?.take(30000).orEmpty() }.getOrDefault("")
                                    if (content.isBlank()) { updateRow(idx) { it.copy(status="error", code="EMPTY") }; doneCount.incrementAndGet(); return@async }
                                    val fullPrompt = promptText + "\n\nاسم الملف: ${row.name}\nvideo_id:${row.id}\n\nمحتوى الملف:\n" + content
                                    var sent = false
                                    var modelIdx = 0
                                    while (!sent && modelIdx < models.size && !stopFlag) {
                                        val modelName = models[modelIdx]
                                        var tries = 0
                                        var exhausted429 = 0
                                        while (!sent && tries < keys.size && !stopFlag) {
                                            val apiKey = keys[Math.floorMod(keyIndex.getAndIncrement(), keys.size)]
                                            tries++
                                            if (minInterval > 0) {
                                                rateMutex.lock()
                                                try {
                                                    val now = System.currentTimeMillis()
                                                    val waitMs = (nextAllowedAt - now).coerceAtLeast(0)
                                                    nextAllowedAt = maxOf(now, nextAllowedAt) + minInterval
                                                    if (waitMs > 0) delay(waitMs)
                                                } finally { rateMutex.unlock() }
                                            }
                                            updateRow(idx) { it.copy(status="running", model=modelName) }
                                            val full = StringBuilder()
                                            val err = runCatching {
                                                container.geminiChatService.streamChatResponse(apiKey = apiKey, modelName = modelName, promptSystemInstruction = "", history = emptyList(), currentUserMessage = fullPrompt)
                                                    .collect { chunk -> full.append(chunk) }
                                            }.exceptionOrNull()
                                            if (err == null && full.isNotBlank()) {
                                                val answer = full.toString()
                                                saveResultJson(context, tree, row.id, answer)
                                                updateRow(idx) { it.copy(status="ok", code="200", model=modelName) }
                                                val d = doneCount.incrementAndGet()
                                                prefs.edit().putInt(keyProgress, startIndex + d).apply()
                                                sent = true
                                            } else {
                                                val msg = ((err?.message ?: "") + " " + (err?.cause?.message ?: "")).lowercase()
                                                when {
                                                    msg.contains("429") || msg.contains("quota") || msg.contains("resource_exhausted") || msg.contains("rate limit") -> { updateRow(idx) { it.copy(status="429", code="429", model=modelName) }; exhausted429++; }
                                                    msg.contains("403") || msg.contains("permission_denied") || msg.contains("api key not valid") || msg.contains("api_key_invalid") || msg.contains("free tier is not available") -> { updateRow(idx) { it.copy(status="error", code="403", model=modelName) }; }
                                                    msg.contains("503") || msg.contains("overloaded") -> { updateRow(idx) { it.copy(status="429", code="503", model=modelName) }; }
                                                    else -> { updateRow(idx) { it.copy(status="error", code="ERR", model=modelName) }; break }
                                                }
                                            }
                                        }
                                        if (!sent && exhausted429 >= keys.size) { modelIdx++; continue } // move to next model
                                        if (!sent) break
                                    }
                                    if (!sent) updateRow(idx) { r -> if (r.status=="running") r.copy(status="error", code="FAIL") else r }
                                } finally { sem.release() }
                            }
                        }
                        jobs.awaitAll()
                        running = false
                        statusMsg = if (stopFlag) "تم الإيقاف" else "اكتمل"
                    }
                }, enabled = !running) { Text("ابدأ") }
                OutlinedButton(onClick = { stopFlag = true; running = false }, enabled = running) { Text("إيقاف") }
                OutlinedButton(onClick = { prefs.edit().remove("progress_dashboard_${folderUri}").apply(); statusMsg="تم تصفير التقدم" }, enabled = !running) { Text("تصفير") }
            }

            // counters
            Card { Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("الكل", total, Color.Gray); Stat("ناجح", done, Color(0xFF2E7D32)); Stat("شغال", runningCount, Color(0xFF1976D2)); Stat("فشل", failed, Color(0xFFC62828)); Stat("باقي", remaining, Color(0xFFEF6C00))
            }}
            Text(statusMsg, fontSize = 12.sp)

            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(rows) { index, row ->
                    val bg = when(row.status) {
                        "ok" -> Color(0xFFE8F5E9)
                        "error" -> Color(0xFFFFEBEE)
                        "429" -> Color(0xFFFFF3E0)
                        "running" -> Color(0xFFE3F2FD)
                        else -> Color(0xFFF5F5F5)
                    }
                    Row(Modifier.fillMaxWidth().background(bg, RoundedCornerShape(8.dp)).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${index+1}", modifier = Modifier.width(36.dp), fontSize = 12.sp)
                        Column(Modifier.weight(1f)) {
                            Text(row.id, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text("${row.status} ${row.code} ${row.model}", fontSize = 11.sp, color = Color.DarkGray)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun Stat(label:String, value:Int, color:Color){ Column(horizontalAlignment = Alignment.CenterHorizontally){ Text("$value", color=color, fontWeight=FontWeight.Bold); Text(label, fontSize=11.sp) } }

fun saveResultJson(context: android.content.Context, treeUri: Uri, id: String, answer: String) {
    runCatching {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        var resultsFolderId: String? = null
        context.contentResolver.query(childrenUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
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
        else DocumentsContract.createDocument(context.contentResolver, parentDocUri, DocumentsContract.Document.MIME_TYPE_DIR, "SRT_QA_results") ?: parentDocUri
        val outName = "$id.json"
        val targetChildren = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getDocumentId(targetFolderUri))
        context.contentResolver.query(targetChildren, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID); val nIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (c.moveToNext()) { val n = if (nIdx >= 0) c.getString(nIdx) else null; val idv = if (idIdx >= 0) c.getString(idIdx) else null; if (n == outName && idv != null) { DocumentsContract.deleteDocument(context.contentResolver, DocumentsContract.buildDocumentUriUsingTree(treeUri, idv)); break } }
        }
        val outUri = DocumentsContract.createDocument(context.contentResolver, targetFolderUri, "application/json", outName)
        if (outUri != null) context.contentResolver.openOutputStream(outUri, "wt")?.use { it.write(answer.toByteArray()) }
    }
}
