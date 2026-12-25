package eu.kanade.tachiyomi.multisrc.anikototheme

import extensions.utils.WebViewFetcher
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import eu.kanade.tachiyomi.lib.episodemetadatafetcher.EpisodeMetadataFetcher as CommonFetcher

/**
 * Wrapper around the shared episode-metadata fetcher, keeping WebView fallback wired for
 * Cloudflare-challenged endpoints and one entry point for titles, descriptions, and thumbnails.
 */
class EpisodeMetadataFetcher(
    client: OkHttpClient,
    json: Json,
    webViewFetcher: WebViewFetcher? = null,
    tmdbApiKey: String = "",
) {
    private val delegate = CommonFetcher(
        client = client,
        json = json,
        webViewFetchText = webViewFetcher?.let { fetcher -> { url -> fetcher.fetchText(url) } },
        webViewPostJson = webViewFetcher?.let { fetcher -> { url, body -> fetcher.postJson(url, body) } },
        tmdbApiKey = tmdbApiKey,
    )

    data class EpisodeMetadata(
        val title: String?,
        val description: String?,
        val thumbnailUrl: String?,
        val airdate: String?,
    )

    suspend fun fetchAnimeMetadata(title: String): CommonFetcher.AnimeMetadata? = delegate.fetchAnimeMetadata(title)

    suspend fun fetch(
        malId: String,
        animeTitle: String?,
        fallbackThumbnailUrl: String?,
    ): Map<Int, EpisodeMetadata> = delegate.fetch(malId, animeTitle, fallbackThumbnailUrl).mapValues { (_, meta) ->
        EpisodeMetadata(
            title = meta.title,
            description = meta.description,
            thumbnailUrl = meta.thumbnailUrl,
            airdate = meta.airdate,
        )
    }
}
