package eu.kanade.tachiyomi.animeextension.en.animenexus

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

internal const val IMAGE_CDN = "https://anime.delivery"
internal const val API_BASE = "https://api.anime.nexus"

@Serializable
data class PaginatedResponseDto<T>(
    val data: List<T> = emptyList(),
    val meta: PaginationMetaDto? = null,
)

@Serializable
data class DataResponseDto<T>(
    val data: T? = null,
)

@Serializable
data class PaginationMetaDto(
    @SerialName("current_page") val currentPage: Int = 1,
    @SerialName("last_page") val lastPage: Int = 1,
    @SerialName("per_page") val perPage: Int = 20,
    val total: Int = 0,
) {
    fun hasNextPage(): Boolean = currentPage < lastPage
}

@Serializable
data class AnimeSummaryDto(
    val id: String? = null,
    val slug: String? = null,
    val name: String? = null,
    @SerialName("name_alt") val nameAlt: String? = null,
    val description: String? = null,
    val status: String? = null,
    val type: String? = null,
    @SerialName("episode_count") val episodeCount: Int? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val poster: ImageObjectDto? = null,
    val genres: List<GenreDto>? = null,
)

@Serializable
data class AnimeDetailsDto(
    val id: String? = null,
    val slug: String? = null,
    val name: String? = null,
    @SerialName("name_alt") val nameAlt: String? = null,
    val description: String? = null,
    val status: String? = null,
    val type: String? = null,
    @SerialName("episode_count") val episodeCount: Int? = null,
    @SerialName("episode_count_current") val episodeCountCurrent: Int? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("end_date") val endDate: String? = null,
    val premiered: String? = null,
    @SerialName("parental_rating") val parentalRating: String? = null,
    @SerialName("mal_id") val malId: Int? = null,
    @SerialName("anilist_id") val anilistId: Int? = null,
    val average: AverageScoreDto? = null,
    val poster: ImageObjectDto? = null,
    val genres: List<GenreDto>? = null,
)

@Serializable
data class AverageScoreDto(
    val score: Float? = null,
    val users: Int? = null,
)

@Serializable
data class GenreDto(
    val id: String? = null,
    val name: String? = null,
    val code: String? = null,
)

@Serializable
data class ImageObjectDto(
    val resized: Map<String, String>? = null,
) {
    fun bestPoster(): String? {
        val map = resized ?: return null
        val path = map["640x960"]
            ?: map["480x720"]
            ?: map["1560x2340"]
            ?: map["240x360"]
            ?: map.values.firstOrNull()
        return resolveImageUrl(path)
    }

    fun bestEpisodeThumbnail(): String? {
        val map = resized ?: return null
        val path = map["1280x720"]
            ?: map["1024x576"]
            ?: map["640x360"]
            ?: map["1920x1080"]
            ?: map.values.firstOrNull()
        return resolveImageUrl(path)
    }
}

@Serializable
data class EpisodeDto(
    val id: String? = null,
    val title: String? = null,
    val slug: String? = null,
    val number: Float? = null,
    val duration: Int? = null,
    val image: ImageObjectDto? = null,
    @SerialName("video_meta") val videoMeta: VideoMetaDto? = null,
    @SerialName("is_filler") val isFiller: Int? = null,
    @SerialName("is_recap") val isRecap: Int? = null,
)

@Serializable
data class VideoMetaDto(
    @SerialName("subtitle_languages") val subtitleLanguages: List<String>? = null,
    @SerialName("audio_languages") val audioLanguages: List<String>? = null,
    val status: String? = null,
)

@Serializable
data class StreamResponseDto(
    val hls: String? = null,
    val subtitles: List<SubtitleDto>? = null,
    val thumbnails: String? = null,
    @SerialName("video_meta") val videoMeta: StreamVideoMetaDto? = null,
)

@Serializable
data class StreamVideoMetaDto(
    val duration: Int? = null,
    val chapters: String? = null,
    @SerialName("audio_languages") val audioLanguages: List<String>? = null,
    val status: String? = null,
)

@Serializable
data class SubtitleDto(
    val id: String? = null,
    val url: String? = null,
    val file: String? = null,
    val src: String? = null,
    val label: String? = null,
    val lang: String? = null,
    val language: String? = null,
    val srcLang: String? = null,
    val title: String? = null,
) {
    fun resolvedUrl(): String? = (src ?: url ?: file)?.takeIf { it.isNotBlank() }
    fun resolvedLabel(): String = (label ?: title ?: language ?: lang ?: srcLang)?.takeIf { it.isNotBlank() } ?: "Subtitle"
}

internal fun resolveImageUrl(path: String?): String? {
    val value = path?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (value.startsWith("http://") || value.startsWith("https://")) {
        value
    } else {
        IMAGE_CDN + (if (value.startsWith("/")) value else "/$value")
    }
}
