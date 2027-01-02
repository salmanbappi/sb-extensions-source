package eu.kanade.tachiyomi.animeextension.en.animotvslash

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

object Filters {

    class OrderFilter :
        UriPartFilter(
            "Sort By",
            arrayOf(
                Pair("Release Date", "added"),
                Pair("Most Viewed", "popular"),
                Pair("Name", "title"),
                Pair("IMDb", "imdb"),
                Pair("Latest", "latest"),
            ),
        )

    class TypeFilter :
        UriPartFilter(
            "Type",
            arrayOf(
                Pair("All", ""),
                Pair("Movie", "post"),
                Pair("Series", "series"),
            ),
        )

    class StatusFilter :
        UriPartFilter(
            "Status",
            arrayOf(
                Pair("All", ""),
                Pair("Ongoing", "ongoing"),
                Pair("Completed", "completed"),
                Pair("Dropped", "dropped"),
            ),
        )

    class QualityFilter :
        UriPartFilter(
            "Quality",
            arrayOf(
                Pair("All", ""),
                Pair("1080p", "1080p"),
                Pair("4K", "4k"),
                Pair("BD", "bd"),
                Pair("Camrip", "camrip"),
                Pair("HD", "hd"),
                Pair("HDTS", "hdts"),
                Pair("WEB-DL", "web-dl"),
            ),
        )

    class YearFilter :
        UriPartFilter(
            "Release Year",
            YEARS,
        ) {
        companion object {
            private val YEARS = buildList {
                add(Pair("All", ""))
                add(Pair("2028", "2028"))
                addAll((2026 downTo 1929).map { Pair(it.toString(), it.toString()) })
                add(Pair("1926", "1926"))
                add(Pair("1925", "1925"))
            }.toTypedArray()
        }
    }

    class CountryFilter :
        UriPartFilter(
            "Country",
            COUNTRIES,
        ) {
        companion object {
            private val COUNTRIES = arrayOf(
                Pair("All", ""),
                Pair("AE", "ae"),
                Pair("Albania", "albania"),
                Pair("AR", "ar"),
                Pair("Argentina", "argentina"),
                Pair("Armenia", "armenia"),
                Pair("AT", "at"),
                Pair("AU", "au"),
                Pair("Australia", "australia"),
                Pair("Austria", "austria"),
                Pair("Bangladesh", "bangladesh"),
                Pair("BE", "be"),
                Pair("Belgium", "belgium"),
                Pair("Belize", "belize"),
                Pair("BR", "br"),
                Pair("Brazil", "brazil"),
                Pair("Bulgaria", "bulgaria"),
                Pair("CA", "ca"),
                Pair("Canada", "canada"),
                Pair("Chile", "chile"),
                Pair("China", "china"),
                Pair("CN", "cn"),
                Pair("Colombia", "colombia"),
                Pair("Croatia", "croatia"),
                Pair("Cuba", "cuba"),
                Pair("CY", "cy"),
                Pair("Cyprus", "cyprus"),
                Pair("Czech Republic", "czech-republic"),
                Pair("Czechoslovakia", "czechoslovakia"),
                Pair("DE", "de"),
                Pair("Denmark", "denmark"),
                Pair("Dominican Republic", "dominican-republic"),
                Pair("Egypt", "egypt"),
                Pair("El Salvador", "el-salvador"),
                Pair("ES", "es"),
                Pair("FI", "fi"),
                Pair("Finland", "finland"),
                Pair("FR", "fr"),
                Pair("France", "france"),
                Pair("GB", "gb"),
                Pair("Germany", "germany"),
                Pair("GR", "gr"),
                Pair("Greece", "greece"),
                Pair("Greenland", "greenland"),
                Pair("HK", "hk"),
                Pair("Hong Kong", "hong-kong"),
                Pair("Hong Kong SAR China", "hong-kong-sar-china"),
                Pair("HU", "hu"),
                Pair("Hungary", "hungary"),
                Pair("Iceland", "iceland"),
                Pair("IE", "ie"),
                Pair("IL", "il"),
                Pair("India", "india"),
                Pair("Indonesia", "indonesia"),
                Pair("Ireland", "ireland"),
                Pair("IS", "is"),
                Pair("Israel", "israel"),
                Pair("IT", "it"),
                Pair("Italy", "italy"),
                Pair("Japan", "japan"),
                Pair("JP", "jp"),
                Pair("Kazakhstan", "kazakhstan"),
                Pair("Kenya", "kenya"),
                Pair("KR", "kr"),
                Pair("Latvia", "latvia"),
                Pair("Liberia", "liberia"),
                Pair("Liechtenstein", "liechtenstein"),
                Pair("Lithuania", "lithuania"),
                Pair("Luxembourg", "luxembourg"),
                Pair("Macedonia", "macedonia"),
                Pair("Malaysia", "malaysia"),
                Pair("Malta", "malta"),
                Pair("Mexico", "mexico"),
                Pair("Monaco", "monaco"),
                Pair("Morocco", "morocco"),
                Pair("Netherlands", "netherlands"),
                Pair("New Zealand", "new-zealand"),
                Pair("Nigeria", "nigeria"),
                Pair("NL", "nl"),
                Pair("NO", "no"),
                Pair("Norway", "norway"),
                Pair("Pakistan", "pakistan"),
                Pair("Philippines", "philippines"),
                Pair("PL", "pl"),
                Pair("Poland", "poland"),
                Pair("Portugal", "portugal"),
                Pair("Qatar", "qatar"),
                Pair("Romania", "romania"),
                Pair("Russia", "russia"),
                Pair("Saudi Arabia", "saudi-arabia"),
                Pair("SE", "se"),
                Pair("Serbia", "serbia"),
                Pair("Singapore", "singapore"),
                Pair("Slovakia", "slovakia"),
                Pair("South Africa", "south-africa"),
                Pair("South Korea", "south-korea"),
                Pair("Soviet Union", "soviet-union"),
                Pair("Spain", "spain"),
                Pair("Sweden", "sweden"),
                Pair("Switzerland", "switzerland"),
                Pair("Thailand", "thailand"),
            )
        }
    }

    class GenreCheckBox(name: String, val id: String) : AnimeFilter.CheckBox(name, false)

    class GenreFilter :
        AnimeFilter.Group<AnimeFilter.CheckBox>(
            "Genres",
            GENRES.map { GenreCheckBox(it.first, it.second) },
        ) {
        fun selectedGenres(): List<String> = state.filter { it.state }.map { (it as GenreCheckBox).id }

        companion object {
            private val GENRES = listOf(
                Pair("Action", "action"),
                Pair("Action & Adventure", "action-adventure"),
                Pair("Adventure", "adventure"),
                Pair("Animation", "animation"),
                Pair("Comedy", "comedy"),
                Pair("Crime", "crime"),
                Pair("Documentary", "documentary"),
                Pair("Drama", "drama"),
                Pair("Family", "family"),
                Pair("Fantasy", "fantasy"),
                Pair("History", "history"),
                Pair("Horror", "horror"),
                Pair("Kids", "kids"),
                Pair("Music", "music"),
                Pair("Mystery", "mystery"),
                Pair("Reality", "reality"),
                Pair("Romance", "romance"),
                Pair("Sci-Fi & Fantasy", "sci-fi-fantasy"),
                Pair("Science Fiction", "science-fiction"),
                Pair("Soap", "soap"),
                Pair("Talk", "talk"),
                Pair("Thriller", "thriller"),
                Pair("TV Movie", "tv-movie"),
                Pair("War", "war"),
                Pair("War & Politics", "war-politics"),
                Pair("Western", "western"),
            )
        }
    }

    open class UriPartFilter(
        displayName: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(
        displayName,
        vals.map { it.first }.toTypedArray(),
    ) {
        fun toUriPart() = vals[state].second
        fun isDefault() = state == 0
    }
}
