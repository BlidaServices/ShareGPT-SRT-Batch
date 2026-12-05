package com.example.data.prefs

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.example.BuildConfig

class EncryptedKeyManager(context: Context) {

    private val sharedPreferences = try {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context.applicationContext,
            "secure_promptchat_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (_: Exception) {
        // Fallback to standard private shared preferences if Keystore unavailable/corrupt
        context.applicationContext.getSharedPreferences("secure_promptchat_prefs_fallback", Context.MODE_PRIVATE)
    }

    companion object {
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_API_KEYS = "gemini_api_keys"
        private const val KEY_IS_VERIFIED = "gemini_api_key_verified"
        private const val KEY_GITHUB_TOKEN = "github_token"
        private const val KEY_GITHUB_REPO = "github_repo"
        private const val KEY_GITHUB_PATH = "github_path"
        private const val KEY_CONFIG_URL = "config_url"
    }

    fun getGithubToken(): String = sharedPreferences.getString(KEY_GITHUB_TOKEN, "") ?: ""
    fun getGithubRepo(): String = sharedPreferences.getString(KEY_GITHUB_REPO, "BlidaServices/srt-qa-progress") ?: "BlidaServices/srt-qa-progress"
    fun getGithubPath(): String = sharedPreferences.getString(KEY_GITHUB_PATH, "done_ids.json") ?: "done_ids.json"
    fun saveGithubSync(token: String, repo: String, path: String) {
        sharedPreferences.edit()
            .putString(KEY_GITHUB_TOKEN, token.trim())
            .putString(KEY_GITHUB_REPO, repo.trim().ifBlank { "BlidaServices/srt-qa-progress" })
            .putString(KEY_GITHUB_PATH, path.trim().ifBlank { "done_ids.json" })
            .apply()
    }

    fun getConfigUrl(): String = sharedPreferences.getString(KEY_CONFIG_URL, "") ?: ""
    fun saveConfigUrl(url: String) { sharedPreferences.edit().putString(KEY_CONFIG_URL, url.trim()).apply() }

    fun getApiKeys(): List<String> {
        val multi = sharedPreferences.getString(KEY_GEMINI_API_KEYS, null)
            ?.lineSequence()?.map { it.trim() }?.filter { it.isNotBlank() }?.toList().orEmpty()
        if (multi.isNotEmpty()) return multi
        val single = getApiKeySingle()
        return if (single.isNullOrBlank()) emptyList() else listOf(single)
    }

    fun getApiKey(): String? = getApiKeys().firstOrNull()

    private fun getApiKeySingle(): String? {
        val saved = sharedPreferences.getString(KEY_GEMINI_API_KEY, null)?.takeIf { it.isNotBlank() }
        if (!saved.isNullOrBlank()) return saved
        val buildConfigKey = try {
            BuildConfig.GEMINI_API_KEY
        } catch (_: Throwable) {
            null
        }
        return buildConfigKey?.takeIf { it.isNotBlank() && it != "MY_GEMINI_API_KEY" }
    }

    fun isVerified(): Boolean {
        if (sharedPreferences.getBoolean(KEY_IS_VERIFIED, false) && !sharedPreferences.getString(KEY_GEMINI_API_KEY, null).isNullOrBlank()) {
            return true
        }
        val buildConfigKey = try {
            BuildConfig.GEMINI_API_KEY
        } catch (_: Throwable) {
            null
        }
        return !buildConfigKey.isNullOrBlank() && buildConfigKey != "MY_GEMINI_API_KEY"
    }

    fun saveApiKey(apiKey: String) {
        saveApiKeys(listOf(apiKey))
    }

    fun saveApiKeys(keys: List<String>) {
        val cleaned = keys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        sharedPreferences.edit()
            .putString(KEY_GEMINI_API_KEY, cleaned.firstOrNull() ?: "")
            .putString(KEY_GEMINI_API_KEYS, cleaned.joinToString("\n"))
            .putBoolean(KEY_IS_VERIFIED, cleaned.isNotEmpty())
            .apply()
    }

    fun addApiKeysBulk(text: String) {
        val existing = getApiKeys().toMutableList()
        val added = text.lineSequence().map { it.trim() }.filter { it.isNotBlank() }
        existing.addAll(added)
        saveApiKeys(existing)
    }

    fun markInvalid() {
        sharedPreferences.edit()
            .putBoolean(KEY_IS_VERIFIED, false)
            .apply()
    }

    fun clearApiKey() {
        sharedPreferences.edit()
            .remove(KEY_GEMINI_API_KEY)
            .remove(KEY_GEMINI_API_KEYS)
            .remove(KEY_IS_VERIFIED)
            .apply()
    }

    fun hasApiKey(): Boolean = getApiKeys().isNotEmpty()
}
