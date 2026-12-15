package eu.kanade.tachiyomi.animeextension.bn.mangolivetv

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Source
abstract class MangoLiveTV :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val apiUrl = "http://tv.mango.com.bd/tv-server"

    override suspend fun getPopularAnime(page: Int): AnimesPage = getSearchAnime(page, "", getFilterList())

    override suspend fun getLatestUpdates(page: Int): AnimesPage = AnimesPage(emptyList(), false)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val jsonString = client.newCall(GET(apiUrl, headers)).execute().use { it.body.string() }
        val json = JSONObject(jsonString)

        val categoryFilter = filters.find { it is CategoryFilter } as? CategoryFilter
        val selectedCategory = categoryFilter?.let { it.values[it.state] } ?: "ALL"

        val animeList = mutableListOf<SAnime>()

        json.keys().forEach { categoryName ->
            if (selectedCategory == "ALL" || selectedCategory.equals(categoryName, ignoreCase = true)) {
                val channels = json.getJSONArray(categoryName)
                for (i in 0 until channels.length()) {
                    val channel = channels.getJSONObject(i)
                    val name = channel.optString("channel_name")
                    val url = channel.optString("url")
                    val image = channel.optString("image")

                    if (name.contains(query, ignoreCase = true)) {
                        animeList.add(
                            SAnime.create().apply {
                                this.title = name
                                this.url = url
                                this.thumbnail_url = image
                                this.genre = categoryName
                                this.initialized = true
                            },
                        )
                    }
                }
            }
        }

        return@withContext AnimesPage(animeList.distinctBy { it.url }, false)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val updatedAnime = if (fetchDetails) {
            SAnime.create().apply {
                url = anime.url
                title = anime.title
                thumbnail_url = anime.thumbnail_url
                genre = anime.genre
                status = SAnime.UNKNOWN
                description = "Live Stream: ${anime.title}"
            }
        } else {
            anime
        }
        val updatedEpisodes = if (fetchEpisodes) {
            listOf(
                SEpisode.create().apply {
                    name = anime.title
                    url = anime.url
                    episode_number = 1F
                },
            )
        } else {
            episodes
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = "Live Stream", hosterUrl = episode.url),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = listOf(
        Video(videoUrl = hoster.hosterUrl, videoTitle = "Live Stream"),
    )

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(CategoryFilter())

    override fun setupPreferenceScreen(screen: PreferenceScreen) {}

    private class CategoryFilter :
        AnimeFilter.Select<String>(
            "Category",
            arrayOf("ALL", "Top Picks", "News", "Sports", "Prime Play", "Sportzfy", "Religion", "Movie", "Kids", "Ent", "Music", "Info", "International"),
        )
}
