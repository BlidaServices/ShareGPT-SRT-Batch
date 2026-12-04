package com.example.data.remote

import com.example.data.db.CachedModel
import com.example.data.db.CachedModelDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

sealed class ModelFetchResult {
    data class Success(val models: List<String>, val count: Int) : ModelFetchResult()
    data class Error(val message: String, val cachedCount: Int) : ModelFetchResult()
}

object ModelFamily {
    fun familyOf(name: String): String {
        val n = name.lowercase().removePrefix("models/")
        return when {
            "veo" in n -> "Veo"
            "nano" in n || "banana" in n -> "Nano"
            "tts" in n -> "TTS"
            "transcrib" in n || "speech" in n -> "Transcript"
            "flash" in n -> "Flash"
            "pro" in n -> "Pro"
            "embed" in n -> "Embedding"
            "aqa" in n -> "AQA"
            "imagen" in n || "image" in n -> "Image"
            else -> "Other"
        }
    }

    fun families(models: List<String>): List<String> {
        val order = listOf("Flash", "Pro", "Nano", "TTS", "Veo", "Transcript", "Image", "Embedding", "AQA", "Other")
        val present = models.map { familyOf(it) }.toSet()
        return order.filter { it in present }
    }

    fun filter(models: List<String>, family: String?): List<String> {
        if (family.isNullOrBlank() || family == "All") return models
        return models.filter { familyOf(it) == family }
    }
}

class ModelListService(
    private val cachedModelDao: CachedModelDao
) {
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun fetchModelsIfNeeded(force: Boolean = false): ModelFetchResult = withContext(Dispatchers.IO) {
        val cached = cachedModelDao.getCachedModelsList()
        if (cached.isNotEmpty()) {
            return@withContext ModelFetchResult.Success(models = cached.map { it.name }, count = cached.size)
        }
        ModelFetchResult.Error("No models cached. Add a key and refresh.", 0)
    }

    suspend fun fetchFromRemote(apiKey: String): ModelFetchResult = withContext(Dispatchers.IO) {
        val cached = cachedModelDao.getCachedModelsList()
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isBlank()) {
            return@withContext ModelFetchResult.Error("No API key", cached.size)
        }
        try {
            val all = linkedSetOf<String>()
            var pageToken: String? = null
            var guard = 0
            do {
                val url = buildString {
                    append("https://generativelanguage.googleapis.com/v1beta/models?key=")
                    append(trimmedKey)
                    append("&pageSize=1000")
                    if (!pageToken.isNullOrBlank()) {
                        append("&pageToken=")
                        append(java.net.URLEncoder.encode(pageToken, "UTF-8"))
                    }
                }
                val req = Request.Builder().url(url).get().build()
                val resp = okHttpClient.newCall(req).execute()
                val body = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    return@withContext ModelFetchResult.Error("HTTP ${resp.code} while fetching models", cached.size)
                }
                val json = JSONObject(body)
                val arr = json.optJSONArray("models")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        val name = m.optString("name").removePrefix("models/").trim()
                        if (name.isNotBlank()) all.add(name)
                    }
                }
                pageToken = json.optString("nextPageToken").takeIf { it.isNotBlank() }
                guard++
            } while (pageToken != null && guard < 20)

            if (all.isEmpty()) {
                return@withContext ModelFetchResult.Error("No models returned", cached.size)
            }
            val sorted = all.sortedWith(compareBy<String>({ familyRank(it) }, { it.lowercase() }))
            val now = System.currentTimeMillis()
            cachedModelDao.replaceModels(sorted.map { CachedModel(name = it, fetchedAt = now) })
            ModelFetchResult.Success(sorted, sorted.size)
        } catch (e: Exception) {
            ModelFetchResult.Error(e.localizedMessage ?: "Network error", cached.size)
        }
    }

    private fun familyRank(name: String): Int = when (ModelFamily.familyOf(name)) {
        "Flash" -> 0
        "Pro" -> 1
        "Nano" -> 2
        "TTS" -> 3
        "Veo" -> 4
        "Transcript" -> 5
        "Image" -> 6
        "Embedding" -> 7
        "AQA" -> 8
        else -> 9
    }
}
