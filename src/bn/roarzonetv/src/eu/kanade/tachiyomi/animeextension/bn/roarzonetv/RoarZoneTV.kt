package eu.kanade.tachiyomi.animeextension.bn.roarzonetv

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
import okhttp3.OkHttpClient
import org.jsoup.Jsoup

@Source
abstract class RoarZoneTV :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor { chain ->
        val request = chain.request().newBuilder()
            .header("Referer", "$baseUrl/")
            .build()
        chain.proceed(request)
    }

    private suspend fun fetchChannels(): List<SAnime> = withContext(Dispatchers.IO) {
        val html = client.newCall(GET(baseUrl, headers)).execute().use { it.body.string() }
        val document = Jsoup.parse(html)

        document.select(".channel-card").map { element ->
            SAnime.create().apply {
                title = element.attr("data-title")
                url = element.attr("data-stream")
                thumbnail_url = element.select("img").attr("abs:src")
                genre = element.attr("data-tags")
                initialized = true
            }
        }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = AnimesPage(fetchChannels(), false)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = AnimesPage(emptyList(), false)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        var filtered = fetchChannels()

        if (query.isNotBlank()) {
            filtered = filtered.filter { it.title.contains(query, ignoreCase = true) }
        }

        filters.forEach { filter ->
            when (filter) {
                is CategoryFilter -> {
                    val selectedCategory = filter.toValue()
                    if (selectedCategory.isNotBlank()) {
                        filtered = filtered.filter { it.genre?.contains(selectedCategory, ignoreCase = true) == true }
                    }
                }

                else -> {}
            }
        }

        return AnimesPage(filtered, false)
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

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val playerUrl = "$baseUrl/player.php?stream=${hoster.hosterUrl}"
        val html = client.newCall(GET(playerUrl, headers)).execute().use { it.body.string() }

        // Extract m3u8 from the Plyr/Hls script
        val streamUrl = Regex("""hls\.loadSource\(['"](.*?)['"]\)""").find(html)?.groupValues?.get(1)
            ?: Regex("""source src=['"](.*?)['"]""").find(html)?.groupValues?.get(1)
            ?: throw Exception("Could not find stream URL")

        listOf(Video(videoUrl = streamUrl, videoTitle = "Live Stream"))
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
    )

    private class CategoryFilter :
        AnimeFilter.Select<String>(
            "Category",
            arrayOf("All", "Bangla", "Documentary", "English", "Hindi", "Indian Bangla", "Kids", "Music", "Sports"),
        ) {
        fun toValue() = when (state) {
            1 -> "bangla"
            2 -> "documentary"
            3 -> "english"
            4 -> "hindi"
            5 -> "inbangla"
            6 -> "kids"
            7 -> "music"
            8 -> "sports"
            else -> ""
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {}
}
