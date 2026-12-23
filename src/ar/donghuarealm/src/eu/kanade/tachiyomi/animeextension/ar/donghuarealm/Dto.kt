package eu.kanade.tachiyomi.animeextension.ar.donghuarealm

import kotlinx.serialization.Serializable

@Serializable
data class TrpcResponse<T>(
    val result: TrpcResult<T>,
)

@Serializable
data class TrpcResult<T>(
    val data: TrpcData<T>,
)

@Serializable
data class TrpcData<T>(
    val json: T,
)

@Serializable
data class GenreDto(
    val id: Int = 0,
    val name: String = "",
    val nameEn: String? = null,
    val slug: String = "",
)

@Serializable
data class SeriesDto(
    val id: Int = 0,
    val title: String = "",
    val titleEn: String? = null,
    val slug: String = "",
    val description: String? = null,
    val image: String? = null,
    val bannerImage: String? = null,
    val year: Int? = null,
    val rating: String? = null,
    val views: Int? = null,
    val status: String? = null,
    val quality: String? = null,
    val hasSubtitles: Boolean? = null,
    val totalEpisodes: Int? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val genres: List<GenreDto>? = null,
)

@Serializable
data class MovieDto(
    val id: Int = 0,
    val title: String = "",
    val titleEn: String? = null,
    val slug: String = "",
    val description: String? = null,
    val image: String? = null,
    val bannerImage: String? = null,
    val year: Int? = null,
    val rating: String? = null,
    val views: Int? = null,
    val quality: String? = null,
    val hasSubtitles: Boolean? = null,
    val duration: Int? = null,
    val videoUrl: String? = null,
    val videoUrl2: String? = null,
    val videoUrl3: String? = null,
    val bunnyVideoId: String? = null,
    val filemoonUrl: String? = null,
    val earnvidsUrl: String? = null,
    val softsubQuality: String? = null,
    val hardsubQuality: String? = null,
    val downloadUrl4k: String? = null,
    val downloadUrl1080p: String? = null,
    val downloadUrl720p: String? = null,
    val downloadUrl480p: String? = null,
    val vipServerUrl: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val genres: List<GenreDto>? = null,
)

@Serializable
data class SearchItemDto(
    val id: Int = 0,
    val slug: String = "",
    val title: String = "",
    val titleEn: String? = null,
    val image: String? = null,
    val year: Int? = null,
    val rating: String? = null,
    val quality: String? = null,
    val hasSubtitles: Boolean? = null,
    val views: Int? = null,
    val type: String = "series",
    val status: String? = null,
    val totalEpisodes: Int? = null,
)

@Serializable
data class EpisodeSummaryDto(
    val id: Int = 0,
    val seriesId: Int = 0,
    val episodeNumber: String = "",
    val sortOrder: Int? = null,
    val title: String? = null,
    val thumbnail: String? = null,
    val duration: Int? = null,
    val views: Int? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val vipExclusive: Boolean? = null,
)

@Serializable
data class EpisodeDetailDto(
    val id: Int = 0,
    val seriesId: Int = 0,
    val episodeNumber: String = "",
    val sortOrder: Int? = null,
    val title: String? = null,
    val videoUrl: String? = null,
    val videoUrl2: String? = null,
    val videoUrl3: String? = null,
    val bunnyVideoId: String? = null,
    val filemoonUrl: String? = null,
    val earnvidsUrl: String? = null,
    val downloadUrl4k: String? = null,
    val downloadUrl1080p: String? = null,
    val downloadUrl720p: String? = null,
    val downloadUrl480p: String? = null,
    val softsubQuality: String? = null,
    val hardsubQuality: String? = null,
    val vipServerUrl: String? = null,
    val isStillExclusive: Boolean? = null,
)

@Serializable
data class SubtitleDto(
    val id: Int = 0,
    val episodeId: Int? = null,
    val language: String? = null,
    val label: String? = null,
    val url: String? = null,
    val fileUrl: String? = null,
)
