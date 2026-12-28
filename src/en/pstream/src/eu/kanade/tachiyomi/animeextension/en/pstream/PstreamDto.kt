package eu.kanade.tachiyomi.animeextension.en.pstream

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Locale

private const val TMDB_IMAGE_BASE = "https://image.tmdb.org/t/p/w500"

private fun parseDate(dateStr: String?): Long {
    if (dateStr.isNullOrBlank()) return 0L
    return runCatching {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dateStr)?.time ?: 0L
    }.getOrDefault(0L)
}

@Serializable
data class SearchResponseDto(
    val page: Int? = null,
    val total_pages: Int? = null,
    val results: List<TmdbItemDto>? = null,
)

@Serializable
data class TmdbItemDto(
    val id: Long? = null,
    val title: String? = null,
    val name: String? = null,
    val overview: String? = null,
    val poster_path: String? = null,
    val backdrop_path: String? = null,
    val media_type: String? = null,
    val release_date: String? = null,
    val first_air_date: String? = null,
    val vote_average: Double? = null,
    val genre_ids: List<Int>? = null,
) {
    fun toSAnime(forcedMediaType: String? = null): SAnime? {
        if (media_type == "person") return null
        val itemId = id ?: return null
        val resolvedType = forcedMediaType ?: media_type
        val isMovie = resolvedType == "movie" || (resolvedType == null && title != null)
        val displayTitle = title ?: name ?: return null
        val imagePath = poster_path ?: backdrop_path
        val fullImageUrl = if (!imagePath.isNullOrBlank()) "$TMDB_IMAGE_BASE$imagePath" else ""

        return SAnime.create().apply {
            this.title = displayTitle
            this.url = if (isMovie) "/movie/$itemId" else "/tv/$itemId"
            this.thumbnail_url = fullImageUrl
            this.description = overview
        }
    }
}

@Serializable
data class MovieDetailsDto(
    val id: Long? = null,
    val title: String? = null,
    val overview: String? = null,
    val poster_path: String? = null,
    val backdrop_path: String? = null,
    val release_date: String? = null,
    val status: String? = null,
    val vote_average: Double? = null,
    val runtime: Int? = null,
    val genres: List<GenreDto>? = null,
) {
    fun toSAnime(fallbackUrl: String): SAnime {
        val imagePath = poster_path ?: backdrop_path
        val fullImageUrl = if (!imagePath.isNullOrBlank()) "$TMDB_IMAGE_BASE$imagePath" else ""

        return SAnime.create().apply {
            this.title = this@MovieDetailsDto.title ?: "Movie"
            this.url = fallbackUrl
            this.thumbnail_url = fullImageUrl
            this.description = overview
            this.genre = genres?.mapNotNull { it.name }?.joinToString(", ")
            this.status = when (this@MovieDetailsDto.status) {
                "Released" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }
}

@Serializable
data class TvDetailsDto(
    val id: Long? = null,
    val name: String? = null,
    val overview: String? = null,
    val poster_path: String? = null,
    val backdrop_path: String? = null,
    val first_air_date: String? = null,
    val status: String? = null,
    val vote_average: Double? = null,
    val number_of_seasons: Int? = null,
    val genres: List<GenreDto>? = null,
    val seasons: List<SeasonDto>? = null,
) {
    fun toSAnime(fallbackUrl: String): SAnime {
        val imagePath = poster_path ?: backdrop_path
        val fullImageUrl = if (!imagePath.isNullOrBlank()) "$TMDB_IMAGE_BASE$imagePath" else ""

        return SAnime.create().apply {
            this.title = this@TvDetailsDto.name ?: "TV Show"
            this.url = fallbackUrl
            this.thumbnail_url = fullImageUrl
            this.description = overview
            this.genre = genres?.mapNotNull { it.name }?.joinToString(", ")
            this.status = when (this@TvDetailsDto.status) {
                "Ended", "Canceled" -> SAnime.COMPLETED
                "Returning Series", "In Production" -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
        }
    }
}

@Serializable
data class GenreDto(
    val id: Int? = null,
    val name: String? = null,
)

@Serializable
data class SeasonDto(
    val id: Long? = null,
    val season_number: Int? = null,
    val episode_count: Int? = null,
    val name: String? = null,
)

@Serializable
data class SeasonDetailsDto(
    val id: Long? = null,
    val season_number: Int? = null,
    val episodes: List<EpisodeDto>? = null,
)

@Serializable
data class EpisodeDto(
    val id: Long? = null,
    val episode_number: Int? = null,
    val season_number: Int? = null,
    val name: String? = null,
    val air_date: String? = null,
    val overview: String? = null,
    val still_path: String? = null,
) {
    fun toSEpisode(showId: Long, fallbackSeason: Int): SEpisode {
        val sNum = season_number ?: fallbackSeason
        val eNum = episode_number ?: 1
        val epTitle = name?.takeIf { it.isNotBlank() } ?: "Episode $eNum"

        return SEpisode.create().apply {
            this.name = "S$sNum E$eNum - $epTitle"
            this.episode_number = eNum.toFloat()
            this.date_upload = parseDate(air_date)
            this.url = "/tv/$showId?season=$sNum&episode=$eNum"
            this.scanlator = "Season $sNum"
        }
    }
}

@Serializable
data class VidrockServerDto(
    val url: String? = null,
    val language: String? = null,
    val flag: String? = null,
    val type: String? = null,
)

@Serializable
data class AstraItemDto(
    val url: String? = null,
    val resolution: Int? = null,
)

@Serializable
data class SubtitleDto(
    val file: String? = null,
    val url: String? = null,
    val label: String? = null,
    val display: String? = null,
    val language: String? = null,
)
