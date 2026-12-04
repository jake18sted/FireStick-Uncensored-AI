package com.example.firestickai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class GenResult(val file: File? = null, val error: String? = null)

class VeniceApiClient(private val apiKey: String, private val context: Context) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(600, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    /**
     * Preprocess reference image so it satisfies Venice/Seedance/Seedream constraints:
     * - aspect ratio between ~0.45 and ~2.4
     * - min side >= 512, max side <= 2048
     * - JPEG compressed under ~15 MB (well under 25 MB limit)
     * Returns pure base64 (no data: prefix).
     */
    private fun processImageForUpload(uri: Uri): String? {
        return try {
            val input = context.contentResolver.openInputStream(uri) ?: return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(input, null, options)
            input.close()

            val origW = options.outWidth
            val origH = options.outHeight
            if (origW <= 0 || origH <= 0) return null

            var sample = 1
            while (origW / sample > 2048 || origH / sample > 2048) sample *= 2

            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sample }
            val stream2 = context.contentResolver.openInputStream(uri) ?: return null
            var bmp = BitmapFactory.decodeStream(stream2, null, decodeOptions) ?: return null
            stream2.close()

            // Enforce aspect ratio 0.45..2.4 by center-cropping if needed
            val ar = bmp.width.toFloat() / bmp.height
            if (ar < 0.45f || ar > 2.4f) {
                val targetAr = if (ar < 0.45f) 0.5f else 2.0f
                val newW: Int
                val newH: Int
                if (ar < targetAr) {
                    newW = (bmp.height * targetAr).toInt().coerceAtLeast(512)
                    newH = bmp.height
                } else {
                    newW = bmp.width
                    newH = (bmp.width / targetAr).toInt().coerceAtLeast(512)
                }
                val x = ((bmp.width - newW) / 2).coerceAtLeast(0)
                val y = ((bmp.height - newH) / 2).coerceAtLeast(0)
                val cropW = newW.coerceAtMost(bmp.width)
                val cropH = newH.coerceAtMost(bmp.height)
                val cropped = Bitmap.createBitmap(bmp, x, y, cropW, cropH)
                if (cropped != bmp) bmp.recycle()
                bmp = cropped
            }

            // Scale so min side >= 512 and max side <= 2048
            val minSide = minOf(bmp.width, bmp.height)
            val maxSide = maxOf(bmp.width, bmp.height)
            var scale = 1f
            if (minSide < 512) scale = 512f / minSide
            if (maxSide * scale > 2048) scale = 2048f / maxSide
            if (scale != 1f) {
                val nw = (bmp.width * scale).toInt().coerceAtLeast(512)
                val nh = (bmp.height * scale).toInt().coerceAtLeast(512)
                val scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true)
                if (scaled != bmp) bmp.recycle()
                bmp = scaled
            }

            // Compress to JPEG, targeting under 15 MB
            var quality = 90
            var bytes: ByteArray
            do {
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                bytes = baos.toByteArray()
                quality -= 10
            } while (bytes.size > 15 * 1024 * 1024 && quality >= 40)

            bmp.recycle()
            Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (e: Exception) {
            null
        }
    }

    private fun saveBytes(bytes: ByteArray, ext: String): File? = try {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        val file = File(dir, "result_${System.currentTimeMillis()}.$ext")
        FileOutputStream(file).use { it.write(bytes) }
        file
    } catch (e: Exception) { null }

    private fun violationReason(resp: okhttp3.Response): String? {
        val blurred = resp.header("x-venice-is-blurred") == "true"
        val violation = resp.header("x-venice-is-content-violation") == "true"
        val adult = resp.header("x-venice-is-adult-model-content-violation") == "true"
        return when {
            adult -> "Adult content policy violation"
            violation -> "Content policy violation"
            blurred -> "Content blurred by safe mode"
            else -> null
        }
    }

    fun editImage(prompt: String, imageUris: List<Uri>): GenResult {
        if (imageUris.isEmpty()) return GenResult(error = "No reference images")
        val processed = imageUris.mapNotNull { processImageForUpload(it) }
        if (processed.isEmpty()) return GenResult(error = "Failed to process reference images")

        val json = JSONObject().apply {
            put("prompt", prompt)
            put("safe_mode", false)
            put("output_format", "jpeg")
            put("aspect_ratio", "auto")
            put("resolution", "1K")
            if (processed.size == 1) {
                put("model", "seedream-v5-5-edit")
                put("image", processed.first())
            } else {
                put("modelId", "seedream-v5-5-edit")
                val arr = JSONArray()
                processed.take(5).forEach { arr.put(it) }
                put("images", arr)
            }
        }

        val url = if (processed.size == 1)
            "https://api.venice.ai/api/v1/image/edit"
        else
            "https://api.venice.ai/api/v1/image/multi-edit"

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                val reason = violationReason(resp)
                if (!resp.isSuccessful || reason != null) {
                    val body = resp.body?.string()?.take(400) ?: ""
                    return GenResult(error = reason ?: "HTTP ${resp.code}: $body")
                }
                val bytes = resp.body?.bytes() ?: return GenResult(error = "No image data in response")
                if (bytes.isEmpty() || bytes.size < 1000) return GenResult(error = "Empty or invalid image response")
                GenResult(file = saveBytes(bytes, "jpg"))
            }
        } catch (e: Exception) { GenResult(error = e.message ?: "Edit exception") }
    }

    fun generateImage(prompt: String): GenResult {
        // Align with v1.11 working params for prompt-only
        val json = JSONObject().apply {
            put("model", "seedream-v5-5")
            put("prompt", prompt)
            put("safe_mode", false)
            put("format", "jpeg")
            put("resolution", "1K")
            put("aspect_ratio", "1:1")
        }
        val req = Request.Builder()
            .url("https://api.venice.ai/api/v1/image/generate")
            .addHeader("Authorization", "Bearer $apiKey")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val reason = violationReason(resp)
                if (!resp.isSuccessful || reason != null) {
                    val body = resp.body?.string()?.take(400) ?: ""
                    return GenResult(error = reason ?: "HTTP ${resp.code}: $body")
                }
                val ct = resp.header("Content-Type") ?: ""
                val bytes = if (ct.contains("image")) {
                    resp.body?.bytes() ?: return GenResult(error = "No image data")
                } else {
                    // Fallback JSON path (v1.11 style)
                    val bodyStr = resp.body?.string() ?: return GenResult(error = "Empty response")
                    try {
                        val j = JSONObject(bodyStr)
                        val b64 = j.optJSONArray("images")?.optString(0)
                            ?: j.optJSONObject("data")?.optString("b64_json")
                            ?: j.optString("b64_json")
                        if (!b64.isNullOrBlank()) Base64.decode(b64, Base64.DEFAULT) else null
                    } catch (e: Exception) { null } ?: return GenResult(error = "No image data")
                }
                if (bytes.isEmpty() || bytes.size < 1000) return GenResult(error = "Empty or invalid image response")
                GenResult(file = saveBytes(bytes, "jpg"))
            }
        } catch (e: Exception) { GenResult(error = e.message ?: "Generate exception") }
    }

    fun animateImage(prompt: String, imageUris: List<Uri>, duration: String = "5s"): GenResult {
        val hasRefs = imageUris.isNotEmpty()
        val model = when {
            !hasRefs -> "seedance-2-5-text-to-video-basic"
            imageUris.size == 1 -> "seedance-2-5-image-to-video-basic"
            else -> "seedance-2-5-reference-to-video-basic"
        }

        val json = JSONObject().apply {
            put("model", model)
            put("prompt", prompt)
            put("duration", duration)
            put("resolution", "720p")
            // Prompt-only uses 16:9 like v1.11; refs use auto
            put("aspect_ratio", if (hasRefs) "auto" else "16:9")
            if (imageUris.size == 1) {
                val b64 = processImageForUpload(imageUris.first()) ?: return GenResult(error = "Failed to process reference image")
                put("image_url", "data:image/jpeg;base64,$b64")
            } else if (imageUris.size > 1) {
                val arr = JSONArray()
                imageUris.take(5).forEach { uri ->
                    processImageForUpload(uri)?.let { arr.put("data:image/jpeg;base64,$it") }
                }
                if (arr.length() == 0) return GenResult(error = "Failed to process reference images")
                put("reference_image_urls", arr)
            }
        }

        val req = Request.Builder()
            .url("https://api.venice.ai/api/v1/video/queue")
            .addHeader("Authorization", "Bearer $apiKey")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val body = resp.body?.string() ?: ""
                    return GenResult(error = "Queue failed HTTP ${resp.code}: ${body.take(400)}")
                }
                val j = JSONObject(resp.body?.string() ?: return GenResult(error = "Empty queue response"))
                val qid = j.optString("queue_id")
                val usedModel = j.optString("model", model)
                if (qid.isBlank()) return GenResult(error = "No queue_id returned")

                for (i in 1..80) {
                    Thread.sleep(5000)
                    val poll = JSONObject().apply {
                        put("model", usedModel)
                        put("queue_id", qid)
                    }
                    val pr = Request.Builder()
                        .url("https://api.venice.ai/api/v1/video/retrieve")
                        .addHeader("Authorization", "Bearer $apiKey")
                        .post(poll.toString().toRequestBody("application/json".toMediaType()))
                        .build()
                    client.newCall(pr).execute().use { prr ->
                        val reason = violationReason(prr)
                        if (reason != null) return GenResult(error = reason)
                        val ct = prr.header("Content-Type") ?: ""
                        if (prr.isSuccessful && (ct.contains("video") || ct.contains("octet-stream"))) {
                            val bytes = prr.body?.bytes() ?: return GenResult(error = "Empty video body")
                            if (bytes.size < 1000) return GenResult(error = "Empty or invalid video")
                            return GenResult(file = saveBytes(bytes, "mp4"))
                        }
                        if (!prr.isSuccessful && prr.code != 202 && prr.code != 404) {
                            val errBody = prr.body?.string()?.take(200) ?: ""
                        }
                    }
                }
                GenResult(error = "Timeout after polling")
            }
        } catch (e: Exception) { GenResult(error = e.message ?: "Video exception") }
    }
}
