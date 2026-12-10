package com.example.data.duck

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object DuckAiClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun fetchModels(baseUrl: String): List<String> = withContext(Dispatchers.IO) {
        val url = baseUrl.trimEnd('/') + "/models"
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}: ${body.take(300)}")
            val obj = JSONObject(body)
            val arr = obj.optJSONArray("data") ?: JSONArray()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optJSONObject(i)?.optString("id")?.trim().orEmpty()
                if (id.isNotEmpty()) out.add(id)
            }
            out
        }
    }

    suspend fun chatCompletion(baseUrl: String, model: String, prompt: String): String = withContext(Dispatchers.IO) {
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        val payload = JSONObject().apply {
            put("model", model)
            if (model.startsWith("tinfoil/")) put("reasoning_effort", "low")
            put("temperature", 0.2)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                })
            })
        }
        val req = Request.Builder().url(url).post(payload.toString().toRequestBody(jsonMedia)).build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}: ${body.take(500)}")
            val obj = JSONObject(body)
            val choices = obj.optJSONArray("choices") ?: error("No choices")
            choices.optJSONObject(0)?.optJSONObject("message")?.optString("content")?.trim().orEmpty()
                .ifEmpty { error("Empty response") }
        }
    }

    fun estimateTokens(chars: Int): Int = ((chars + 3) / 4).coerceAtLeast(1)

    /** Smart split by char budget. Prefers SRT/VTT cue-block boundaries (blank lines), then lines. */
    fun splitByCharBudget(text: String, maxChars: Int): List<String> {
        val normalized = text.replace("\r\n", "\n").replace("\r", "\n").trim()
        if (normalized.isBlank()) return emptyList()
        if (normalized.length <= maxChars) return listOf(normalized)
        val blocks = normalized.split(Regex("\n\n+")).map { it.trim() }.filter { it.isNotEmpty() }
        val chunks = mutableListOf<String>()
        var cur = StringBuilder()
        fun flush() { val s = cur.toString().trim(); if (s.isNotEmpty()) chunks.add(s); cur = StringBuilder() }
        for (block in blocks) {
            val piece = if (cur.isEmpty()) block else "\n\n$block"
            if (cur.isNotEmpty() && cur.length + piece.length > maxChars) flush()
            if (cur.isEmpty() && block.length > maxChars) {
                var lineBuf = StringBuilder()
                for (line in block.split('\n')) {
                    val l = if (lineBuf.isEmpty()) line else "\n$line"
                    if (lineBuf.isNotEmpty() && lineBuf.length + l.length > maxChars) {
                        chunks.add(lineBuf.toString().trim()); lineBuf = StringBuilder()
                    }
                    if (lineBuf.isEmpty() && line.length > maxChars) {
                        var idx = 0
                        while (idx < line.length) {
                            val end = minOf(line.length, idx + maxChars)
                            chunks.add(line.substring(idx, end)); idx = end
                        }
                    } else {
                        if (lineBuf.isEmpty()) lineBuf.append(line) else lineBuf.append('\n').append(line)
                    }
                }
                val rest = lineBuf.toString().trim()
                if (rest.isNotEmpty()) cur.append(rest)
            } else {
                if (cur.isEmpty()) cur.append(block) else cur.append("\n\n").append(block)
            }
        }
        flush()
        return chunks.ifEmpty { listOf(normalized.take(maxChars)) }
    }
}
