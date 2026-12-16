package eu.kanade.tachiyomi.multisrc.anikototheme

import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import eu.kanade.tachiyomi.lib.episodemetadatafetcher.EpisodeMetadataFetcher as CommonFetcher

/**
 * Thinnest possible wrapper around the shared episode-metadata fetcher, so the theme keeps one
 * entry point for episode titles, descriptions and preview images.
 */
class EpisodeMetadataFetcher(
    client: OkHttpClient,
    json: Json,
    tmdbApiKey: String = "",
) {
    private val delegate = CommonFetcher(
        client = client,
        json = json,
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
