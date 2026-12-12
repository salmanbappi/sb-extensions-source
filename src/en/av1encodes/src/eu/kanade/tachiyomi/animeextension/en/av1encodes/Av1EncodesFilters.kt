package eu.kanade.tachiyomi.animeextension.en.av1encodes

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

internal val SORT_VALUES = arrayOf("", "a-z", "z-a")
internal val TYPE_VALUES = arrayOf("", "sub", "dual")
internal val GENRE_OPTIONS = listOf(
    "Action" to "action",
    "Adventure" to "adventure",
    "Comedy" to "comedy",
    "Crime" to "crime",
    "Drama" to "drama",
    "Ecchi" to "ecchi",
    "Fantasy" to "fantasy",
    "Hentai" to "hentai",
    "Horror" to "horror",
    "Isekai" to "isekai",
    "Mahou Shoujo" to "mahou shoujo",
    "Mecha" to "mecha",
    "Music" to "music",
    "Mystery" to "mystery",
    "Psychological" to "psychological",
    "Romance" to "romance",
    "Romantic" to "romantic",
    "Sci-Fi" to "sci-fi",
    "Slice of Life" to "slice of life",
    "Sports" to "sports",
    "Supernatural" to "supernatural",
    "Thriller" to "thriller",
)

internal class SortFilter :
    AnimeFilter.Select<String>(
        "Sort By",
        arrayOf("Recently Added", "A–Z", "Z–A"),
    )

internal class TypeFilter :
    AnimeFilter.Select<String>(
        "Airing Audio (overrides Browse filters)",
        arrayOf("All", "Sub only (Airing)", "Dual audio (Airing)"),
    )

internal class GenreCheckBox(name: String, val value: String) : AnimeFilter.CheckBox(name)

internal class GenreFilter :
    AnimeFilter.Group<GenreCheckBox>(
        "Genres",
        GENRE_OPTIONS.map { (label, value) -> GenreCheckBox(label, value) },
    )

internal class YearFromFilter : AnimeFilter.Text("Year From (e.g. 2020)")

internal class YearToFilter : AnimeFilter.Text("Year To (e.g. 2026)")
