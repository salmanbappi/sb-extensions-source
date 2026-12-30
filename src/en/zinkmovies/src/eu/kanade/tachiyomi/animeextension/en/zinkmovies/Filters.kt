package eu.kanade.tachiyomi.animeextension.en.zinkmovies

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

object Filters {
    open class UriPartFilter(
        displayName: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
        fun isDefault() = state == 0
    }

    class CategoryFilter :
        UriPartFilter(
            "Category / Genre",
            arrayOf(
                Pair("All", ""),
                Pair("Trending", "category/trending-movies"),
                Pair("Movies", "category/movies"),
                Pair("Netflix", "category/netflix"),
                Pair("Amazon Prime Video", "category/amzn-prime-video"),
                Pair("Disney+", "category/disney"),
                Pair("Hollywood", "category/hollywood"),
                Pair("Bollywood", "category/bollywood"),
                Pair("South Indian", "category/south"),
                Pair("Dual Audio", "category/dual-audio"),
                Pair("Hindi Dubbed", "category/hindi-dubbed"),
                Pair("Korean (K-Drama)", "category/k-drama"),
                Pair("Web Series", "category/web"),
                Pair("Anime", "category/anime"),
                Pair("Animation", "category/animation"),
                Pair("4K Ultra HD", "category/2160p-4k"),
                Pair("Action", "category/action"),
                Pair("Adventure", "category/adventure"),
                Pair("Comedy", "category/comedy"),
                Pair("Crime", "category/crime"),
                Pair("Documentary", "category/documentary"),
                Pair("Drama", "category/drama"),
                Pair("Family", "category/family"),
                Pair("Fantasy", "category/fantasy"),
                Pair("Horror", "category/horror"),
                Pair("Mystery", "category/mystery"),
                Pair("Romance", "category/romance"),
                Pair("Sci-Fi", "category/sci-fi"),
                Pair("Science Fiction", "category/science-fiction"),
                Pair("Thriller", "category/triller"),
                Pair("War", "category/war"),
                Pair("Punjabi", "category/punjabi"),
                Pair("Bengali", "category/bengali"),
                Pair("18+", "category/18"),
            ),
        )
}
