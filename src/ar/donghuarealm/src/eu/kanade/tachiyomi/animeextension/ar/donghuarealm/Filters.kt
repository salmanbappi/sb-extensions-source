package eu.kanade.tachiyomi.animeextension.ar.donghuarealm

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

open class SelectFilter(
    displayName: String,
    val vals: Array<Pair<String, String>>,
    state: Int = 0,
) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray(), state) {
    fun toUriPart() = vals[state].second
}

class TypeFilter :
    SelectFilter(
        displayName = "النوع / Type",
        vals = arrayOf(
            "الكل / All" to "all",
            "مسلسلات / Series" to "series",
            "أفلام / Movies" to "movie",
        ),
    )

class GenreFilter :
    SelectFilter(
        displayName = "التصنيف / Genre",
        vals = arrayOf(
            "الكل / All" to "",
            "أكشن / Action" to "action",
            "استراتيجي / Strategy" to "strategy",
            "تاريخي / History" to "history",
            "تشيهوان / Qihuan" to "qihuan",
            "خيال / Fantasy" to "fantasy",
            "خيال علمي / Sci-Fi" to "sci-fi",
            "دراما / Drama" to "drama",
            "رعب / Horror" to "horror",
            "رومانسي / Romance" to "romance",
            "سياسي / Politics" to "politics",
            "شوانهوان / Xuanhuan" to "xuanhuan",
            "شيانشيا / Xianxia" to "xianxia",
            "غموض / Mystery" to "mystery",
            "كوميدي / Comedy" to "comedy",
            "مغامرة / Adventure" to "adventure",
            "ووشيا / Wuxia" to "wuxia",
        ),
    )
