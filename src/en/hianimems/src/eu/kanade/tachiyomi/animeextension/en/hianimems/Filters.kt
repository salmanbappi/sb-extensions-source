package eu.kanade.tachiyomi.animeextension.en.hianimems

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

object Filters {
    open class UriPartFilter(
        displayName: String,
        val queryParam: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private class CheckBoxVal(name: String) : AnimeFilter.CheckBox(name, false)

    open class CheckBoxFilterList(
        displayName: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Group<AnimeFilter.CheckBox>(
        displayName,
        vals.map { CheckBoxVal(it.first) },
    ) {
        fun getSelectedValues(): List<String> = state.mapIndexedNotNull { index, checkbox ->
            vals[index].second.takeIf { checkbox.state }
        }
    }

    class SortFilter :
        UriPartFilter(
            "Sort",
            "sort",
            arrayOf(
                Pair("Just added", "latest"),
                Pair("New to old", "release"),
                Pair("Old to new", "release_asc"),
                Pair("Best rated", "rating"),
                Pair("Most popular", "popularity"),
                Pair("Title A-Z", "title"),
            ),
        )

    class TypeFilter :
        UriPartFilter(
            "Type",
            "type",
            arrayOf(
                Pair("Any type", ""),
                Pair("TV series", "TV"),
                Pair("Movie", "MOVIE"),
                Pair("OVA", "OVA"),
                Pair("ONA", "ONA"),
                Pair("Special", "SPECIAL"),
                Pair("Music", "MUSIC"),
            ),
        )

    class StatusFilter :
        UriPartFilter(
            "Status",
            "status",
            arrayOf(
                Pair("Any status", ""),
                Pair("Airing now", "RELEASING"),
                Pair("Finished", "FINISHED"),
                Pair("Not aired yet", "NOT_YET_RELEASED"),
                Pair("Cancelled", "CANCELLED"),
            ),
        )

    class SeasonFilter :
        UriPartFilter(
            "Season",
            "season",
            arrayOf(
                Pair("Any season", ""),
                Pair("Winter", "WINTER"),
                Pair("Spring", "SPRING"),
                Pair("Summer", "SUMMER"),
                Pair("Fall", "FALL"),
            ),
        )

    class YearFilter :
        UriPartFilter(
            "Year",
            "year",
            (listOf(Pair("Any year", "")) + (2027 downTo 1970).map { Pair(it.toString(), it.toString()) }).toTypedArray(),
        )

    class ScoreFilter :
        UriPartFilter(
            "Score",
            "score",
            arrayOf(
                Pair("Any score", ""),
                Pair("9 and up", "9"),
                Pair("8 and up", "8"),
                Pair("7 and up", "7"),
                Pair("6 and up", "6"),
                Pair("5 and up", "5"),
            ),
        )

    class LanguageFilter :
        UriPartFilter(
            "Language",
            "language",
            arrayOf(
                Pair("Sub or dub", ""),
                Pair("English dub", "dub"),
                Pair("Subtitled", "sub"),
            ),
        )

    class AgeFilter :
        UriPartFilter(
            "Age rating",
            "age",
            arrayOf(
                Pair("Any rating", ""),
                Pair("G, all ages", "g"),
                Pair("Up to PG", "pg"),
                Pair("Up to PG-13", "pg13"),
                Pair("Up to R, 17+", "r"),
            ),
        )

    class GenreFilter :
        CheckBoxFilterList(
            "Genres",
            arrayOf(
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
                Pair("Fantasy", "Fantasy"),
                Pair("Game", "Game"),
                Pair("Girls Love", "Girls Love"),
                Pair("Gourmet", "Gourmet"),
                Pair("Harem", "Harem"),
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
                Pair("Performing Arts", "Performing Arts"),
                Pair("Police", "Police"),
                Pair("Psychological", "Psychological"),
                Pair("Racing", "Racing"),
                Pair("Romance", "Romance"),
                Pair("Samurai", "Samurai"),
                Pair("School", "School"),
                Pair("Sci Fi", "Sci Fi"),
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
            ),
        )
}
