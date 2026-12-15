package eu.kanade.tachiyomi.animeextension.bn.livesports

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Source
abstract class LiveSports :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val doc = client.newCall(GET(baseUrl, headers)).execute().use { it.asJsoup() }
        val channelElements = doc.select("div.channel-item")
        val animeList = channelElements.map { element ->
            val dataChannel = element.attr("data-channel")
            val img = element.selectFirst("img")
            val imgSrc = img?.attr("src")
            val altText = img?.attr("alt")

            val title = if (!altText.isNullOrBlank()) {
                altText
            } else {
                // Extract from URL if alt is empty: .../Sports-1/index.m3u8 -> Sports-1
                dataChannel.substringBeforeLast("/").substringAfterLast("/")
            }

            SAnime.create().apply {
                this.url = dataChannel
                this.title = title
                this.thumbnail_url = if (imgSrc != null) fixUrl(imgSrc) else null
            }
        }

        return@withContext AnimesPage(animeList, false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = AnimesPage(emptyList(), false)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val all = getPopularAnime(1)
        if (query.isBlank()) return all
        val filtered = all.animes.filter { it.title.contains(query, ignoreCase = true) }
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
                status = SAnime.UNKNOWN
                description = "Live Sports Channel: ${anime.title}"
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

    private fun fixUrl(url: String): String = if (url.startsWith("http")) url else "$baseUrl${if (url.startsWith("/")) "" else "/"}$url"

    override fun getFilterList() = AnimeFilterList()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {}
}
