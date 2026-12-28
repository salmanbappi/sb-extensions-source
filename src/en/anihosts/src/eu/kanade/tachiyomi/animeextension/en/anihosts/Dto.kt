package eu.kanade.tachiyomi.animeextension.en.anihosts

import kotlinx.serialization.Serializable

@Serializable
data class FeedResponseDto(
    val items: List<FeedItemDto> = emptyList(),
    val pageInfo: PageInfoDto? = null,
)

@Serializable
data class PageInfoDto(
    val hasNextPage: Boolean = false,
)

@Serializable
data class FeedItemDto(
    val id: String? = null,
    val slug: String? = null,
    val title: String? = null,
    val japaneseTitle: String? = null,
    val image: String? = null,
    val poster: String? = null,
    val bannerImage: String? = null,
    val banner: String? = null,
    val type: String? = null,
    val status: String? = null,
    val totalEpisodes: Int? = null,
    val subCount: Int? = null,
    val score: Double? = null,
)

@Serializable
data class SeasonResponseDto(
    val ok: Boolean = false,
    val slug: String? = null,
    val info: AnimeInfoDto? = null,
    val episodes: List<EpisodeDto> = emptyList(),
    val activeSeason: Int? = null,
)

@Serializable
data class AnimeInfoDto(
    val id: String? = null,
    val slug: String? = null,
    val title: String? = null,
    val japaneseTitle: String? = null,
    val image: String? = null,
    val bannerImage: String? = null,
    val bannerFallback: String? = null,
    val type: String? = null,
    val status: String? = null,
    val totalEpisodes: Int? = null,
    val subCount: Int? = null,
    val anilistId: Int? = null,
    val malId: Int? = null,
    val description: String? = null,
    val synopsis: String? = null,
    val genres: List<String> = emptyList(),
    val score: Double? = null,
    val premiered: String? = null,
    val year: Int? = null,
    val seasons: List<SeasonItemDto> = emptyList(),
)

@Serializable
data class SeasonItemDto(
    val id: Int? = null,
    val season: String? = null,
    val title: String? = null,
    val episodes: Int? = null,
)

@Serializable
data class EpisodeDto(
    val number: Double? = null,
    val slug: String? = null,
    val title: String? = null,
    val thumbnail: String? = null,
    val ids: String? = null,
    val sub: Boolean? = null,
    val dub: Boolean? = null,
)

@Serializable
data class SubtitleMetaDto(
    val tracks: List<SubtitleTrackDto> = emptyList(),
    val chapters: ChaptersDto? = null,
)

@Serializable
data class SubtitleTrackDto(
    val label: String? = null,
    val language: String? = null,
    val role: String? = null,
    val default: Boolean = false,
    val format: String? = null,
    val url: String? = null,
    val files: SubtitleFilesDto? = null,
)

@Serializable
data class SubtitleFilesDto(
    val ass: String? = null,
    val srt: String? = null,
    val vtt: String? = null,
)

@Serializable
data class ChaptersDto(
    val intro: ChapterRangeDto? = null,
    val outro: ChapterRangeDto? = null,
)

@Serializable
data class ChapterRangeDto(
    val start: Double? = null,
    val end: Double? = null,
    val title: String? = null,
)

@Serializable
data class StreamRefDto(
    val owner: String = "",
    val episode: String = "",
    val audioKind: String = "",
    val audioLabel: String = "",
    val streamUrl: String = "",
)
