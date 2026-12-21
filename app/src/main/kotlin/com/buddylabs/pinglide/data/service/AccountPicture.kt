package com.buddylabs.pinglide.data.service

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

private const val MAX_PICTURE_BYTES = 2L * 1024 * 1024
private val pictureClient = serviceHttpClient(debug = false).newBuilder()
    .followRedirects(true)
    .callTimeout(5, TimeUnit.SECONDS)
    .build()

internal suspend fun readAccountPicture(picture: String?): ByteArray? {
    val url = picture?.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty()
    } ?: return null
    return withContext(Dispatchers.IO) {
        try {
            // Profile images are public presentation data. Never attach the Service credentials.
            pictureClient.newCall(
                Request.Builder().url(url).get().build()
            ).execute().use { response ->
                val body = response.body
                if (!response.isSuccessful || body.contentType()?.type != "image" ||
                    body.contentLength() > MAX_PICTURE_BYTES
                ) {
                    return@use null
                }
                val source = body.source()
                if (source.request(MAX_PICTURE_BYTES + 1)) null else source.readByteArray()
            }
        } catch (_: IOException) {
            null
        }
    }
}
