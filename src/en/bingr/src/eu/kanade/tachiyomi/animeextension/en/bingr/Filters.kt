package eu.kanade.tachiyomi.animeextension.en.bingr

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

object Filters {
    open class UriPartFilter(
        displayName: String,
        val parameter: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    class SortFilter :
        UriPartFilter(
            "Sort By",
            "sort",
            arrayOf(
                "Trending" to "TRENDING_DESC",
                "Popularity" to "POPULARITY_DESC",
                "Score" to "SCORE_DESC",
                "Favourites" to "FAVOURITES_DESC",
                "Release Date" to "START_DATE_DESC",
            ),
        )

    class FormatFilter :
        UriPartFilter(
            "Format",
            "format",
            arrayOf(
                "All" to "",
                "TV Series" to "TV",
                "TV Short" to "TV_SHORT",
                "Movie" to "MOVIE",
                "Special" to "SPECIAL",
                "OVA" to "OVA",
                "ONA" to "ONA",
                "Music" to "MUSIC",
            ),
        )

    class StatusFilter :
        UriPartFilter(
            "Status",
            "status",
            arrayOf(
                "All" to "",
                "Finished" to "FINISHED",
                "Releasing" to "RELEASING",
                "Not Yet Released" to "NOT_YET_RELEASED",
                "Cancelled" to "CANCELLED",
                "Hiatus" to "HIATUS",
            ),
        )

    class SeasonFilter :
        UriPartFilter(
            "Season",
            "season",
            arrayOf(
                "All" to "",
                "Winter" to "WINTER",
                "Spring" to "SPRING",
                "Summer" to "SUMMER",
                "Fall" to "FALL",
            ),
        )

    class GenreFilter :
        UriPartFilter(
            "Genre",
            "genre",
            arrayOf(
                "All" to "",
                "Action" to "Action",
                "Adventure" to "Adventure",
                "Comedy" to "Comedy",
                "Drama" to "Drama",
                "Fantasy" to "Fantasy",
                "Horror" to "Horror",
                "Mahou Shoujo" to "Mahou Shoujo",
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

    class MediaTypeFilter :
        UriPartFilter(
            "Type",
            "type",
            arrayOf(
                "All" to "multi",
                "Movies" to "movie",
                "TV Series" to "tv",
            ),
        )

    class MediaSortFilter :
        UriPartFilter(
            "Sort By",
            "sort",
            arrayOf(
                "Popularity" to "popularity.desc",
                "Top Rated" to "vote_average.desc",
                "Release Date" to "primary_release_date.desc",
                "Revenue" to "revenue.desc",
            ),
        )

    class MediaGenreFilter :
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
                "Sci-Fi" to "878",
                "Thriller" to "53",
                "War" to "10752",
                "Western" to "37",
            ),
        )
}
