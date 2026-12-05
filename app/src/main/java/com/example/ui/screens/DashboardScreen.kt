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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.di.AppContainer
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
    val status: String = "pending", // pending,running,ok,error,rate,quota
    val code: String = "",
    val detail: String = "",
    val model: String = ""
)

private data class ErrInfo(val code: String, val kind: String, val short: String)

private fun classifyError(err: Throwable?): ErrInfo {
    val raw = ((err?.message ?: "") + " | " + (err?.cause?.message ?: "")).trim()
    val m = raw.lowercase()
    val code = Regex("""\b(400|401|403|404|429|500|503)\b""").find(m)?.groupValues?.get(1) ?: ""
    val isRate = code == "429" || m.contains("resource_exhausted") || m.contains("too many requests") || m.contains("rate limit") || m.contains("quota exceeded") || m.contains("generate_content_free_tier")
    val isBadKey = code == "401" || code == "403" || m.contains("api key not valid") || m.contains("api_key_invalid") || m.contains("permission_denied") || m.contains("leaked") || m.contains("api key expired")
    val isNotFound = code == "404" || m.contains("not found") || m.contains("is not supported")
    val isServer = code == "500" || code == "503" || m.contains("unavailable") || m.contains("overloaded") || m.contains("internal")
    val kind = when {
        isRate && !isBadKey -> "rate"
        isBadKey -> "badkey"
        isNotFound -> "notfound"
        isServer -> "server"
        else -> "error"
    }
    val short = when (kind) {
        "rate" -> "429"
        "badkey" -> "403"
        "notfound" -> "404"
        "server" -> code.ifBlank { "5xx" }
        else -> code.ifBlank { "ERR" }
    }
    val detail = raw.take(120)
    return ErrInfo(short, kind, detail)
}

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
    var statusMsg by remember { mutableStateOf("جاهز") }
    val defaultPrompt = """أنت محلل محتوى تعليمي/دعوي. ستصلك تفريغ (SRT/VTT) لمقطع.
أخرج JSON فقط بالشكل:
{"items":[{"question":"...","answer_hint":"...","timestamps":["00:00:00"],"type":"...","l2":"...","seo_questions":["..."]}]}
قواعد:
- استخرج 5-10 أسئلة تغطي المحتوى.
- نوّع الأسئلة: استفهامية/غير استفهامية، قصيرة/طويلة، سهلة/صعبة، مباشرة/غير مباشرة.
- لكل سؤال اكتب 30-50 صيغة SEO مختلفة في seo_questions (تنويعات كلمات/ترتيب/لهجة/طول) بدون تكرار.
- answer_hint موجز ودقيق ومبني على المقطع فقط.
- timestamps من النص إن وجدت.
- لا تضف أي نص خارج JSON.""" 
    var promptText by remember { mutableStateOf(cfg.getString("prompt", null) ?: defaultPrompt) }
    var rpmText by remember { mutableStateOf(cfg.getInt("rpm", 10).toString()) }
    var showModels by remember { mutableStateOf(false) }
    var showKeys by remember { mutableStateOf(false) }
    var showPrompt by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    val stopFlag = remember { AtomicBoolean(false) }

    val allKeys = remember { mutableStateListOf<String>() }
    LaunchedEffect(Unit) { allKeys.clear(); allKeys.addAll(container.encryptedKeyManager.getApiKeys()) }
    var selectedKeyIdxs by remember { mutableStateOf(setOf<Int>()) }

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
                    if (ext in listOf("srt", "vtt", "txt")) {
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        val vid = name.substringBeforeLast('.').let { if (it.endsWith(".ar-orig")) it.removeSuffix(".ar-orig") else it }
                        items.add(FileRow(name = name, id = vid, uri = fileUri))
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
    val errCount = rows.count { it.status == "error" || it.status == "badkey" || it.status == "notfound" }
    val rateCount = rows.count { it.status == "rate" }
    val runningCount = rows.count { it.status == "running" }
    val remaining = (total - done).coerceAtLeast(0)

    if (showSettings) {
        androidx.compose.ui.window.Dialog(onDismissRequest = {
            showSettings = false
            allKeys.clear(); allKeys.addAll(container.encryptedKeyManager.getApiKeys())
        }) {
            Surface(modifier = Modifier.fillMaxSize(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("الإعدادات", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        TextButton(onClick = { showSettings = false; allKeys.clear(); allKeys.addAll(container.encryptedKeyManager.getApiKeys()) }) { Text("إغلاق") }
                    }
                    Box(Modifier.fillMaxSize()) { SettingsScreen(container = container) }
                }
            }
        }
    }

    val cs = MaterialTheme.colorScheme
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Column { Text("SRT QA", fontWeight = FontWeight.Bold); Text("لوحة المعالجة", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant) } },
                actions = { IconButton(onClick = { showSettings = true }) { Icon(Icons.Filled.Settings, contentDescription = "الإعدادات") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.surface)
            )
        },
        containerColor = cs.background
    ) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(pad).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(bottom = 24.dp)
        ) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("📁", fontSize = 20.sp)
                            Column(Modifier.weight(1f)) {
                                Text(folderName.ifBlank { "لم يتم اختيار مجلد" }, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (total > 0) "$total ملف" else "اختر مجلد SRT/VTT ثم افحص", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { folderPicker.launch(null) }, enabled = !running) { Text("اختيار المجلد") }
                            Button(onClick = { rows = scanFiles(); statusMsg = "تم اكتشاف ${rows.size} ملف" }, enabled = !running && folderUri != null) { Text("فحص") }
                        }
                    }
                }
            }

            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatCard("الكل", total, cs.primary, Modifier.weight(1f))
                    StatCard("ناجح", done, cs.tertiary, Modifier.weight(1f))
                    StatCard("شغال", runningCount, cs.secondary, Modifier.weight(1f))
                    StatCard("خطأ", errCount, cs.error, Modifier.weight(1f))
                    StatCard("باقي", remaining, cs.outline, Modifier.weight(1f))
                }
            }

            item {
                Card(colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("التحكم", fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(value = rpmText, onValueChange = { rpmText = it.filter(Char::isDigit).take(3) }, label = { Text("RPM") }, modifier = Modifier.width(110.dp), singleLine = true)
                            val keysLabel = when {
                                selectedKeyIdxs.isEmpty() -> "المفاتيح: الكل (${allKeys.size})"
                                else -> "المفاتيح: ${selectedKeyIdxs.size}/${allKeys.size}"
                            }
                            OutlinedButton(onClick = { showKeys = !showKeys; showModels = false }) { Text(keysLabel, maxLines = 1) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val mlabel = if (selectedModels.isEmpty()) "النموذج: ${defaultModel.ifBlank { "gemini-2.5-flash" }}" else "نماذج: ${selectedModels.size}"
                            OutlinedButton(onClick = { showModels = !showModels; showKeys = false }) { Text(mlabel, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            TextButton(onClick = { showPrompt = !showPrompt }) { Text(if (showPrompt) "إخفاء البرومبت" else "البرومبت") }
                        }

                        if (showKeys) {
                            Card(colors = CardDefaults.cardColors(containerColor = cs.surfaceContainer), shape = RoundedCornerShape(12.dp)) {
                                Column(Modifier.padding(10.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = { selectedKeyIdxs = allKeys.indices.toSet() }) { Text("تحديد الكل") }
                                        TextButton(onClick = { selectedKeyIdxs = emptySet() }) { Text("إلغاء التحديد (الكل)") }
                                    }
                                    if (allKeys.isEmpty()) Text("لا توجد مفاتيح. أضفها من الإعدادات.", color = cs.error, style = MaterialTheme.typography.bodySmall)
                                    Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                                        allKeys.forEachIndexed { i, k ->
                                            val checked = i in selectedKeyIdxs
                                            val masked = k.take(6) + "..." + k.takeLast(4)
                                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                                Checkbox(checked = checked, onCheckedChange = { on -> selectedKeyIdxs = if (on) selectedKeyIdxs + i else selectedKeyIdxs - i })
                                                Text("${i + 1}. $masked", style = MaterialTheme.typography.bodySmall)
                                            }
                                        }
                                    }
                                    Text("ملاحظة: بدون تحديد = يستخدم كل المفاتيح.", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                                }
                            }
                        }

                        if (showModels) {
                            val modelNames = (if (cachedModels.isEmpty()) listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash") else cachedModels.map { it.name }).distinct()
                            Card(colors = CardDefaults.cardColors(containerColor = cs.surfaceContainer), shape = RoundedCornerShape(12.dp)) {
                                Column(Modifier.padding(10.dp).heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                                    modelNames.forEach { mn ->
                                        val checked = mn in selectedModels
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(checked = checked, onCheckedChange = { on -> selectedModels = if (on) selectedModels + mn else selectedModels - mn })
                                            Text(mn, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                        }

                        if (showPrompt) {
                            OutlinedTextField(value = promptText, onValueChange = { promptText = it; cfg.edit().putString("prompt", it).apply() }, label = { Text("البرومبت") }, modifier = Modifier.fillMaxWidth().height(160.dp), maxLines = 10)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                if (rows.isEmpty()) { statusMsg = "افحص المجلد أولاً"; return@Button }
                                val keys = if (selectedKeyIdxs.isEmpty()) allKeys.toList() else selectedKeyIdxs.sorted().mapNotNull { allKeys.getOrNull(it) }
                                if (keys.isEmpty()) { statusMsg = "لا توجد مفاتيح"; return@Button }
                                val models = if (selectedModels.isNotEmpty()) selectedModels.toList() else listOf(defaultModel.ifBlank { "gemini-2.5-flash" })
                                val rpm = rpmText.toIntOrNull()?.coerceAtLeast(0) ?: 0
                                val minInterval = if (rpm > 0) 60_000L / rpm else 0L
                                val tree = folderUri ?: return@Button
                                stopFlag.set(false)
                                running = true
                                statusMsg = "جارٍ المعالجة..."
                                val keyProgress = "progress_dashboard_${tree}"
                                val startIndex = prefs.getInt(keyProgress, 0).coerceIn(0, rows.size)
                                scope.launch(Dispatchers.IO) {
                                    var keyPos = 0
                                    var nextAllowedAt = 0L
                                    var processed = 0
                                    outer@ for (idx in rows.indices.drop(startIndex)) {
                                        if (stopFlag.get()) break@outer
                                        val rowNow = rows.getOrNull(idx) ?: continue
                                        if (rowNow.status == "ok") { continue }
                                        withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "running", code = "...", detail = "بدء", model = "") } }
                                        val content = runCatching { context.contentResolver.openInputStream(rowNow.uri)?.bufferedReader()?.readText()?.take(30000).orEmpty() }.getOrDefault("")
                                        if (content.isBlank()) {
                                            withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "error", code = "EMPTY", detail = "ملف فارغ") } }
                                            prefs.edit().putInt(keyProgress, idx + 1).apply()
                                            continue
                                        }
                                        val fullPrompt = promptText + "\n\nاسم الملف: ${rowNow.name}\nvideo_id:${rowNow.id}\n\nمحتوى الملف:\n" + content
                                        var sent = false
                                        var stopAll = false
                                        for (modelName in models) {
                                            if (sent || stopAll || stopFlag.get()) break
                                            var consecutive429 = 0
                                            var fullCyclesAll429 = 0
                                            var attempts = 0
                                            val maxAttempts = keys.size * 3 // safety cap
                                            while (!sent && !stopAll && !stopFlag.get() && attempts < maxAttempts) {
                                                val key = keys[Math.floorMod(keyPos, keys.size)]
                                                val keyNum = Math.floorMod(keyPos, keys.size) + 1
                                                keyPos++
                                                attempts++
                                                if (minInterval > 0) {
                                                    val now = System.currentTimeMillis()
                                                    val waitMs = (nextAllowedAt - now).coerceAtLeast(0)
                                                    nextAllowedAt = maxOf(now, nextAllowedAt) + minInterval
                                                    if (waitMs > 0) delay(waitMs)
                                                }
                                                withContext(Dispatchers.Main) {
                                                    statusMsg = "ملف ${startIndex + processed + 1}/${rows.size} · مفتاح $keyNum/${keys.size} · $modelName"
                                                    updateRow(idx) { it.copy(status = "running", code = "...", detail = "مفتاح $keyNum/${keys.size}", model = modelName) }
                                                }
                                                val full = StringBuilder()
                                                val err = runCatching {
                                                    container.geminiChatService.streamChatResponse(apiKey = key, modelName = modelName, promptSystemInstruction = "", history = emptyList(), currentUserMessage = fullPrompt)
                                                        .collect { chunk -> full.append(chunk) }
                                                }.exceptionOrNull()
                                                if (err == null && full.isNotBlank()) {
                                                    val answer = full.toString()
                                                    saveResultJson(context, tree, rowNow.id, answer)
                                                    prefs.edit().putInt(keyProgress, idx + 1).apply()
                                                    withContext(Dispatchers.Main) {
                                                        updateRow(idx) { it.copy(status = "ok", code = "200", detail = "مفتاح $keyNum", model = modelName) }
                                                        statusMsg = "تم ${idx + 1}/${rows.size}"
                                                    }
                                                    sent = true
                                                    break
                                                } else {
                                                    val info = classifyError(err ?: RuntimeException("empty response"))
                                                    when (info.kind) {
                                                        "rate" -> {
                                                            consecutive429++
                                                            withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "rate", code = info.code, detail = "429 مفتاح $keyNum", model = modelName) } }
                                                            if (consecutive429 >= keys.size) {
                                                                fullCyclesAll429++
                                                                consecutive429 = 0
                                                                if (fullCyclesAll429 >= 2) {
                                                                    stopAll = true
                                                                    withContext(Dispatchers.Main) { statusMsg = "توقف: كل المفاتيح 429 (دورتين) على $modelName" }
                                                                    break
                                                                }
                                                                // دورة كاملة 429 -> نعود لأول مفتاح ونكمل (المؤشر بالفعل دار بالمودولو)
                                                                withContext(Dispatchers.Main) { statusMsg = "كل المفاتيح 429 - إعادة المحاولة من المفتاح الأول..." }
                                                                continue
                                                            }
                                                            continue // جرّب المفتاح التالي
                                                        }
                                                        "badkey" -> {
                                                            consecutive429 = 0
                                                            withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "error", code = info.code, detail = "مفتاح غير صالح $keyNum", model = modelName) } }
                                                            continue // جرّب المفتاح التالي
                                                        }
                                                        "notfound" -> {
                                                            withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "error", code = info.code, detail = "موديل غير متاح", model = modelName) } }
                                                            break // جرّب موديل آخر
                                                        }
                                                        "server" -> {
                                                            consecutive429 = 0
                                                            withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "rate", code = info.code, detail = "خطأ خادم $keyNum", model = modelName) } }
                                                            continue
                                                        }
                                                        else -> {
                                                            consecutive429 = 0
                                                            withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "error", code = info.code, detail = info.short.take(40), model = modelName) } }
                                                            break
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        if (stopAll) { stopFlag.set(true); break@outer }
                                        if (!sent && !stopFlag.get()) {
                                            withContext(Dispatchers.Main) { updateRow(idx) { r -> if (r.status == "ok") r else r.copy(status = "error", detail = r.detail.ifBlank { "فشل" }) } }
                                        }
                                        prefs.edit().putInt(keyProgress, idx + 1).apply()
                                    }
                                    withContext(Dispatchers.Main) {
                                        running = false
                                        val doneNow = rows.count { it.status == "ok" }
                                        statusMsg = if (stopFlag.get()) "تم الإيقاف ($doneNow/${rows.size} ناجح)" else "اكتمل ($doneNow/${rows.size} ناجح)"
                                    }
                                }
                            }, enabled = !running, modifier = Modifier.weight(1f)) {
                                Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("بدء")
                            }
                            FilledTonalButton(onClick = { stopFlag.set(true); running = false; statusMsg = "تم الإيقاف" }, enabled = running) {
                                Icon(Icons.Filled.Stop, null); Spacer(Modifier.width(6.dp)); Text("إيقاف")
                            }
                            OutlinedButton(onClick = { prefs.edit().remove("progress_dashboard_${folderUri}").apply(); rows = rows.map { it.copy(status = "pending", code = "", detail = "", model = "") }; statusMsg = "تم تصفير التقدم" }, enabled = !running) { Text("تصفير") }
                        }
                        Text(statusMsg, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            }
            item {
                Text("الملفات", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
            }

            itemsIndexed(rows, key = { _, r -> r.name }) { index, row ->
                val (bg, fg, label) = when (row.status) {
                    "ok" -> Triple(cs.tertiaryContainer, cs.onTertiaryContainer, "ناجح")
                    "running" -> Triple(cs.secondaryContainer, cs.onSecondaryContainer, "جارٍ")
                    "rate" -> Triple(cs.errorContainer.copy(alpha = 0.7f), cs.onErrorContainer, "حد/429")
                    "error", "badkey", "notfound" -> Triple(cs.errorContainer, cs.onErrorContainer, "خطأ")
                    else -> Triple(cs.surfaceContainerHigh, cs.onSurfaceVariant, "انتظار")
                }
                Card(colors = CardDefaults.cardColors(containerColor = bg), shape = RoundedCornerShape(14.dp)) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(28.dp).clip(CircleShape).background(fg.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                            Text("${index + 1}", style = MaterialTheme.typography.labelSmall, color = fg, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(row.id, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, color = fg)
                            val sub = listOf(label, row.code.takeIf { it.isNotBlank() }, row.model.takeIf { it.isNotBlank() }, row.detail.takeIf { it.isNotBlank() }).filterNotNull().joinToString(" · ")
                            Text(sub, style = MaterialTheme.typography.labelSmall, color = fg.copy(alpha = 0.85f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        StatusDot(row.status, cs)
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusDot(status: String, cs: ColorScheme) {
    val color = when (status) {
        "ok" -> cs.tertiary
        "running" -> cs.secondary
        "rate" -> cs.error.copy(alpha = 0.8f)
        "error", "badkey", "notfound" -> cs.error
        else -> cs.outline
    }
    Box(Modifier.size(10.dp).clip(CircleShape).background(color))
}

@Composable
private fun StatCard(label: String, value: Int, color: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Card(modifier = modifier, colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow), shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("$value", fontWeight = FontWeight.Bold, color = color, fontSize = 18.sp)
            Text(label, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        }
    }
}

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
