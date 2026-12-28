package eu.kanade.tachiyomi.animeextension.en.anihosts

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

open class UriPartFilter(
    displayName: String,
    private val vals: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart(): String = vals[state].second
}

class SortFilter :
    UriPartFilter(
        "Sort by",
        arrayOf(
            "Popular" to "POPULARITY_DESC",
            "Trending" to "TRENDING_DESC",
            "Top rated" to "SCORE_DESC",
            "New releases" to "UPDATED_AT_DESC",
        ),
    )

class FormatFilter :
    UriPartFilter(
        "Format",
        arrayOf(
            "Any" to "",
            "TV" to "TV",
            "TV Short" to "TV_SHORT",
            "Movie" to "MOVIE",
            "OVA" to "OVA",
            "ONA" to "ONA",
            "Special" to "SPECIAL",
        ),
    )

class StatusFilter :
    UriPartFilter(
        "Status",
        arrayOf(
            "Any" to "",
            "Releasing" to "RELEASING",
            "Finished" to "FINISHED",
            "Upcoming" to "NOT_YET_RELEASED",
            "Cancelled" to "CANCELLED",
        ),
    )

class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf(
            "Any" to "",
            "Action" to "Action",
            "Adventure" to "Adventure",
            "Comedy" to "Comedy",
            "Drama" to "Drama",
            "Ecchi" to "Ecchi",
            "Fantasy" to "Fantasy",
            "Horror" to "Horror",
            "Mecha" to "Mecha",
            "Music" to "Music",
            "Mystery" to "Mystery",
            "Psychological" to "Psychological",
            "Romance" to "Romance",
            "Sci-Fi" to "Sci-Fi",
            "Slice of Life" to "Slice of Life",
            "Sports" to "Sports",
            "Supernatural" to "Supernatural",
            "Thriller" to "Thriller",
        ),
    )

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("Text search combines with the filters below"),
    SortFilter(),
    FormatFilter(),
    StatusFilter(),
    GenreFilter(),
)
