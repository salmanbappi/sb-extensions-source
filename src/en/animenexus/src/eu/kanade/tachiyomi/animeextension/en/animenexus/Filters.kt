package eu.kanade.tachiyomi.animeextension.en.animenexus

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

internal fun getFilterList(): AnimeFilterList = AnimeFilterList(
    AnimeFilter.Header("Filters apply when search text is empty."),
    SortFilter(),
    PeriodFilter(),
    AudioFilter(),
)

internal class SortFilter :
    AnimeFilter.Select<String>(
        "Sort",
        SORT_OPTIONS.map { it.first }.toTypedArray(),
        default = 0,
    ) {
    fun toQueryValue(): String = SORT_OPTIONS[state].second
}

internal class PeriodFilter :
    AnimeFilter.Select<String>(
        "Period (for Popular)",
        PERIOD_OPTIONS.map { it.first }.toTypedArray(),
        default = 3,
    ) {
    fun toQueryValue(): String = PERIOD_OPTIONS[state].second
}

internal class AudioFilter :
    AnimeFilter.Select<String>(
        "Audio (for Latest)",
        AUDIO_OPTIONS.map { it.first }.toTypedArray(),
        default = 0,
    ) {
    fun toQueryValue(): String = AUDIO_OPTIONS[state].second
}

internal val SORT_OPTIONS = arrayOf(
    "Popular" to "popular",
    "Trending" to "trending",
    "Top Rated" to "rated",
    "Most Lists" to "lists",
    "Recently Added" to "recent",
)

internal val PERIOD_OPTIONS = arrayOf(
    "Today" to "day",
    "This Week" to "week",
    "This Month" to "month",
    "All Time" to "all",
)

internal val AUDIO_OPTIONS = arrayOf(
    "All" to "all",
    "Sub" to "sub",
    "Dub" to "dub",
)
