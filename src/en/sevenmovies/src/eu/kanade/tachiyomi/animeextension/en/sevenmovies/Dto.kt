package eu.kanade.tachiyomi.animeextension.en.sevenmovies

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.Track
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class DiscoverResponseDto(
    val items: List<CatalogItemDto> = emptyList(),
    val page: Int = 1,
    val totalPages: Int = 1,
)

@Serializable
data class SearchResponseDto(
    val results: List<CatalogItemDto> = emptyList(),
)

@Serializable
data class CatalogItemDto(
    val id: Int = 0,
    val title: String = "",
    val poster: String? = null,
    val mediaType: String = "movie",
    val description: String? = null,
) {
    fun toSAnime(): SAnime = SAnime.create().apply {
        val type = if (mediaType.equals("tv", ignoreCase = true)) "tv" else "movie"
        url = "$type/$id"
        title = this@CatalogItemDto.title.ifBlank { "Untitled" }
        thumbnail_url = poster
        description = this@CatalogItemDto.description
    }
}

@Serializable
data class TmdbGenreDto(
    val id: Int = 0,
    val name: String = "",
)

@Serializable
data class TmdbMovieDto(
    val id: Int = 0,
    val title: String? = null,
    val overview: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    val status: String? = null,
    val genres: List<TmdbGenreDto> = emptyList(),
)

@Serializable
data class TmdbSeasonSummaryDto(
    @SerialName("season_number") val seasonNumber: Int = 0,
    val name: String? = null,
    @SerialName("episode_count") val episodeCount: Int = 0,
)

@Serializable
data class TmdbTvDto(
    val id: Int = 0,
    val name: String? = null,
    val overview: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    val status: String? = null,
    val genres: List<TmdbGenreDto> = emptyList(),
    val seasons: List<TmdbSeasonSummaryDto> = emptyList(),
)

@Serializable
data class TmdbSeasonDto(
    val episodes: List<TmdbEpisodeDto> = emptyList(),
)

@Serializable
data class TmdbEpisodeDto(
    @SerialName("episode_number") val episodeNumber: Int = 1,
    @SerialName("season_number") val seasonNumber: Int = 1,
    val name: String? = null,
    @SerialName("air_date") val airDate: String? = null,
)

@Serializable
data class ProviderRefDto(
    val id: String = "",
    val label: String = "",
    val tag: String? = null,
)

@Serializable
data class SubtitleDto(
    val url: String = "",
    val label: String? = null,
    val lang: String? = null,
) {
    fun toTrack(): Track? {
        if (url.isBlank()) return null
        return Track(url = url, lang = label ?: lang ?: "Subtitle")
    }
}

@Serializable
data class StreamDto(
    val url: String = "",
    val type: String? = null,
    val quality: String? = null,
    val label: String? = null,
    val subtitles: List<SubtitleDto> = emptyList(),
)

@Serializable
data class SourcesDto(
    val provider: ProviderRefDto? = null,
    val servers: List<ProviderRefDto> = emptyList(),
    val streams: List<StreamDto> = emptyList(),
    val error: String? = null,
)

@Serializable
data class HosterDataDto(
    val label: String = "",
    val sourcesUrl: String = "",
    val refererUrl: String = "",
    val sealed: String? = null,
)
