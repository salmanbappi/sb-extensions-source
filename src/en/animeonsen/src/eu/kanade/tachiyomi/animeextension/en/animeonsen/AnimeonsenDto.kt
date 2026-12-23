package eu.kanade.tachiyomi.animeextension.en.animeonsen

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AoContentIndexResponse(
    val cursor: AoCursor? = null,
    val content: List<AoContentItem> = emptyList(),
)

@Serializable
data class AoCursor(
    val next: Boolean = false,
)

@Serializable
data class AoContentItem(
    @SerialName("content_id") val contentId: String = "",
    @SerialName("content_title") val contentTitle: String = "",
    @SerialName("content_title_en") val contentTitleEn: String = "",
    @SerialName("total_episodes") val totalEpisodes: Int = 0,
    @SerialName("date_added") val dateAdded: Long = 0L,
)

@Serializable
data class AoExtensiveResponse(
    @SerialName("content_id") val contentId: String = "",
    @SerialName("content_title") val contentTitle: String = "",
    @SerialName("content_title_en") val contentTitleEn: String = "",
    @SerialName("is_movie") val isMovie: Boolean = false,
    @SerialName("total_episodes") val totalEpisodes: Int = 0,
    @SerialName("mal_data") val malData: AoMalData? = null,
)

@Serializable
data class AoMalData(
    val synopsis: String? = null,
    val status: String? = null,
    val genres: List<AoMalNamed>? = null,
    val studios: List<AoMalNamed>? = null,
)

@Serializable
data class AoMalNamed(
    val name: String = "",
)

@Serializable
data class AoEpisodeInfo(
    @SerialName("contentTitle_episode_en") val titleEn: String? = null,
    @SerialName("contentTitle_episode_jp") val titleJp: String? = null,
)

@Serializable
data class AoVideoResponse(
    val uri: AoVideoUri? = null,
)

@Serializable
data class AoVideoUri(
    val stream: String = "",
    val subtitles: Map<String, String> = emptyMap(),
)

@Serializable
data class AoSearchRequest(
    val q: String = "",
    val limit: Int = 20,
    val offset: Int = 0,
)

@Serializable
data class AoSearchResponse(
    val hits: List<AoContentItem> = emptyList(),
    val estimatedTotalHits: Int = 0,
)
