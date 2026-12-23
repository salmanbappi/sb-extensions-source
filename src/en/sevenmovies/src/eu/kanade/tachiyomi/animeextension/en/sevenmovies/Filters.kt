package eu.kanade.tachiyomi.animeextension.en.sevenmovies

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object Filters {

    open class UriPartFilter(
        displayName: String,
        val param: String,
        private val vals: Array<Pair<String, String>>,
        defaultIndex: Int = 0,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray(), defaultIndex) {
        fun toUriPart(): String = vals[state].second
    }

    class TypeFilter :
        UriPartFilter(
            "Type",
            "type",
            arrayOf(
                "Movies" to "movie",
                "TV Shows" to "tv",
            ),
        )

    class SortFilter :
        UriPartFilter(
            "Sort",
            "sort",
            arrayOf(
                "Most Popular" to "popular",
                "Highest Rated" to "rated",
                "Newest" to "newest",
                "Oldest" to "oldest",
                "Hidden Gems" to "gems",
            ),
        )

    class GenreFilter :
        UriPartFilter(
            "Genre",
            "genre",
            arrayOf(
                "All" to "",
                "Action" to "28",
                "Adventure" to "12",
                "Animation" to "16",
                "Comedy" to "35",
                "Crime" to "80",
                "Documentary" to "99",
                "Drama" to "18",
                "Family" to "10751",
                "Fantasy" to "14",
                "History" to "36",
                "Horror" to "27",
                "Music" to "10402",
                "Mystery" to "9648",
                "Romance" to "10749",
                "Science Fiction" to "878",
                "Thriller" to "53",
                "War" to "10752",
                "Western" to "37",
            ),
        )

    fun getFilterList(): AnimeFilterList = AnimeFilterList(
        TypeFilter(),
        SortFilter(),
        GenreFilter(),
    )
}
