package com.mhm.speaktowrite.models

import com.mhm.speaktowrite.ServiceLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object PostProcessor {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun process(text: String, prompt: String, apiKey: String, model: String): String? {
        return withContext(Dispatchers.IO) {
            try {
                val bodyJson = JSONObject().apply {
                    if (prompt.isNotBlank()) {
                        put("systemInstruction", JSONObject().apply {
                            put("parts", JSONArray().apply {
                                put(JSONObject().apply { put("text", prompt) })
                            })
                        })
                    }

                    val contentsArray = JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().apply {
                                put(JSONObject().apply { put("text", text) })
                            })
                        })
                    }
                    put("contents", contentsArray)
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.1)
                    })
                }

                val body = bodyJson.toString().toRequestBody("application/json".toMediaType())
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

                val request = Request.Builder()
                    .url(url)
                    .addHeader("x-goog-api-key", apiKey)
                    .post(body)
                    .build()

                client.newCall(request).execute().use { response ->
                    val responseBody = response.body?.string() ?: ""
                    if (!response.isSuccessful) {
                        ServiceLogger.w("PostProcessor", "Gemini API error: HTTP ${response.code}")
                        return@withContext null
                    }

                    val obj = JSONObject(responseBody)
                    if (obj.has("candidates")) {
                        val candidates = obj.getJSONArray("candidates")
                        if (candidates.length() > 0) {
                            val content = candidates.getJSONObject(0).getJSONObject("content")
                            if (content.has("parts")) {
                                val parts = content.getJSONArray("parts")
                                if (parts.length() > 0) {
                                    return@withContext parts.getJSONObject(0).getString("text").trim()
                                }
                            }
                        }
                    }
                }
                null
            } catch (e: Exception) {
                ServiceLogger.e("PostProcessor", "Gemini post-process failed: ${e.message}", e)
                null
            }
        }
    }
}
