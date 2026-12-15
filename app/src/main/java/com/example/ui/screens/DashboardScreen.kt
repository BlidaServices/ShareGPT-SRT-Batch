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
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.sync.withPermit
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
    val model: String = "",
    val durationSec: Int = 0,
    val chunksTotal: Int = 1,
    val chunksDone: Int = 0,
    val chunksActive: Int = 0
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
    val defaultPrompt = """أنت محلل محتوى عربي متخصص في استخراج SEO من فيديوهات/بثوث يوتيوب اعتمادًا على (العنوان + الكابشن/SRT الموقّت).

المهمة:
حلّل المحتوى المُعطى وأخرج نتيجة JSON فقط (بدون أي شرح خارج JSON) حسب المخطط أدناه.

قواعد إلزامية:
1) لا تخترع معلومات غير موجودة في الكابشن/العنوان.
2) استخدم اللغة العربية الواضحة، واجعل الصياغة طبيعية وقابلة للبحث (SEO).
3) لكل عنصر زمني يجب أن يكون هناك توقيت محدد (start_time و end_time) مأخوذ من الكابشن/SRT.
4) صنّف كل عنصر زمني:
   - item_type = "question": عندما يكون المحتوى يصلح كسؤال بحثي وله جواب واضح من الكابشن.
   - item_type = "topic": عندما يكون المقطع مجرد موضوع/محور يتم التحدث عنه وليس سؤالًا وجوابًا.
5) إذا كان item_type = "question":
   - اكتب "text" بصيغة سؤال SEO واضح ومباشر عن المسألة نفسها.
   - املأ "answer_hint_from_caption" بملخص جواب قصير مستخرج من الكابشن.
6) إذا كان item_type = "topic":
   - اكتب "text" كعنوان/وصف موضوع واضح (صالح كفصل).
   - اجعل "answer_hint_from_caption" = null (لا حاجة لجواب).
7) التوقيتات يجب أن تكون سلسلة مترابطة بدون فجوات:
   - رتّب timed_seo_items زمنيًا من البداية إلى النهاية.
   - ممنوع القفز الزمني الكبير (مثل 10 دقائق، 20 دقيقة، نصف ساعة، ساعة).
   - يجب أن يبدأ العنصر التالي عند نهاية العنصر السابق تقريبًا (فجوة مسموحة صغيرة جدًا بسبب فروقات SRT فقط، بحد أقصى 5 ثوانٍ).
   - غطِّ المحتوى المُعطى كسلسلة متصلة من أول توقيت موجود في الكابشن إلى آخر توقيت موجود فيه.
   - لا تتوقف مبكرًا مهما كان طول النص.
   - إذا وُجد صمت/جزء بدون كابشن فعليًا، اذكر ذلك في coverage_notes ولا تترك قفزًا غير مبرر.
8) استخرج SEO للعنوان وأعد صياغة العنوان إلى عدة أسئلة بحثية.
9) اقترح عناوين مناسبة للمقطع اعتمادًا على الكابشن (عناوين قابلة للنشر/SEO).
10) حلّل الكابشن واستخرج المواضيع/الكيانات البارزة في المقطع (مثل هاشتاغات/محاور) مع نسبة مئوية لكل عنصر.
   - قد يكون العنصر: شخص، فرقة، طائفة، شركة، مجال، دولة، حزب، حدث، مناظرة، تجارة، منتج، فكرة، مكان، أو أي محور آخر ظاهر في المحتوى.
   - لا تقيّد التصنيف بنوع واحد؛ استخرج ما هو بارز فعلًا في الكابشن.
   - لكل عنصر اذكر النوع (topic_type) بشكل مختصر وواضح.
   - اجعل النسب نسب حضور/هيمنة تقريبية داخل المقطع.
   - اجعل مجموع النسب = 100% (قرّب الأرقام عند الحاجة).
11) إذا لم تتوفر معلومة، ضع null أو [] حسب الحقل.
12) ممنوع في حقول SEO والفصول ذكر "المتحدث/الشيخ/المقدم/القارئ/يقول المتحدث/كما يشرح المتحدث" أو أي صياغة تدور حول المتحدث. صِغ المسألة أو السؤال أو عنوان الفصل مباشرة وبشكل قابل للبحث (مثال جيد: "ما معنى قوله تعالى وهو معكم أينما كنتم؟" / "الفرق بين معية الله العامة والخاصة" — مثال سيئ: "كيف يشرح المتحدث معنى...").
13) الفصول (chapters) يجب أن تُبنى من timed_seo_items نفسها (1:1) بدون نقص:
   - لكل عنصر في timed_seo_items أنشئ فصلًا مطابقًا بنفس start_time وend_time.
   - عنوان الفصل = نفس نص العنصر (أو إعادة صياغة طفيفة جدًا ليكون عنوان فصل واضح) مع الحفاظ على المعنى.
   - ممنوع أن يكون عدد الفصول أقل من عدد العناصر، وممنوع أن تتوقف الفصول قبل نهاية آخر عنصر.
14) اجعل timed_seo_items.text مناسبًا أيضًا كعنوان فصل/قسم (واضح، مباشر، قابل للبحث).
15) قاعدة التقسيم الذكي (مهم): قد يُرسل لك جزء (chunk) من مقطع طويل. في هذه الحالة:
   - اعتبر هذا الجزء نطاق عملك وغطِّه بالكامل من أول توقيت فيه إلى آخر توقيت فيه.
   - لا تلخّص الجزء تلخيصًا عامًا؛ استخرج العناصر والفصول داخله بالتفصيل.
   - يجب أن ينتهي آخر timed_seo_item وآخر chapter عند آخر توقيت موجود في هذا الجزء.
16) كثافة التغطية حسب المدة (التزم بها قدر الإمكان):
   - أقل من 5 دقائق: 3–8 عناصر/فصول
   - 5–10 دقائق: 6–12
   - 10–20 دقيقة: 10–20
   - 20–30 دقيقة: 16–30
   - أكثر من 30 دقيقة: عنصر تقريبًا كل 60–90 ثانية
17) إذا وُجدت بيانات وصفية في الإدخال (video_id/duration_seconds/original_title/channel_name) انسخها كما هي ولا تخمّنها.
18) أخرج JSON صالحًا فقط، بدون أي نص إضافي.

المخطط المطلوب:
{
  "video_id": "string",
  "channel_name": "string",
  "duration_seconds": 0,
  "original_title": "string",
  "title_seo": "string",
  "title_seo_questions": ["string"],
  "suggested_titles_from_caption": ["string"],
  "dominant_topics": [{"topic":"string","topic_type":"string","percentage":0,"evidence_keywords":["string"]}],
  "chapters": [{"title":"string","start_time":"HH:MM:SS","end_time":"HH:MM:SS"}],
  "timed_seo_items": [{"item_type":"question|topic","text":"string","start_time":"HH:MM:SS","end_time":"HH:MM:SS","answer_hint_from_caption":"string or null","keywords":["string"]}],
  "coverage_notes": "string or null",
  "hashtags": ["string"]
}

قيود الجودة:
- title_seo_questions: من 3 إلى 7 أسئلة.
- suggested_titles_from_caption: من 5 إلى 10 عناوين.
- dominant_topics: من 3 إلى 8 عناصر مرتبة تنازليًا حسب النسبة.
- chapters: يجب أن تكون 1:1 مع timed_seo_items (نفس العدد ونفس التوقيت) وتغطي المحتوى حتى آخر توقيت.
- timed_seo_items: سلسلة زمنية متصلة تغطي المحتوى المُعطى حتى آخر توقيت بدون فجوات كبيرة أو قفزات، وصيغتها صالحة كفصول/عناوين مسائل.
- عدد العناصر/الفصول يجب أن يراعي مدة المحتوى (لا تكتفِ بعدد قليل لمقطع طويل).
- لا تكرار حرفي في الأسئلة/العناوين/العناصر الزمنية.
- answer_hint_from_caption يكون نصًا عندما item_type = "question"، وnull عندما item_type = "topic".

حلّل هذا المحتوى وأعد JSON فقط حسب المخطط المطلوب."""

    var promptText by remember { mutableStateOf(cfg.getString("prompt", null) ?: defaultPrompt) }
    var rpmText by remember { mutableStateOf("0") }
    var showModels by remember { mutableStateOf(false) }
    var showKeys by remember { mutableStateOf(false) }
    var showPrompt by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    val stopFlag = remember { AtomicBoolean(false) }
    var parallelMode by remember { mutableStateOf(false) }
    var parallelCountText by remember { mutableStateOf("4") }
    var splitByKey by remember { mutableStateOf(false) }
    var selectedKeyTab by remember { mutableStateOf(0) } // 0=all, 1..n = key index
    var splitLong by remember { mutableStateOf(true) }
    var parallelFileChunks by remember { mutableStateOf(cfg.getBoolean("parallel_file_chunks", false)) }
    var duckChunkMode by remember { mutableStateOf(cfg.getString("duck_chunk_mode", if (parallelFileChunks) "global_chunks" else "file_chunks") ?: "file_chunks") } // file_chunks | global_chunks
    var sortByDuration by remember { mutableStateOf(false) } // false=asc, true toggle handled by button
    var smartRolling by remember { mutableStateOf(cfg.getBoolean("smart_rolling", true)) }
    var staggerSecText by remember { mutableStateOf(cfg.getString("stagger_sec", "3") ?: "3") }

    var provider by remember { mutableStateOf(cfg.getString("provider", "GEMINI") ?: "GEMINI") } // GEMINI | DUCKAI
    var duckBaseUrl by remember { mutableStateOf(cfg.getString("duck_base", "http://127.0.0.1:8080/v1") ?: "http://127.0.0.1:8080/v1") }
    var duckEndpointsText by remember { mutableStateOf(cfg.getString("duck_endpoints", duckBaseUrl) ?: duckBaseUrl) }
    var selectedEndpointIdxs by remember { mutableStateOf(setOf<Int>()) } // empty = all
    var showEndpoints by remember { mutableStateOf(false) }
    var duckBatchText by remember { mutableStateOf(cfg.getString("duck_batch", "0") ?: "0") } // 0 = auto
    var duckParallelText by remember { mutableStateOf(cfg.getString("duck_parallel", "0") ?: "0") } // 0 = auto
    var duckCheckMsg by remember { mutableStateOf("") }
    var duckCheckRunning by remember { mutableStateOf(false) }
    var duckModel by remember { mutableStateOf(cfg.getString("duck_model", "gpt-6-luna") ?: "gpt-6-luna") }
    var duckModels by remember { mutableStateOf(listOf<String>()) }
    var duckModelsLoading by remember { mutableStateOf(false) }
    var showDuckModels by remember { mutableStateOf(false) }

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

    fun parseDurationSecFromUri(uri: Uri): Int {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { br ->
                var last = 0
                var line: String?
                val re = Regex("""(\d{2}):(\d{2}):(\d{2})[,.]\d+""")
                while (br.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if ("-->" in l) {
                        val m = re.findAll(l).lastOrNull()
                        if (m != null) {
                            val (h,mm,s) = m.destructured
                            last = h.toInt()*3600 + mm.toInt()*60 + s.toInt()
                        }
                    }
                }
                last
            } ?: 0
        }.getOrDefault(0)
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
                    if (ext in listOf("srt", "vtt", "txt", "json")) {
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        val vid = name.substringBeforeLast('.').let { if (it.endsWith(".ar-orig")) it.removeSuffix(".ar-orig") else it }
                        items.add(FileRow(name = name, id = vid, uri = fileUri, durationSec = 0, chunksTotal = 1, chunksDone = 0))
                    }
                }
            }
        }
        return items.sortedBy { it.name }
    }

    fun updateRow(index: Int, transform: (FileRow) -> FileRow) {
        rows = rows.toMutableList().also { if (index in it.indices) it[index] = transform(it[index]) }
    }

    fun duckEndpoints(): List<String> {
        val list = duckEndpointsText.lines()
            .flatMap { it.split(",", ";") }
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotBlank() }
        return list.ifEmpty { listOf(duckBaseUrl.ifBlank { "http://127.0.0.1:8080/v1" }.trimEnd('/')) }
    }

    fun selectedDuckEndpoints(): List<String> {
        val all = duckEndpoints()
        return if (selectedEndpointIdxs.isEmpty()) all else selectedEndpointIdxs.sorted().mapNotNull { all.getOrNull(it) }.ifEmpty { all }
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
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val runningIndex = rows.indexOfFirst { it.status == "running" }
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
        Box(Modifier.fillMaxSize().padding(pad)) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(bottom = 90.dp)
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
                            Button(onClick = {
                            scope.launch(Dispatchers.IO) {
                                val treeNow = folderUri ?: return@launch
                                withContext(Dispatchers.Main) { statusMsg = "جارٍ الفحص..." }
                                val scanned = scanFiles()
                                val existing = loadExistingResultIds(context, treeNow)
                                withContext(Dispatchers.Main) {
                                    rows = scanned.map { r -> if (r.id in existing) r.copy(status = "ok", code = "200", detail = "موجود مسبقًا") else r }
                                    statusMsg = "تم اكتشاف ${scanned.size} ملف · جارٍ حساب المدد..."
                                }
                                val updated = scanned.map { r ->
                                    val dur = parseDurationSecFromUri(r.uri)
                                    val chunks = if (dur >= 3600) ((dur + 1799) / 1800) else 1
                                    val base = r.copy(durationSec = dur, chunksTotal = chunks)
                                    if (r.id in existing) base.copy(status = "ok", code = "200", detail = "موجود مسبقًا", chunksDone = chunks) else base
                                }
                                withContext(Dispatchers.Main) {
                                    rows = updated
                                    val okCount = updated.count { it.status == "ok" }
                                    statusMsg = "تم اكتشاف ${updated.size} ملف (ناجح مسبقًا: $okCount)"
                                }
                            }
                        }, enabled = !running && folderUri != null) { Text("فحص") }
                        }
                    }
                }
            }

            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatCard("الكل", total, cs.primary, Modifier.weight(1f))
                    StatCard("ناجح", done, Color(0xFF22C55E), Modifier.weight(1f))
                    StatCard("شغال", runningCount, cs.secondary, Modifier.weight(1f))
                    StatCard("خطأ", errCount, cs.error, Modifier.weight(1f))
                    StatCard("باقي", remaining, cs.outline, Modifier.weight(1f))
                }
            }

            item {
                Card(colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("التحكم", fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            FilterChip(selected = provider == "GEMINI", onClick = { provider = "GEMINI"; cfg.edit().putString("provider", provider).apply() }, label = { Text("Gemini") })
                            FilterChip(selected = provider == "DUCKAI", onClick = { provider = "DUCKAI"; cfg.edit().putString("provider", provider).apply() }, label = { Text("Duck.ai (محلي)") })
                        }
                        if (provider == "DUCKAI") {
                            OutlinedTextField(
                                value = duckEndpointsText,
                                onValueChange = {
                                    duckEndpointsText = it
                                    cfg.edit().putString("duck_endpoints", it).apply()
                                    val first = it.lines().flatMap { l -> l.split(",", ";") }.map { l -> l.trim().trimEnd('/') }.firstOrNull { l -> l.isNotBlank() } ?: duckBaseUrl
                                    duckBaseUrl = first
                                    cfg.edit().putString("duck_base", first).apply()
                                },
                                label = { Text("Duck Endpoints / Proxies (سطر لكل endpoint)") },
                                modifier = Modifier.fillMaxWidth().height(110.dp),
                                maxLines = 5
                            )
                            val epsAll = duckEndpoints()
                            val epsLabel = when {
                                selectedEndpointIdxs.isEmpty() -> "Endpoints: الكل (${epsAll.size})"
                                else -> "Endpoints: ${selectedEndpointIdxs.size}/${epsAll.size}"
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedButton(onClick = { showEndpoints = !showEndpoints; showKeys = false; showModels = false }) { Text(epsLabel, maxLines = 1) }
                                OutlinedTextField(
                                    value = duckBatchText,
                                    onValueChange = { duckBatchText = it.filter(Char::isDigit).take(2); cfg.edit().putString("duck_batch", duckBatchText).apply() },
                                    label = { Text("دفعة/متزامن (0=كل المحدد)") },
                                    modifier = Modifier.width(170.dp),
                                    singleLine = true
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = duckParallelText,
                                    onValueChange = { duckParallelText = it.filter(Char::isDigit).take(2); cfg.edit().putString("duck_parallel", duckParallelText).apply() },
                                    label = { Text("توازي للرابط الواحد (0=تلقائي)") },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true
                                )
                                OutlinedButton(onClick = {
                                    duckCheckRunning = true
                                    duckCheckMsg = "جارٍ التحقق..."
                                    scope.launch {
                                        val ep = selectedDuckEndpoints().firstOrNull() ?: duckEndpoints().firstOrNull() ?: duckBaseUrl
                                        val result = runCatching {
                                            val models = com.example.data.duck.DuckAiClient.fetchModels(ep)
                                            var backendCount: Int? = null
                                            runCatching {
                                                val conn = java.net.URL(ep.trimEnd('/') + "/__status").openConnection() as java.net.HttpURLConnection
                                                conn.connectTimeout = 8000; conn.readTimeout = 8000
                                                val txt = conn.inputStream.bufferedReader().readText()
                                                conn.disconnect()
                                                val m = Regex("\"backends\"\\s*:\\s*(\\d+)").find(txt)
                                                backendCount = m?.groupValues?.getOrNull(1)?.toIntOrNull()
                                            }
                                            Triple(true, models.size, backendCount)
                                        }
                                        duckCheckMsg = result.fold(
                                            onSuccess = { (_, mCount, bCount) ->
                                                val b = if (bCount != null) " | backends=$bCount" else " | backends=غير معروف"
                                                val suggested = bCount ?: epsAll.size.coerceAtLeast(1)
                                                "OK: models=$mCount$b. يمكنك ضبط التوازي = $suggested"
                                            },
                                            onFailure = { e -> "فشل: ${e.message?.take(120)}" }
                                        )
                                        if (result.isSuccess) {
                                            val bCount = result.getOrNull()?.third
                                            if (bCount != null && bCount > 0 && duckParallelText == "0") {
                                                duckParallelText = bCount.toString()
                                                cfg.edit().putString("duck_parallel", duckParallelText).apply()
                                            }
                                        }
                                        duckCheckRunning = false
                                    }
                                }, enabled = !duckCheckRunning) { Text(if (duckCheckRunning) "..." else "تحقق الرابط") }
                            }
                            if (duckCheckMsg.isNotBlank()) {
                                Text(duckCheckMsg, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                            if (showEndpoints) {
                                Card(colors = CardDefaults.cardColors(containerColor = cs.surfaceContainer), shape = RoundedCornerShape(12.dp)) {
                                    Column(Modifier.padding(10.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TextButton(onClick = { selectedEndpointIdxs = epsAll.indices.toSet() }) { Text("تحديد الكل") }
                                            TextButton(onClick = { selectedEndpointIdxs = emptySet() }) { Text("إلغاء التحديد (الكل)") }
                                        }
                                        Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                                            epsAll.forEachIndexed { i, ep ->
                                                val checked = i in selectedEndpointIdxs
                                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                                    Checkbox(checked = checked, onCheckedChange = { on -> selectedEndpointIdxs = if (on) selectedEndpointIdxs + i else selectedEndpointIdxs - i })
                                                    Text("${i + 1}. ${ep.removePrefix("http://").removePrefix("https://")}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                        }
                                        Text("بدون تحديد = يستخدم كل الـ endpoints.", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(value = duckModel, onValueChange = { duckModel = it; cfg.edit().putString("duck_model", it).apply() }, label = { Text("موديل Duck") }, modifier = Modifier.weight(1f), singleLine = true)
                                OutlinedButton(onClick = {
                                    duckModelsLoading = true
                                    statusMsg = "جلب النماذج..."
                                    scope.launch {
                                        val ep = selectedDuckEndpoints().firstOrNull() ?: duckEndpoints().firstOrNull() ?: duckBaseUrl
                                        runCatching { com.example.data.duck.DuckAiClient.fetchModels(ep) }
                                            .onSuccess { list -> duckModels = list; showDuckModels = list.isNotEmpty(); statusMsg = "تم جلب ${list.size} نموذج من $ep" }
                                            .onFailure { e -> statusMsg = "فشل جلب النماذج: ${e.message?.take(120)}" }
                                        duckModelsLoading = false
                                    }
                                }, enabled = !duckModelsLoading) { Text(if (duckModelsLoading) "..." else "عرض النماذج") }
                            }
                            if (showDuckModels && duckModels.isNotEmpty()) {
                                Card(colors = CardDefaults.cardColors(containerColor = cs.surfaceContainer), shape = RoundedCornerShape(12.dp)) {
                                    Column(Modifier.padding(10.dp).heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                                        duckModels.forEach { m ->
                                            TextButton(onClick = { duckModel = m; cfg.edit().putString("duck_model", m).apply(); showDuckModels = false }) { Text(m) }
                                        }
                                    }
                                }
                            }
                            Text("تقسيم ذكي لملفات SRT/VTT حسب حد Duck (~16000 حرف/طلب). التوازي يتم عبر تعدد الـ endpoints.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(value = rpmText, onValueChange = { rpmText = it.filter(Char::isDigit).take(3) }, label = { Text("RPM (0=بدون)") }, modifier = Modifier.width(130.dp), singleLine = true)
                            if (provider == "GEMINI") {
                                val keysLabel = when {
                                    selectedKeyIdxs.isEmpty() -> "المفاتيح: الكل (${allKeys.size})"
                                    else -> "المفاتيح: ${selectedKeyIdxs.size}/${allKeys.size}"
                                }
                                OutlinedButton(onClick = { showKeys = !showKeys; showModels = false }) { Text(keysLabel, maxLines = 1) }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            FilterChip(
                                selected = parallelMode,
                                onClick = { parallelMode = !parallelMode },
                                label = { Text(if (parallelMode) "توازي المفاتيح: مفعل" else "توازي المفاتيح: معطل") }
                            )
                            if (parallelMode) {
                                Text("عامل واحد لكل مفتاح/مشروع", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            FilterChip(
                                selected = splitByKey,
                                onClick = { splitByKey = !splitByKey },
                                label = { Text(if (splitByKey) "عرض حسب المفتاح: مفعل" else "عرض حسب المفتاح") }
                            )
                            FilterChip(
                                selected = splitLong,
                                onClick = { splitLong = !splitLong },
                                label = { Text(if (splitLong) "تقسيم تلقائي: مفعل" else "تقسيم تلقائي: معطل") }
                            )
                        }
                        if (provider == "DUCKAI") {
                            Text("وضع معالجة Duck:", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                FilterChip(
                                    selected = duckChunkMode == "file_chunks",
                                    onClick = { duckChunkMode = "file_chunks"; parallelFileChunks = false; cfg.edit().putString("duck_chunk_mode", "file_chunks").putBoolean("parallel_file_chunks", false).apply() },
                                    label = { Text("ملفات متعددة بالتوازي (حسب عدد البروكسيات)") }
                                )
                                FilterChip(
                                    selected = duckChunkMode == "global_chunks",
                                    onClick = { duckChunkMode = "global_chunks"; parallelFileChunks = true; cfg.edit().putString("duck_chunk_mode", "global_chunks").putBoolean("parallel_file_chunks", true).apply() },
                                    label = { Text("أجزاء ملف واحد/عدة ملفات دفعة واحدة (حسب الأجزاء والبروكسيات)") }
                                )
                            }
                            Text(
                                if (duckChunkMode == "global_chunks")
                                    "مفعّل: يقسم البروكسيات على الأجزاء مباشرة. مثال: ملف واحد مقسّم 20 جزءًا → يُعالج 20 جزءًا معًا، والمتبقي يذهب لأجزاء الملف التالي."
                                else
                                    "مفعّل: كل بروكسي/endpoint يعالج ملفًا مختلفًا بالتوازي (الأجزاء داخل الملف تسلسلية).",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                FilterChip(
                                    selected = parallelFileChunks,
                                    onClick = { parallelFileChunks = !parallelFileChunks; cfg.edit().putBoolean("parallel_file_chunks", parallelFileChunks).apply() },
                                    label = { Text(if (parallelFileChunks) "توازي أجزاء الملف الواحد: مفعل" else "توازي أجزاء الملف الواحد: معطل") }
                                )
                                if (parallelFileChunks) {
                                    Text("يسرّع الملف الواحد بتوازي الأجزاء (حسب المفاتيح/Endpoints)", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            FilterChip(
                                selected = smartRolling,
                                onClick = { smartRolling = !smartRolling; cfg.edit().putBoolean("smart_rolling", smartRolling).apply() },
                                label = { Text(if (smartRolling) "وضع ذكي متدرج: مفعل" else "وضع ذكي متدرج: معطل") }
                            )
                            if (smartRolling) {
                                OutlinedTextField(value = staggerSecText, onValueChange = { staggerSecText = it.filter(Char::isDigit).take(2); cfg.edit().putString("stagger_sec", staggerSecText).apply() }, label = { Text("فاصل البدء (ث)") }, modifier = Modifier.width(120.dp), singleLine = true)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = {
                                val asc = rows.sortedBy { it.durationSec }
                                rows = asc
                                statusMsg = "تم الترتيب: من الأقصر للأطول"
                            }, enabled = !running && rows.isNotEmpty()) { Text("ترتيب ↑ أقصر") }
                            OutlinedButton(onClick = {
                                val desc = rows.sortedByDescending { it.durationSec }
                                rows = desc
                                statusMsg = "تم الترتيب: من الأطول للأقصر"
                            }, enabled = !running && rows.isNotEmpty()) { Text("ترتيب ↓ أطول") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (provider == "GEMINI") {
                                val mlabel = if (selectedModels.isEmpty()) "النموذج: ${defaultModel.ifBlank { "gemini-2.5-flash" }}" else "نماذج: ${selectedModels.size}"
                                OutlinedButton(onClick = { showModels = !showModels; showKeys = false }) { Text(mlabel, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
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
                                if (provider == "GEMINI" && keys.isEmpty()) { statusMsg = "لا توجد مفاتيح"; return@Button }
                                val models = if (provider == "DUCKAI") listOf(duckModel.ifBlank { "gpt-6-luna" }) else (if (selectedModels.isNotEmpty()) selectedModels.toList() else listOf(defaultModel.ifBlank { "gemini-2.5-flash" }))
                                val rpm = rpmText.toIntOrNull()?.coerceAtLeast(0) ?: 0
                                val minInterval = if (rpm > 0) 60_000L / rpm else 0L
                                val tree = folderUri ?: return@Button
                                stopFlag.set(false)
                                running = true
                                statusMsg = "جارٍ المعالجة..."
                                val keyProgress = "progress_dashboard_${tree}"
                                val startIndex = rows.indexOfFirst { it.status != "ok" }.let { if (it >= 0) it else rows.size }
                                scope.launch(Dispatchers.IO) {
                                    try {
                                    val rateMutex = Mutex()
                                    var nextAllowedAt = 0L
                                    val doneCounter = AtomicInteger(rows.count { it.status == "ok" })

                                    val blockedModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                                    val stickyKeyIndex = AtomicInteger(0) // مفتاح حالي ثابت حتى يصيب 429
                                    val exhaustedKeysByModel = java.util.concurrent.ConcurrentHashMap<String, MutableSet<Int>>()
                                    val nextAllowedByKey = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicLong>()

                                    val duckEps = if (provider == "DUCKAI") selectedDuckEndpoints() else emptyList()
                                    val duckEpIndex = AtomicInteger(0)
                                    val duckNextAllowed = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
                                    val duckCooldownMs = 15_000L
                                    val duckParallelWanted = (duckParallelText.toIntOrNull() ?: 0).let { if (it <= 0) duckEps.size.coerceAtLeast(1) else it }
                                    val duckBatchWanted = (duckBatchText.toIntOrNull() ?: 0).let { if (it <= 0) duckParallelWanted else it }

                                    suspend fun pickDuckEndpoint(): String {
                                        val eps = duckEps.ifEmpty { listOf(duckBaseUrl.ifBlank { "http://127.0.0.1:8080/v1" }.trimEnd('/')) }
                                        while (!stopFlag.get()) {
                                            val now = System.currentTimeMillis()
                                            var chosenIdx = -1
                                            var minWait = Long.MAX_VALUE
                                            for (i in eps.indices) {
                                                val idx = (Math.floorMod(duckEpIndex.get(), eps.size) + i) % eps.size
                                                val ep = eps[idx]
                                                val nextAt = duckNextAllowed.getOrPut(ep) { java.util.concurrent.atomic.AtomicLong(0L) }.get()
                                                val wait = (nextAt - now).coerceAtLeast(0L)
                                                if (wait < minWait) {
                                                    minWait = wait
                                                    chosenIdx = idx
                                                    if (wait == 0L) break
                                                }
                                            }
                                            val idx = if (chosenIdx >= 0) chosenIdx else 0
                                            val ep = eps[idx]
                                            val ref = duckNextAllowed.getOrPut(ep) { java.util.concurrent.atomic.AtomicLong(0L) }
                                            val wait = (ref.get() - System.currentTimeMillis()).coerceAtLeast(0L)
                                            if (wait <= 0L) {
                                                ref.set(System.currentTimeMillis() + 1500L) // reserve
                                                duckEpIndex.set(idx + 1)
                                                return ep
                                            }
                                            delay(minOf(wait, 1000L))
                                        }
                                        return eps.first()
                                    }

                                    fun markDuckEndpointCooldown(ep: String, ms: Long = duckCooldownMs) {
                                        val ref = duckNextAllowed.getOrPut(ep) { java.util.concurrent.atomic.AtomicLong(0L) }
                                        ref.set(System.currentTimeMillis() + ms)
                                    }

                                    fun nextAvailableKey(modelName: String): Int? {
                                        val ex = exhaustedKeysByModel.getOrPut(modelName) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
                                        val n = keys.size
                                        val start = Math.floorMod(stickyKeyIndex.get(), n)
                                        for (i in 0 until n) {
                                            val cand = (start + i) % n
                                            if (!ex.contains(cand)) return cand
                                        }
                                        return null
                                    }

                                    suspend fun processIdx(idx: Int, fixedKeyIndex: Int? = null, keyBlockedModels: MutableSet<String>? = null): Boolean {
                                        if (stopFlag.get()) return true
                                        val rowNow = rows.getOrNull(idx) ?: return true
                                        if (rowNow.status == "ok") { return true }
                                        withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "running", code = "...", detail = "بدء", model = "") } }
                                        val content = runCatching { context.contentResolver.openInputStream(rowNow.uri)?.bufferedReader()?.use { it.readText() }.orEmpty() }.getOrDefault("")
                                        if (content.isBlank()) {
                                            withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "error", code = "EMPTY", detail = "ملف فارغ") } }
                                            prefs.edit().putInt(keyProgress, idx + 1).apply()
                                            return true
                                        }
                                        val cues = runCatching { parseSrtVtt(content) }.getOrDefault(emptyList())
                                        val durationSec = if (cues.isNotEmpty()) cues.maxOf { it.endSec } else (rowNow.durationSec)

                                        if (provider == "DUCKAI") {
                                            val baseText = if (cues.isNotEmpty()) {
                                                cues.joinToString("\n") { c -> "[${fmtSec(c.startSec)}-${fmtSec(c.endSec)}] ${c.text}" }
                                            } else content
                                            val promptOverhead = promptText.length + 300
                                            val chunkCharBudget = (16000 - promptOverhead).coerceIn(2000, 14000)
                                            val parts = com.example.data.duck.DuckAiClient.splitByCharBudget(baseText, chunkCharBudget)
                                            val totalChunks = parts.size.coerceAtLeast(1)
                                            withContext(Dispatchers.Main) { updateRow(idx) { it.copy(durationSec = durationSec, chunksTotal = totalChunks, chunksDone = 0, chunksActive = if (parallelFileChunks && totalChunks>1) minOf(duckBatchWanted.coerceIn(1, duckParallelWanted.coerceAtLeast(1)), totalChunks) else 1, status = "running", detail = if (totalChunks>1) "0/$totalChunks جزء (Duck)" else "بدء (Duck)") } }
                                            val answersArr = arrayOfNulls<String>(totalChunks)
                                            val doneChunks = java.util.concurrent.atomic.AtomicInteger(0)
                                            val fileFailed = java.util.concurrent.atomic.AtomicBoolean(false)
                                            val modelName = duckModel.ifBlank { "gpt-6-luna" }
                                            suspend fun processDuckChunk(chunkIndex: Int, chunkText: String): Boolean {
                                                if (stopFlag.get() || fileFailed.get()) return false
                                                val partHeader = if (totalChunks > 1) "\n\n[جزء ${chunkIndex+1}/$totalChunks — أجب فقط عن محتوى هذا الجزء]" else ""
                                                val fullPrompt = promptText + partHeader + "\n\nاسم الملف: ${rowNow.name}\nvideo_id:${rowNow.id}\n\nمحتوى الملف:\n" + chunkText
                                                val err = runCatching {
                                                    val maxAttempts = (duckEps.ifEmpty { listOf(duckBaseUrl) }.size * 2).coerceIn(1, 20)
                                                    var lastErr: Throwable? = null
                                                    var ok = false
                                                    for (attempt in 1..maxAttempts) {
                                                        if (stopFlag.get()) break
                                                        val ep = pickDuckEndpoint()
                                                        withContext(Dispatchers.Main) {
                                                            statusMsg = "شغال ${doneCounter.get()}/${rows.size} · Duck.ai · $modelName · EP ${duckEps.indexOf(ep).let { if (it>=0) it+1 else 1 }}/${duckEps.ifEmpty { listOf(duckBaseUrl) }.size}"
                                                            updateRow(idx) { it.copy(status = "running", code = "...", detail = if (totalChunks>1) "جزء ${chunkIndex+1}/$totalChunks · ${ep.substringAfter("://")}" else "Duck · ${ep.substringAfter("://")}", model = modelName) }
                                                        }
                                                        val attemptErr = runCatching {
                                                            val answer = com.example.data.duck.DuckAiClient.chatCompletion(ep, modelName, fullPrompt)
                                                            if (answer.isBlank()) error("Empty response")
                                                            answersArr[chunkIndex] = answer
                                                        }.exceptionOrNull()
                                                        if (attemptErr == null) {
                                                            duckNextAllowed.getOrPut(ep) { java.util.concurrent.atomic.AtomicLong(0L) }.set(System.currentTimeMillis() + 800L)
                                                            ok = true
                                                            break
                                                        }
                                                        lastErr = attemptErr
                                                        val msg = (attemptErr.message ?: "").lowercase()
                                                        val cool = when {
                                                            "429" in msg || "418" in msg || "rate" in msg -> 30_000L
                                                            "timeout" in msg || "timed out" in msg || "5" == msg.take(1) -> 10_000L
                                                            else -> 2_000L
                                                        }
                                                        markDuckEndpointCooldown(ep, cool)
                                                    }
                                                    if (!ok) throw (lastErr ?: RuntimeException("Duck request failed"))
                                                }.exceptionOrNull()
                                                if (err == null) {
                                                    val dc = doneChunks.incrementAndGet()
                                                    val activeNow = if (parallelFileChunks && totalChunks>1) (totalChunks - dc).coerceAtMost(duckBatchWanted.coerceIn(1, duckParallelWanted.coerceAtLeast(1))).coerceAtLeast(0) else (if (dc < totalChunks) 1 else 0)
                                                    withContext(Dispatchers.Main) { updateRow(idx) { it.copy(chunksDone = dc, chunksActive = activeNow, detail = if (totalChunks>1) "جزء ${chunkIndex+1}/$totalChunks ✓ ($dc/$totalChunks)" else "تم (جارٍ الحفظ...)", code = if (totalChunks>1) "..." else "...", model = modelName, status = "running") } }
                                                    return true
                                                } else {
                                                    val msg = (err.message ?: "error").take(120)
                                                    withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "error", code = "ERR", detail = "جزء ${chunkIndex+1}: $msg", model = modelName) } }
                                                    fileFailed.set(true)
                                                    return false
                                                }
                                            }

                                            val useParallelChunks = parallelFileChunks && totalChunks > 1
                                            if (useParallelChunks) {
                                                val chunkConcurrency = duckBatchWanted.coerceIn(1, duckParallelWanted.coerceAtLeast(1)).coerceAtMost(totalChunks)
                                                val semChunks = java.util.concurrent.Semaphore(chunkConcurrency)
                                                kotlinx.coroutines.coroutineScope {
                                                    val jobs = parts.mapIndexed { chunkIndex, chunkText ->
                                                        async(Dispatchers.IO) {
                                                            semChunks.acquire()
                                                            try {
                                                                if (stopFlag.get() || fileFailed.get()) return@async false
                                                                processDuckChunk(chunkIndex, chunkText)
                                                            } finally {
                                                                semChunks.release()
                                                            }
                                                        }
                                                    }
                                                    jobs.awaitAll()
                                                }
                                            } else {
                                                for ((chunkIndex, chunkText) in parts.withIndex()) {
                                                    if (stopFlag.get() || fileFailed.get()) break
                                                    val ok = processDuckChunk(chunkIndex, chunkText)
                                                    if (!ok) break
                                                    if (totalChunks > 1 && chunkIndex < parts.lastIndex) delay(1200)
                                                }
                                            }
                                            val answers = answersArr.filterNotNull()
                                            val hasAnswers = answers.isNotEmpty() && answers.size == totalChunks && !fileFailed.get()
                                            if (hasAnswers) {
                                                val finalAnswer = if (answers.size == 1) answers.first() else mergeGeminiJsonAnswers(answers)
                                                saveResultJson(context, tree, rowNow.id, finalAnswer)
                                                val d = doneCounter.incrementAndGet()
                                                prefs.edit().putInt(keyProgress, maxOf(prefs.getInt(keyProgress, 0), idx + 1)).apply()
                                                withContext(Dispatchers.Main) {
                                                    updateRow(idx) { it.copy(status = "ok", code = "200", detail = if (totalChunks > 1) "تم ($totalChunks أجزاء)" else "تم", chunksDone = totalChunks, chunksTotal = totalChunks, chunksActive = 0) }
                                                    statusMsg = "تم $d/${rows.size}"
                                                }
                                            } else if (!stopFlag.get()) {
                                                withContext(Dispatchers.Main) { updateRow(idx) { r -> if (r.status == "ok") r else r.copy(status = "error", code = "ERR", detail = r.detail.ifBlank { "فشل" }) } }
                                                prefs.edit().putInt(keyProgress, maxOf(prefs.getInt(keyProgress, 0), idx + 1)).apply()
                                            } else {
                                                prefs.edit().putInt(keyProgress, maxOf(prefs.getInt(keyProgress, 0), idx + 1)).apply()
                                            }
                                            return@processIdx true
                                        }

                                        val doSplit = splitLong && durationSec >= 3600 && cues.isNotEmpty()
                                        val chunkParts: List<Pair<String, Pair<Int,Int>>> = if (doSplit) runCatching { splitByDuration(cues, 1800) }.getOrDefault(emptyList()) else emptyList()
                                        val effectiveParts: List<Pair<String, Pair<Int,Int>>> = if (doSplit && chunkParts.isNotEmpty()) chunkParts else listOf(content.take(30000) to (0 to durationSec))
                                        val totalChunks = effectiveParts.size
                                        withContext(Dispatchers.Main) { updateRow(idx) { it.copy(durationSec = durationSec, chunksTotal = totalChunks, chunksDone = 0, status = "running", detail = if (totalChunks>1) "0/$totalChunks جزء" else "بدء") } }

                                        val answers = mutableListOf<String>()
                                        var fileFailed = false
                                        for ((chunkIndex, part) in effectiveParts.withIndex()) {
                                            if (stopFlag.get() || fileFailed) break
                                            val (chunkText, range) = part
                                            val partHeader = if (totalChunks > 1) "\n\n[جزء ${chunkIndex+1}/$totalChunks من ${fmtSec(range.first)} إلى ${fmtSec(range.second)} — أجب فقط عن محتوى هذا الجزء]" else ""
                                            val fullPrompt = promptText + partHeader + "\n\nاسم الملف: ${rowNow.name}\nvideo_id:${rowNow.id}\n\nمحتوى الملف:\n" + chunkText
                                            var sent = false
                                            for (modelName in models) {
                                                if (sent || stopFlag.get() || fileFailed) break
                                                if (fixedKeyIndex == null && blockedModels.contains(modelName)) continue
                                                if (fixedKeyIndex != null && keyBlockedModels?.contains(modelName) == true) continue
                                                var attempts = 0
                                                val maxAttempts = keys.size * 3
                                                while (!sent && !stopFlag.get() && attempts < maxAttempts) {
                                                    val pos = if (fixedKeyIndex != null) {
                                                        fixedKeyIndex
                                                    } else {
                                                        val avail = nextAvailableKey(modelName)
                                                        if (avail == null) {
                                                            blockedModels.add(modelName)
                                                            val hasOther = models.any { !blockedModels.contains(it) }
                                                            if (!hasOther) {
                                                                stopFlag.set(true)
                                                                withContext(Dispatchers.Main) { statusMsg = "توقف: كل المفاتيح 429 لكل النماذج" }
                                                                return false
                                                            }
                                                            break
                                                        }
                                                        stickyKeyIndex.set(avail)
                                                        avail
                                                    }
                                                    val key = keys[Math.floorMod(pos, keys.size)]
                                                    val keyNum = Math.floorMod(pos, keys.size) + 1
                                                    attempts++
                                                    if (minInterval > 0) {
                                                        if (fixedKeyIndex != null) {
                                                            val gate = nextAllowedByKey.getOrPut(fixedKeyIndex) { java.util.concurrent.atomic.AtomicLong(0L) }
                                                            while (true) {
                                                                val now = System.currentTimeMillis()
                                                                val prev = gate.get()
                                                                val allowed = maxOf(now, prev)
                                                                val waitMs = (allowed - now).coerceAtLeast(0)
                                                                if (gate.compareAndSet(prev, allowed + minInterval)) {
                                                                    if (waitMs > 0) delay(waitMs)
                                                                    break
                                                                }
                                                            }
                                                        } else {
                                                            rateMutex.lock()
                                                            try {
                                                                val now = System.currentTimeMillis()
                                                                val waitMs = (nextAllowedAt - now).coerceAtLeast(0)
                                                                nextAllowedAt = maxOf(now, nextAllowedAt) + minInterval
                                                                if (waitMs > 0) delay(waitMs)
                                                            } finally { rateMutex.unlock() }
                                                        }
                                                    }
                                                    withContext(Dispatchers.Main) {
                                                        statusMsg = "شغال ${doneCounter.get()}/${rows.size} · مفتاح $keyNum/${keys.size} · $modelName"
                                                        val detailTxt = if (totalChunks>1) "جزء ${chunkIndex+1}/$totalChunks · مفتاح $keyNum/${keys.size}" else "مفتاح $keyNum/${keys.size}"
                                                        updateRow(idx) { it.copy(status = "running", code = "...", detail = detailTxt, model = modelName) }
                                                    }
                                                    val full = StringBuilder()
                                                    val err = runCatching {
                                                        container.geminiChatService.streamChatResponse(apiKey = key, modelName = modelName, promptSystemInstruction = "", history = emptyList(), currentUserMessage = fullPrompt)
                                                            .collect { chunk -> full.append(chunk) }
                                                    }.exceptionOrNull()
                                                    if (err == null && full.isNotBlank()) {
                                                        answers.add(full.toString())
                                                        withContext(Dispatchers.Main) { updateRow(idx) { it.copy(chunksDone = chunkIndex + 1, detail = if (totalChunks>1) "جزء ${chunkIndex+1}/$totalChunks ✓" else "مفتاح $keyNum", code = "200", model = modelName) } }
                                                        sent = true
                                                        break
                                                    } else {
                                                        val info = classifyError(err ?: RuntimeException("empty response"))
                                                        when (info.kind) {
                                                            "rate" -> {
                                                                withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "rate", code = info.code, detail = "429 مفتاح $keyNum -> تبديل", model = modelName) } }
                                                                if (fixedKeyIndex != null) {
                                                                    keyBlockedModels?.add(modelName)
                                                                    val hasOther = models.any { keyBlockedModels?.contains(it) != true }
                                                                    if (!hasOther) {
                                                                        withContext(Dispatchers.Main) { statusMsg = "مفتاح $keyNum توقف (429) - باقي المفاتيح تعمل" }
                                                                        return false
                                                                    }
                                                                    break
                                                                }
                                                                exhaustedKeysByModel.getOrPut(modelName) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(pos)
                                                                val next = nextAvailableKey(modelName)
                                                                if (next == null) {
                                                                    blockedModels.add(modelName)
                                                                    val hasOther = models.any { !blockedModels.contains(it) }
                                                                    if (!hasOther) {
                                                                        stopFlag.set(true)
                                                                        withContext(Dispatchers.Main) { statusMsg = "توقف: كل المفاتيح 429 لكل النماذج" }
                                                                        return false
                                                                    }
                                                                    break
                                                                }
                                                                stickyKeyIndex.set(next)
                                                                continue
                                                            }
                                                            "badkey" -> {
                                                                withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "error", code = info.code, detail = "مفتاح غير صالح $keyNum", model = modelName) } }
                                                                if (fixedKeyIndex != null) { return false }
                                                                exhaustedKeysByModel.getOrPut(modelName) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(pos)
                                                                val next = nextAvailableKey(modelName)
                                                                if (next == null) { blockedModels.add(modelName); break }
                                                                stickyKeyIndex.set(next)
                                                                continue
                                                            }
                                                            "notfound" -> {
                                                                if (fixedKeyIndex != null) keyBlockedModels?.add(modelName) else blockedModels.add(modelName)
                                                                withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "error", code = info.code, detail = "موديل غير متاح", model = modelName) } }
                                                                break
                                                            }
                                                            "server" -> {
                                                                withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "rate", code = info.code, detail = "خطأ خادم $keyNum - إعادة", model = modelName) } }
                                                                continue
                                                            }
                                                            else -> {
                                                                withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "error", code = info.code, detail = info.short.take(40), model = modelName) } }
                                                                break
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                            if (!sent) { fileFailed = true; break }
                                        }
                                        if (!fileFailed && answers.size == effectiveParts.size && answers.isNotEmpty()) {
                                            val finalAnswer = if (answers.size == 1) answers.first() else mergeGeminiJsonAnswers(answers)
                                            saveResultJson(context, tree, rowNow.id, finalAnswer)
                                            val d = doneCounter.incrementAndGet()
                                            prefs.edit().putInt(keyProgress, maxOf(prefs.getInt(keyProgress, 0), idx + 1)).apply()
                                            withContext(Dispatchers.Main) {
                                                updateRow(idx) { it.copy(status = "ok", code = "200", detail = if (totalChunks>1) "تم ($totalChunks أجزاء)" else "تم", model = it.model, chunksDone = totalChunks, chunksTotal = totalChunks) }
                                                statusMsg = "تم $d/${rows.size}"
                                            }
                                        } else if (!stopFlag.get()) {
                                            withContext(Dispatchers.Main) { updateRow(idx) { r -> if (r.status == "ok" || r.status == "rate") r else r.copy(status = "error", detail = r.detail.ifBlank { "فشل" }) } }
                                            prefs.edit().putInt(keyProgress, maxOf(prefs.getInt(keyProgress, 0), idx + 1)).apply()
                                        } else {
                                            prefs.edit().putInt(keyProgress, maxOf(prefs.getInt(keyProgress, 0), idx + 1)).apply()
                                        }
                                        return true
                                    }

                                    val indices = rows.indices.drop(startIndex).toList()
                                    if (provider == "DUCKAI" && duckChunkMode == "global_chunks") {
                                        // وضع عام: طابور أجزاء عالمي عبر كل الملفات، يبدأ بأول ملف فورًا
                                        data class GTask(val fileIdx: Int, val row: FileRow, val chunkIndex: Int, val totalChunks: Int, val chunkText: String)
                                        data class GFileState(val answers: Array<String?>, val done: java.util.concurrent.atomic.AtomicInteger, val failed: java.util.concurrent.atomic.AtomicBoolean, val total: Int, val durationSec: Int, val inFlight: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger(0))
                                        val states = java.util.concurrent.ConcurrentHashMap<Int, GFileState>()
                                        val maxConcurrent = duckBatchWanted.coerceIn(1, duckParallelWanted.coerceAtLeast(1)).coerceAtMost(50)
                                        val sem = java.util.concurrent.Semaphore(maxConcurrent)
                                        val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
                                        var preparedFiles = 0
                                        withContext(Dispatchers.Main) { statusMsg = "بدء وضع الأجزاء: تجهيز أول ملف..." }

                                        suspend fun enqueueTask(task: GTask) {
                                            while (!stopFlag.get()) { if (sem.tryAcquire()) break; delay(200) }
                                            if (stopFlag.get()) { sem.release(); return }
                                            val job = async(Dispatchers.IO) {
                                                try {
                                                    val st = states[task.fileIdx] ?: return@async
                                                    if (stopFlag.get() || st.failed.get()) return@async
                                                    val inf = st.inFlight.incrementAndGet()
                                                    withContext(Dispatchers.Main) {
                                                        updateRow(task.fileIdx) {
                                                            if (it.status == "ok" || it.status == "error") it else {
                                                                val active = (inf + (if (it.chunksActive > inf) 0 else 0)).coerceAtLeast(1)
                                                                it.copy(status = "running", chunksActive = active, detail = "يعالج ${inf} جزء/أجزاء · تم ${st.done.get()}/${task.totalChunks}", code = "...", model = duckModel.ifBlank { "gpt-6-luna" })
                                                            }
                                                        }
                                                    }
                                                    val partHeader = if (task.totalChunks > 1) "\n\n[جزء ${task.chunkIndex+1}/${task.totalChunks} — أجب فقط عن محتوى هذا الجزء]" else ""
                                                    val fullPrompt = promptText + partHeader + "\n\nاسم الملف: ${task.row.name}\nvideo_id:${task.row.id}\n\nمحتوى الملف:\n" + task.chunkText
                                                    var ok = false
                                                    var lastErr: Throwable? = null
                                                    val maxAttempts = (duckEps.ifEmpty { listOf(duckBaseUrl) }.size * 2).coerceIn(1, 20)
                                                    for (attempt in 1..maxAttempts) {
                                                        if (stopFlag.get() || st.failed.get()) break
                                                        val ep = pickDuckEndpoint()
                                                        withContext(Dispatchers.Main) {
                                                            statusMsg = "Duck أجزاء · ${doneCounter.get()}/${rows.size} ملف · يعالج ${st.inFlight.get()} · ${task.row.name.take(24)}"
                                                            updateRow(task.fileIdx) { if (it.status=="ok"||it.status=="error") it else it.copy(status = "running", code = "...", detail = "يعالج ${st.inFlight.get()} جزء/أجزاء · تم ${st.done.get()}/${task.totalChunks}", model = duckModel.ifBlank { "gpt-6-luna" }) }
                                                        }
                                                        val attemptErr = runCatching {
                                                            val answer = com.example.data.duck.DuckAiClient.chatCompletion(ep, duckModel.ifBlank { "gpt-6-luna" }, fullPrompt)
                                                            if (answer.isBlank()) error("Empty response")
                                                            st.answers[task.chunkIndex] = answer
                                                        }.exceptionOrNull()
                                                        if (attemptErr == null) {
                                                            duckNextAllowed.getOrPut(ep) { java.util.concurrent.atomic.AtomicLong(0L) }.set(System.currentTimeMillis() + 800L)
                                                            ok = true
                                                            break
                                                        }
                                                        lastErr = attemptErr
                                                        val msg = (attemptErr.message ?: "").lowercase()
                                                        val cool = when {
                                                            "429" in msg || "418" in msg || "rate" in msg -> 30_000L
                                                            "timeout" in msg || "timed out" in msg || "5" == msg.take(1) -> 10_000L
                                                            else -> 2_000L
                                                        }
                                                        markDuckEndpointCooldown(ep, cool)
                                                    }
                                                    if (!ok) {
                                                        st.failed.set(true)
                                                        val infNow = st.inFlight.decrementAndGet().coerceAtLeast(0)
                                                        val msg = (lastErr?.message ?: "error").take(120)
                                                        withContext(Dispatchers.Main) { updateRow(task.fileIdx) { it.copy(status = "error", code = "ERR", detail = "جزء ${task.chunkIndex+1}: $msg", chunksActive = infNow) } }
                                                        return@async
                                                    }
                                                    val dc = st.done.incrementAndGet()
                                                    val infNow = st.inFlight.decrementAndGet().coerceAtLeast(0)
                                                    withContext(Dispatchers.Main) { updateRow(task.fileIdx) { if (it.status=="error") it else it.copy(chunksDone = dc, chunksActive = if (dc >= st.total) 0 else infNow, status = "running", detail = "تم $dc/${st.total}" + if (infNow>0) " · جارٍ $infNow" else "") } }
                                                    if (dc == st.total && !st.failed.get()) {
                                                        val answers = st.answers.filterNotNull()
                                                        if (answers.size == st.total) {
                                                            val finalAnswer = if (answers.size == 1) answers.first() else mergeGeminiJsonAnswers(answers)
                                                            saveResultJson(context, tree, task.row.id, finalAnswer)
                                                            val d = doneCounter.incrementAndGet()
                                                            prefs.edit().putInt(keyProgress, maxOf(prefs.getInt(keyProgress, 0), task.fileIdx + 1)).apply()
                                                            withContext(Dispatchers.Main) {
                                                                updateRow(task.fileIdx) { it.copy(status = "ok", code = "200", detail = if (st.total > 1) "تم (${st.total} أجزاء)" else "تم", chunksDone = st.total, chunksTotal = st.total, chunksActive = 0) }
                                                                statusMsg = "تم $d/${rows.size}"
                                                            }
                                                        }
                                                    }
                                                } finally {
                                                    sem.release()
                                                }
                                            }
                                            jobs.add(job)
                                        }

                                        for (idx in indices) {
                                            if (stopFlag.get()) break
                                            val rowNow = rows.getOrNull(idx) ?: continue
                                            if (rowNow.status == "ok") continue
                                            preparedFiles++
                                            withContext(Dispatchers.Main) { statusMsg = "تحضير ملف $preparedFiles/${indices.size}: ${rowNow.name.take(40)}" }
                                            val content = runCatching { context.contentResolver.openInputStream(rowNow.uri)?.bufferedReader()?.use { it.readText() }.orEmpty() }.getOrDefault("")
                                            if (content.isBlank()) {
                                                withContext(Dispatchers.Main) { updateRow(idx) { it.copy(status = "error", code = "EMPTY", detail = "ملف فارغ") } }
                                                continue
                                            }
                                            val cues = runCatching { parseSrtVtt(content) }.getOrDefault(emptyList())
                                            val durationSec = if (cues.isNotEmpty()) cues.maxOf { it.endSec } else (rowNow.durationSec)
                                            val baseText = if (cues.isNotEmpty()) cues.joinToString("\n") { c -> "[${fmtSec(c.startSec)}-${fmtSec(c.endSec)}] ${c.text}" } else content
                                            val promptOverhead = promptText.length + 300
                                            val chunkCharBudget = (16000 - promptOverhead).coerceIn(2000, 14000)
                                            val parts = com.example.data.duck.DuckAiClient.splitByCharBudget(baseText, chunkCharBudget)
                                            val totalChunks = parts.size.coerceAtLeast(1)
                                            states[idx] = GFileState(arrayOfNulls(totalChunks), java.util.concurrent.atomic.AtomicInteger(0), java.util.concurrent.atomic.AtomicBoolean(false), totalChunks, durationSec)
                                            withContext(Dispatchers.Main) { updateRow(idx) { it.copy(durationSec = durationSec, chunksTotal = totalChunks, chunksDone = 0, chunksActive = 0, status = "pending", detail = "جاهز ($totalChunks جزء) — بدء...") } }
                                            // أطلق أجزاء هذا الملف فورًا (والباقي يتكمل حسب توفر البروكسيات)
                                            for ((ci, ct) in parts.withIndex()) {
                                                if (stopFlag.get()) break
                                                enqueueTask(GTask(idx, rowNow, ci, totalChunks, ct))
                                            }
                                        }
                                        if (jobs.isEmpty()) {
                                            withContext(Dispatchers.Main) { statusMsg = "لا توجد ملفات/أجزاء للمعالجة" }
                                        }
                                        jobs.awaitAll()
                                    } else if (parallelMode) {
                                        // توازي متزامن: كل مفتاح يأخذ ملفًا واحدًا في نفس الدفعة، ولا ننتقل للدفعة التالية حتى تنتهي الدفعة الحالية
                                        val initialKeyCount = keys.size.coerceAtLeast(1)
                                        var activeKeyIdxs = (0 until initialKeyCount).toList()
                                        var cursor = 0
                                        while (cursor < indices.size && !stopFlag.get()) {
                                            val wave = mutableListOf<Int>()
                                            var scan = cursor
                                            while (wave.size < activeKeyIdxs.size && scan < indices.size) {
                                                val idx = indices[scan]
                                                val st = rows.getOrNull(idx)?.status
                                                if (st != "ok") wave.add(idx)
                                                scan++
                                            }
                                            cursor = scan
                                            if (wave.isEmpty()) continue
                                            val jobs = wave.mapIndexed { slot, idx ->
                                                val kIdx = activeKeyIdxs[slot % activeKeyIdxs.size]
                                                async(Dispatchers.IO) {
                                                    val keyBlocked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                                                    processIdx(idx, fixedKeyIndex = kIdx, keyBlockedModels = keyBlocked)
                                                    val row = rows.getOrNull(idx)
                                                    Triple(kIdx, row?.status == "ok", row?.status == "rate" || row?.code == "429")
                                                }
                                            }
                                            val results = jobs.awaitAll()
                                            val allRate = results.isNotEmpty() && results.all { !it.second && it.third }
                                            if (allRate) {
                                                stopFlag.set(true)
                                                withContext(Dispatchers.Main) { statusMsg = "توقف: كل المفاتيح أعطت 429 في نفس الدفعة" }
                                                break
                                            }
                                            val okKeys = results.filter { it.second }.map { it.first }.distinct()
                                            if (okKeys.isNotEmpty() && okKeys.size < activeKeyIdxs.size) {
                                                activeKeyIdxs = okKeys
                                                withContext(Dispatchers.Main) { statusMsg = "متابعة بالمفاتيح الناجحة فقط (${activeKeyIdxs.size})" }
                                            }
                                        }
                                    } else if (smartRolling || (provider == "DUCKAI" && duckChunkMode == "file_chunks")) {
                                        // وضع ذكي متدرج/دفعة: للـ Duck يبدأ دفعة حسب عدد الـ endpoints المحدد ثم يكمّل عند توفر فتحة
                                        val staggerMs = ((staggerSecText.toIntOrNull() ?: 3).coerceIn(0, 60)) * 1000L
                                        val maxConcurrent = if (provider == "DUCKAI") duckBatchWanted.coerceIn(1, duckParallelWanted.coerceAtLeast(1)).coerceAtMost(50) else 2
                                        val sem = java.util.concurrent.Semaphore(maxConcurrent)
                                        val jobs = mutableListOf<kotlinx.coroutines.Deferred<Boolean>>()
                                        var launched = 0
                                        for (idx in indices) {
                                            if (stopFlag.get()) break
                                            // انتظر فتحة متاحة (إذا اكتمل ملف سابق ستتوفر)
                                            while (!stopFlag.get()) {
                                                val acquired = sem.tryAcquire()
                                                if (acquired) break
                                                delay(300)
                                            }
                                            if (stopFlag.get()) { break }
                                            val job = async(Dispatchers.IO) {
                                                try {
                                                    processIdx(idx)
                                                } finally {
                                                    sem.release()
                                                }
                                            }
                                            jobs.add(job)
                                            launched++
                                            val isInitialDuckBatch = (provider == "DUCKAI" && launched < maxConcurrent)
                                            val waitMs = if (isInitialDuckBatch) 0L else staggerMs
                                            if (idx != indices.last() && waitMs > 0L) {
                                                var waited = 0L
                                                while (waited < waitMs && !stopFlag.get()) {
                                                    delay(minOf(300L, waitMs - waited))
                                                    waited += 300L
                                                }
                                            } else if (idx != indices.last() && isInitialDuckBatch) {
                                                delay(150) // فاصل بسيط جدًا لتجنب سباق اللحظة نفسها
                                            }
                                        }
                                        jobs.awaitAll()
                                    } else {
                                        // وضع آمن: مفتاح واحد ثابت حتى 429 ثم تبديل للمفتاح التالي
                                        for (idx in indices) {
                                            if (stopFlag.get()) break
                                            val cont = processIdx(idx)
                                            if (!cont) break
                                        }
                                    }
                                    withContext(Dispatchers.Main) {
                                        running = false
                                        val doneNow = rows.count { it.status == "ok" }
                                        statusMsg = if (stopFlag.get()) "تم الإيقاف ($doneNow/${rows.size} ناجح)" else "اكتمل ($doneNow/${rows.size} ناجح)"
                                    }
                                    } catch (e: Throwable) {
                                        withContext(Dispatchers.Main) {
                                            running = false
                                            statusMsg = "خطأ: ${(e.message ?: e.toString()).take(160)}"
                                        }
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

            if (splitByKey) {
                val keyCount = if (selectedKeyIdxs.isEmpty()) allKeys.size else selectedKeyIdxs.size
                item {
                    ScrollableTabRow(selectedTabIndex = selectedKeyTab.coerceAtMost(keyCount), edgePadding = 0.dp) {
                        Tab(selected = selectedKeyTab == 0, onClick = { selectedKeyTab = 0 }, text = { Text("الكل") })
                        for (i in 1..keyCount.coerceAtLeast(0)) {
                            Tab(selected = selectedKeyTab == i, onClick = { selectedKeyTab = i }, text = { Text("مفتاح $i") })
                        }
                    }
                }
            }

            val displayedRows = if (!splitByKey || selectedKeyTab == 0) {
                rows.mapIndexed { i, r -> i to r }
            } else {
                val keyCount = (if (selectedKeyIdxs.isEmpty()) allKeys.size else selectedKeyIdxs.size).coerceAtLeast(1)
                val tabKey = (selectedKeyTab - 1).coerceIn(0, keyCount - 1)
                rows.mapIndexedNotNull { i, r -> if (i % keyCount == tabKey) i to r else null }
            }

            itemsIndexed(displayedRows, key = { _, pair -> pair.second.name }) { _, pair ->
                val index = pair.first
                val row = pair.second
                val successBg = Color(0xFF22C55E).copy(alpha = 0.16f)
                val successFg = Color(0xFF86EFAC)
                val failBg = Color(0xFFEF4444).copy(alpha = 0.16f)
                val failFg = Color(0xFFFCA5A5)
                val (bg, fg, label) = when (row.status) {
                    "ok" -> Triple(successBg, successFg, "ناجح")
                    "running" -> Triple(cs.secondaryContainer, cs.onSecondaryContainer, "جارٍ")
                    "rate" -> Triple(Color(0xFFF59E0B).copy(alpha = 0.16f), Color(0xFFFCD34D), "حد/429")
                    "error", "badkey", "notfound" -> Triple(failBg, failFg, "خطأ")
                    else -> Triple(cs.surfaceContainerHigh, cs.onSurfaceVariant, "انتظار")
                }
                Card(colors = CardDefaults.cardColors(containerColor = bg), shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(28.dp).clip(CircleShape).background(fg.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                                Text("${index + 1}", style = MaterialTheme.typography.labelSmall, color = fg, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(row.id, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, color = fg)
                                val durLabel = if (row.durationSec > 0) fmtSec(row.durationSec) else ""
                                val sub = listOfNotNull(label, row.code.takeIf { it.isNotBlank() }, row.model.takeIf { it.isNotBlank() }, row.detail.takeIf { it.isNotBlank() }, durLabel.takeIf { it.isNotBlank() }).joinToString(" · ")
                                Text(sub, style = MaterialTheme.typography.labelSmall, color = fg.copy(alpha = 0.85f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            StatusDot(row.status, cs)
                        }
                        if (row.chunksTotal > 1) {
                            Spacer(Modifier.height(8.dp))
                            Row(Modifier.fillMaxWidth().height(8.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                val activeCount = if (row.status == "running") maxOf(1, row.chunksActive) else 0
                                for (i in 0 until row.chunksTotal) {
                                    val segColor = when {
                                        row.status == "ok" || i < row.chunksDone -> Color(0xFF22C55E)
                                        row.status == "error" && i == row.chunksDone -> Color(0xFFEF4444)
                                        row.status == "running" && i < row.chunksDone + activeCount -> Color(0xFFF59E0B)
                                        else -> cs.outline.copy(alpha = 0.25f)
                                    }
                                    Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(4.dp)).background(segColor))
                                }
                            }
                        } else if (row.status == "running" || row.status == "ok") {
                            Spacer(Modifier.height(6.dp))
                            val frac = if (row.status == "ok") 1f else 0.15f
                            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp)).background(cs.outline.copy(alpha = 0.18f))) {
                                Box(Modifier.fillMaxWidth(frac).fillMaxHeight().clip(RoundedCornerShape(4.dp)).background(if (row.status=="ok") Color(0xFF22C55E) else Color(0xFFF59E0B)))
                            }
                        }
                    }
                }
            }
        }

        Column(
            modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SmallFloatingActionButton(onClick = { scope.launch { listState.animateScrollToItem(0) } }, containerColor = cs.secondaryContainer) { Text("↑") }
            SmallFloatingActionButton(onClick = {
                scope.launch {
                    val idx = rows.indexOfFirst { it.status == "running" }
                    if (idx >= 0) listState.animateScrollToItem((idx + 2).coerceAtMost((listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)))
                }
            }, containerColor = cs.primaryContainer) { Text("●") }
            SmallFloatingActionButton(onClick = { scope.launch { val last = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0); listState.animateScrollToItem(last) } }, containerColor = cs.secondaryContainer) { Text("↓") }
        }
        }
    }
}

@Composable
private fun StatusDot(status: String, cs: ColorScheme) {
    val color = when (status) {
        "ok" -> Color(0xFF22C55E)
        "running" -> cs.secondary
        "rate" -> Color(0xFFF59E0B)
        "error", "badkey", "notfound" -> Color(0xFFEF4444)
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

private data class CueLine(val startSec: Int, val endSec: Int, val text: String)

private fun parseSrtVtt(content: String): List<CueLine> {
    val lines = content.replace("\r","").lines()
    val cues = mutableListOf<CueLine>()
    val timeRe = Regex("""(\d{2}):(\d{2}):(\d{2})[,.](\d{3})\s*-->\s*(\d{2}):(\d{2}):(\d{2})[,.](\d{3})""")
    var i = 0
    fun toSec(h:String,m:String,s:String)=h.toInt()*3600+m.toInt()*60+s.toInt()
    while (i < lines.size) {
        val l = lines[i]
        val m = timeRe.find(l)
        if (m != null) {
            val g = m.groupValues
            val st = toSec(g[1],g[2],g[3])
            val en = toSec(g[5],g[6],g[7])
            i++
            val buf = StringBuilder()
            while (i < lines.size) {
                val t = lines[i].trimEnd()
                if (t.isBlank()) { i++; break }
                if (timeRe.containsMatchIn(t)) break
                var clean = t.replace(Regex("""<\d{2}:\d{2}:\d{2}[.]\d{3}>"""),"")
                clean = clean.replace("<c>","").replace("</c>","").trim()
                if (clean.isNotBlank() && !clean.all { it.isDigit() }) {
                    if (buf.isNotEmpty()) buf.append(' ')
                    buf.append(clean)
                }
                i++
            }
            val tx = buf.toString().trim()
            if (tx.isNotBlank()) cues.add(CueLine(st,en,tx))
        } else i++
    }
    return cues
}

private fun fmtSec(sec: Int): String {
    val h = sec/3600; val m=(sec%3600)/60; val s=sec%60
    return "%02d:%02d:%02d".format(h,m,s)
}

private fun splitByDuration(cues: List<CueLine>, chunkSec: Int): List<Pair<String, Pair<Int,Int>>> {
    if (cues.isEmpty()) return emptyList()
    val out = mutableListOf<Pair<String, Pair<Int,Int>>>()
    var cur = StringBuilder()
    var chunkStart = cues.first().startSec
    var lastEnd = cues.first().endSec
    for (c in cues) {
        val limit = chunkStart + chunkSec
        if (c.startSec >= limit && cur.isNotEmpty()) {
            out.add(cur.toString() to (chunkStart to lastEnd))
            cur = StringBuilder()
            chunkStart = c.startSec
        }
        cur.append('[').append(fmtSec(c.startSec)).append('-').append(fmtSec(c.endSec)).append("] ").append(c.text).append('\n')
        lastEnd = maxOf(lastEnd, c.endSec)
    }
    if (cur.isNotEmpty()) out.add(cur.toString() to (chunkStart to lastEnd))
    return out
}

private fun extractJsonObjectSafe(text: String): org.json.JSONObject? {
    var t = text.trim()
    t = t.removePrefix("```json").removePrefix("```").trim()
    if (t.endsWith("```")) t = t.removeSuffix("```").trim()
    try { return org.json.JSONObject(t) } catch (_: Exception) {}
    val start = t.indexOf('{')
    val end = t.lastIndexOf('}')
    if (start >= 0 && end > start) {
        try { return org.json.JSONObject(t.substring(start, end + 1)) } catch (_: Exception) {}
    }
    return null
}

private fun mergeGeminiJsonAnswers(parts: List<String>): String {
    val objs = parts.mapNotNull { extractJsonObjectSafe(it) }
    if (objs.isEmpty()) return parts.firstOrNull().orEmpty()
    if (objs.size == 1) return objs.first().toString()

    // If results are SEO schema (timed_seo_items) merge them, else merge items.
    val hasTimed = objs.any { it.has("timed_seo_items") }
    if (hasTimed) {
        val base = org.json.JSONObject(objs.first().toString())
        val mergedTimed = org.json.JSONArray()
        val seen = HashSet<String>()
        for (o in objs) {
            val arr = o.optJSONArray("timed_seo_items") ?: continue
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val key = listOf(it.optString("start_time"), it.optString("end_time"), it.optString("text"), it.optString("item_type")).joinToString("|")
                if (seen.add(key)) mergedTimed.put(it)
            }
        }
        base.put("timed_seo_items", mergedTimed)
        val notes = objs.mapNotNull { it.optString("coverage_notes").takeIf { n -> n.isNotBlank() && n != "null" } }
        if (notes.isNotEmpty()) base.put("coverage_notes", ("Merged ${objs.size} chunks. " + notes.joinToString(" | ")).take(1200))
        return base.toString()
    }

    val items = mutableListOf<Any?>()
    for (obj in objs) {
        val arr = obj.optJSONArray("items")
        if (arr != null) {
            for (i in 0 until arr.length()) items.add(arr.get(i))
        }
    }
    val outArr = org.json.JSONArray()
    for (it in items) outArr.put(it)
    val root = org.json.JSONObject(objs.first().toString())
    root.put("items", outArr)
    return root.toString()
}

fun loadExistingResultIds(context: android.content.Context, treeUri: Uri): Set<String> {
    return runCatching {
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
        if (resultsFolderId == null) return@runCatching emptySet<String>()
        val targetFolderUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, resultsFolderId)
        val targetChildren = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getDocumentId(targetFolderUri))
        val out = mutableSetOf<String>()
        context.contentResolver.query(targetChildren, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            val nIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (c.moveToNext()) {
                val n = if (nIdx >= 0) c.getString(nIdx) else null
                if (n != null && n.endsWith(".json", true)) out.add(n.removeSuffix(".json").removeSuffix(".JSON"))
            }
        }
        out
    }.getOrDefault(emptySet())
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
