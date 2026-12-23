package eu.kanade.tachiyomi.animeextension.en.anv

import kotlinx.serialization.Serializable

@Serializable
data class CatalogRequest(
    val operation: String,
    val variables: CatalogVariables,
)

@Serializable
data class CatalogVariables(
    val page: Int? = null,
    val perPage: Int? = null,
    val search: String? = null,
    val slug: String? = null,
    val sort: List<String>? = null,
    val genre: String? = null,
    val season: String? = null,
    val seasonYear: Int? = null,
    val format: String? = null,
    val status: String? = null,
)

@Serializable
data class CatalogResponse(
    val data: CatalogData? = null,
)

@Serializable
data class CatalogData(
    val Page: CatalogPage? = null,
    val Media: AnvMedia? = null,
)

@Serializable
data class CatalogPage(
    val media: List<AnvMedia> = emptyList(),
)

@Serializable
data class RecentEpisodesResponse(
    val schedules: List<RecentSchedule> = emptyList(),
)

@Serializable
data class RecentSchedule(
    val episode: Int? = null,
    val media: AnvMedia? = null,
)

@Serializable
data class AnvMedia(
    val id: Long = 0,
    val idMal: Long? = null,
    val slug: String = "",
    val title: AnvTitle? = null,
    val description: String? = null,
    val coverImage: AnvCoverImage? = null,
    val status: String? = null,
    val genres: List<String> = emptyList(),
    val episodes: Int? = null,
    val studios: AnvStudios? = null,
    val streamingEpisodes: List<AnvStreamingEpisode> = emptyList(),
)

@Serializable
data class AnvTitle(
    val english: String? = null,
    val romaji: String? = null,
    val native: String? = null,
) {
    fun preferred(): String = english?.takeIf { it.isNotBlank() }
        ?: romaji?.takeIf { it.isNotBlank() }
        ?: native?.takeIf { it.isNotBlank() }
        ?: ""
}

@Serializable
data class AnvCoverImage(
    val large: String? = null,
    val extraLarge: String? = null,
)

@Serializable
data class AnvStudios(
    val nodes: List<AnvStudioNode> = emptyList(),
)

@Serializable
data class AnvStudioNode(
    val name: String = "",
)

@Serializable
data class AnvStreamingEpisode(
    val title: String? = null,
    val thumbnail: String? = null,
    val url: String? = null,
    val filler: Boolean = false,
)

@Serializable
data class EpisodeApiRequest(
    val anilistId: Long,
    val malId: Long? = null,
    val episode: Int,
)

@Serializable
data class EpisodeApiResponse(
    val status: String = "",
    val variants: List<EpisodeVariant> = emptyList(),
)

@Serializable
data class EpisodeVariant(
    val id: String = "",
    val label: String = "",
    val sources: List<EpisodeSource> = emptyList(),
)

@Serializable
data class EpisodeSource(
    val id: String = "",
    val label: String = "",
    val url: String = "",
    val type: String = "",
    val tracks: List<EpisodeTrack> = emptyList(),
)

@Serializable
data class EpisodeTrack(
    val id: String = "",
    val src: String = "",
    val type: String = "",
    val label: String = "",
    val language: String = "",
    val default: Boolean = false,
)
