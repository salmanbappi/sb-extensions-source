package eu.kanade.tachiyomi.animeextension.en.anv

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object AnvFilters {

    open class SelectFilter(
        displayName: String,
        val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun selected(): String? = vals[state].second.takeIf { it.isNotEmpty() }
    }

    class GenreFilter : SelectFilter("Genre", GENRES)
    class YearFilter : SelectFilter("Year", YEARS)
    class SeasonFilter : SelectFilter("Season", SEASONS)
    class FormatFilter : SelectFilter("Format", FORMATS)
    class StatusFilter : SelectFilter("Airing Status", STATUSES)
    class SortFilter : SelectFilter("Sort", SORTS)

    data class FilterValues(
        val genre: String? = null,
        val year: Int? = null,
        val season: String? = null,
        val format: String? = null,
        val status: String? = null,
        val sort: String? = null,
    ) {
        fun hasAnyFilter(): Boolean =
            genre != null || year != null || season != null || format != null || status != null
    }

    fun getFilterList(): AnimeFilterList = AnimeFilterList(
        GenreFilter(),
        YearFilter(),
        SeasonFilter(),
        FormatFilter(),
        StatusFilter(),
        SortFilter(),
    )

    fun extract(filters: AnimeFilterList): FilterValues {
        var genre: String? = null
        var year: Int? = null
        var season: String? = null
        var format: String? = null
        var status: String? = null
        var sort: String? = null

        filters.forEach { filter ->
            when (filter) {
                is GenreFilter -> genre = filter.selected()
                is YearFilter -> year = filter.selected()?.toIntOrNull()
                is SeasonFilter -> season = filter.selected()
                is FormatFilter -> format = filter.selected()
                is StatusFilter -> status = filter.selected()
                is SortFilter -> sort = filter.selected()
                else -> Unit
            }
        }

        return FilterValues(
            genre = genre,
            year = year,
            season = season,
            format = format,
            status = status,
            sort = sort,
        )
    }

    private val GENRES = arrayOf(
        Pair("Any", ""),
        Pair("Action", "Action"),
        Pair("Action & Adventure", "Action & Adventure"),
        Pair("Adventure", "Adventure"),
        Pair("Animation", "Animation"),
        Pair("Avant Garde", "Avant Garde"),
        Pair("Award Winning", "Award Winning"),
        Pair("Boys Love", "Boys Love"),
        Pair("Cars", "Cars"),
        Pair("Comedy", "Comedy"),
        Pair("Dementia", "Dementia"),
        Pair("Demons", "Demons"),
        Pair("Drama", "Drama"),
        Pair("Ecchi", "Ecchi"),
        Pair("Erotica", "Erotica"),
        Pair("Fantasy", "Fantasy"),
        Pair("Game", "Game"),
        Pair("Girls Love", "Girls Love"),
        Pair("Gourmet", "Gourmet"),
        Pair("Harem", "Harem"),
        Pair("Hentai", "Hentai"),
        Pair("Historical", "Historical"),
        Pair("Horror", "Horror"),
        Pair("Isekai", "Isekai"),
        Pair("Josei", "Josei"),
        Pair("Kids", "Kids"),
        Pair("Magic", "Magic"),
        Pair("Mahou Shoujo", "Mahou Shoujo"),
        Pair("Martial Arts", "Martial Arts"),
        Pair("Mecha", "Mecha"),
        Pair("Military", "Military"),
        Pair("Music", "Music"),
        Pair("Mystery", "Mystery"),
        Pair("Parody", "Parody"),
        Pair("Police", "Police"),
        Pair("Psychological", "Psychological"),
        Pair("Romance", "Romance"),
        Pair("Samurai", "Samurai"),
        Pair("School", "School"),
        Pair("Sci-Fi", "Sci-Fi"),
        Pair("Sci-Fi & Fantasy", "Sci-Fi & Fantasy"),
        Pair("Seinen", "Seinen"),
        Pair("Shoujo", "Shoujo"),
        Pair("Shoujo Ai", "Shoujo Ai"),
        Pair("Shounen", "Shounen"),
        Pair("Shounen Ai", "Shounen Ai"),
        Pair("Slice of Life", "Slice of Life"),
        Pair("Space", "Space"),
        Pair("Sports", "Sports"),
        Pair("Super Power", "Super Power"),
        Pair("Supernatural", "Supernatural"),
        Pair("Suspense", "Suspense"),
        Pair("Thriller", "Thriller"),
        Pair("Vampire", "Vampire"),
    )

    private val YEARS = arrayOf(Pair("Any", "")) + (2026 downTo 1970).map {
        Pair(it.toString(), it.toString())
    }.toTypedArray()

    private val SEASONS = arrayOf(
        Pair("Any", ""),
        Pair("Winter", "WINTER"),
        Pair("Spring", "SPRING"),
        Pair("Summer", "SUMMER"),
        Pair("Fall", "FALL"),
    )

    private val FORMATS = arrayOf(
        Pair("Any", ""),
        Pair("TV", "TV"),
        Pair("TV Short", "TV_SHORT"),
        Pair("Movie", "MOVIE"),
        Pair("Special", "SPECIAL"),
        Pair("OVA", "OVA"),
        Pair("ONA", "ONA"),
        Pair("Music", "MUSIC"),
    )

    private val STATUSES = arrayOf(
        Pair("Any", ""),
        Pair("Finished", "FINISHED"),
        Pair("Releasing", "RELEASING"),
        Pair("Upcoming", "NOT_YET_RELEASED"),
        Pair("Cancelled", "CANCELLED"),
        Pair("Hiatus", "HIATUS"),
    )

    private val SORTS = arrayOf(
        Pair("Popularity", "POPULARITY_DESC"),
        Pair("Trending", "TRENDING_DESC"),
        Pair("Score", "SCORE_DESC"),
        Pair("Newest", "START_DATE_DESC"),
        Pair("Recently Updated", "UPDATED_AT_DESC"),
    )
}
