package eu.kanade.tachiyomi.animeextension.ar.witanime.extractors

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Resolves a MEGA embed/file link to its encrypted file URL for [MegaStreamInterceptor]. */
class MegaExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val streams: MegaStreamInterceptor,
) {
    fun videosFromUrl(url: String, qualityLabel: String): List<Video> {
        val httpUrl = url.toHttpUrlOrNull() ?: return emptyList()
        val fragment = httpUrl.fragment.orEmpty()
        val segments = httpUrl.pathSegments
        val fileId: String
        val keyText: String

        when {
            segments.firstOrNull() in listOf("embed", "file") -> {
                fileId = segments.getOrNull(1).orEmpty()
                keyText = fragment.substringBefore("!").substringBefore("/")
            }

            fragment.startsWith("!") -> {
                val parts = fragment.removePrefix("!").split("!")
                fileId = parts.getOrNull(0).orEmpty()
                keyText = parts.getOrNull(1).orEmpty()
            }

            else -> return emptyList()
        }

        if (fileId.isBlank() || keyText.isBlank()) return emptyList()
        val key = runCatching {
            Base64.decode(keyText, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }.getOrNull() ?: return emptyList()
        if (key.size != 32) return emptyList()

        val response = runCatching {
            client.newCall(
                Request.Builder()
                    .url("https://g.api.mega.co.nz/cs?id=${System.currentTimeMillis()}")
                    .headers(headers)
                    .post(
                        """[{"a":"g","g":1,"p":"$fileId"}]"""
                            .toRequestBody("application/json".toMediaType()),
                    )
                    .build(),
            ).execute()
        }.getOrNull() ?: return emptyList()

        response.use {
            if (!it.isSuccessful) return emptyList()
            val entries = runCatching { it.parseAs<List<MegaFileInfo>>() }.getOrNull() ?: return emptyList()
            val file = entries.firstOrNull { entry -> entry.g.isNotBlank() && entry.s > 0 } ?: return emptyList()
            val downloadUrl = file.g.replaceFirst(Regex("^http://"), "https://").toHttpUrlOrNull()
                ?: return emptyList()
            streams.register(downloadUrl, key, file.s)
            return listOf(
                Video(
                    videoUrl = downloadUrl.toString(),
                    videoTitle = qualityLabel,
                    headers = null,
                ),
            )
        }
    }

    @Serializable
    private data class MegaFileInfo(
        val s: Long = 0,
        val g: String = "",
    )
}
