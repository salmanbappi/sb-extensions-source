package eu.kanade.tachiyomi.animeextension.bn.bdixlivetv

import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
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
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Source
abstract class BDIXLiveTV :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    override suspend fun getPopularAnime(page: Int): AnimesPage = getSearchAnime(page, "", getFilterList())

    override suspend fun getLatestUpdates(page: Int): AnimesPage = AnimesPage(emptyList(), false)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val mode = preferences.getString("preferred_mode", "website")

        return when (mode) {
            "m3u" -> getM3UChannels(query)
            "xtream" -> getXtreamChannels(query)
            else -> getWebsiteChannels(query, filters)
        }
    }

    private suspend fun getWebsiteChannels(query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val html = client.newCall(GET(baseUrl, headers)).execute().use { it.body.string() }

        val categoryFilter = filters.find { it is CategoryFilter } as? CategoryFilter
        val selectedCategory = categoryFilter?.let { it.values[it.state] } ?: "ALL"

        val animeList = mutableListOf<SAnime>()
        val channelRegex = Regex("""\{name:\s*"(.*?)",\s*url:\s*'(.*?)',\s*logo:\s*"(.*?)"\}""")
        val categoryBlocks = Regex("""(\w+):\s*\[([\s\S]*?)\]""").findAll(html)

        categoryBlocks.forEach { block ->
            val categoryName = block.groups[1]?.value ?: ""
            val blockContent = block.groups[2]?.value ?: ""

            if (selectedCategory == "ALL" || selectedCategory.equals(categoryName, ignoreCase = true)) {
                channelRegex.findAll(blockContent).forEach { match ->
                    val name = match.groups[1]?.value ?: ""
                    val url = match.groups[2]?.value ?: ""
                    val logo = match.groups[3]?.value ?: ""

                    if (name.isNotBlank() && name.contains(query, ignoreCase = true)) {
                        animeList.add(
                            SAnime.create().apply {
                                this.title = name
                                this.url = url
                                this.thumbnail_url = fixUrl(logo)
                                this.genre = categoryName
                                this.initialized = true
                            },
                        )
                    }
                }
            }
        }
        return@withContext AnimesPage(animeList, false)
    }

    private suspend fun getM3UChannels(query: String): AnimesPage = withContext(Dispatchers.IO) {
        val m3uUrl = preferences.getString("m3u_url", "http://172.16.29.34/playlist.m3u") ?: ""
        if (m3uUrl.isBlank()) return@withContext AnimesPage(emptyList(), false)

        val content = client.newCall(GET(m3uUrl, headers)).execute().use { it.body.string() }

        val animeList = mutableListOf<SAnime>()
        val lines = content.lines()

        var currentName = ""
        var currentLogo = ""

        for (line in lines) {
            if (line.startsWith("#EXTINF")) {
                currentName = line.substringAfterLast(",").trim()
                currentLogo = line.substringAfter("tvg-logo=\"", "").substringBefore("\"", "")
            } else if (line.startsWith("http")) {
                if (currentName.contains(query, ignoreCase = true)) {
                    animeList.add(
                        SAnime.create().apply {
                            title = currentName
                            url = line.trim()
                            thumbnail_url = currentLogo.ifBlank { null }
                            initialized = true
                        },
                    )
                }
            }
        }
        return@withContext AnimesPage(animeList, false)
    }

    private suspend fun getXtreamChannels(query: String): AnimesPage = withContext(Dispatchers.IO) {
        val xtreamApiUrl = preferences.getString("xtream_url", "http://172.16.29.34") ?: ""
        val xtreamUsername = preferences.getString("xtream_username", "") ?: ""
        val xtreamPassword = preferences.getString("xtream_password", "") ?: ""

        if (xtreamApiUrl.isBlank() || xtreamUsername.isBlank() || xtreamPassword.isBlank()) {
            return@withContext AnimesPage(emptyList(), false)
        }

        val baseUrl = xtreamApiUrl.trimEnd('/')
        val xtreamUrl = "$baseUrl/player_api.php?username=$xtreamUsername&password=$xtreamPassword&action=get_live_streams"
        val json = client.newCall(GET(xtreamUrl, headers)).execute().use { it.body.string() }

        val nameRegex = Regex(""""name":"(.*?)"""")
        val idRegex = Regex(""""stream_id":(\d+)""")
        val iconRegex = Regex(""""stream_icon":"(.*?)"""")

        val names = nameRegex.findAll(json).toList()
        val ids = idRegex.findAll(json).toList()
        val icons = iconRegex.findAll(json).toList()

        val animeList = mutableListOf<SAnime>()
        for (i in names.indices) {
            val name = names[i].groups[1]?.value ?: ""
            val id = ids.getOrNull(i)?.groups[1]?.value ?: ""
            val icon = icons.getOrNull(i)?.groups[1]?.value?.replace("""\/""", "/") ?: ""

            if (name.contains(query, ignoreCase = true)) {
                animeList.add(
                    SAnime.create().apply {
                        title = name
                        url = "$baseUrl/live/$xtreamUsername/$xtreamPassword/$id.ts"
                        thumbnail_url = icon.ifBlank { null }
                        initialized = true
                    },
                )
            }
        }
        return@withContext AnimesPage(animeList, false)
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

    private fun fixUrl(url: String): String = if (url.startsWith("http")) url else "$baseUrl${if (url.startsWith("/")) "" else "/"}$url"

    override fun getFilterList() = AnimeFilterList(CategoryFilter())

    private class CategoryFilter :
        AnimeFilter.Select<String>(
            "Category (Website Only)",
            arrayOf("ALL", "SPORTS", "BANGLA", "HINDI", "NEWS", "MUSIC", "KIDS", "ENGLISH"),
        )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val modePref = ListPreference(screen.context).apply {
            key = "preferred_mode"
            title = "Streaming Source"
            entries = arrayOf("Website (172.16.29.28)", "M3U Playlist", "Xtream Codes API")
            entryValues = arrayOf("website", "m3u", "xtream")
            setDefaultValue("website")
            summary = "%s"
        }
        screen.addPreference(modePref)

        val m3uUrlPref = EditTextPreference(screen.context).apply {
            key = "m3u_url"
            title = "M3U Playlist URL"
            setDefaultValue("http://172.16.29.34/playlist.m3u")
            summary = "Enter the full URL to your .m3u file"
        }
        screen.addPreference(m3uUrlPref)

        val xtreamUrlPref = EditTextPreference(screen.context).apply {
            key = "xtream_url"
            title = "Xtream API URL"
            setDefaultValue("http://172.16.29.34")
            summary = "Enter the base URL for Xtream API"
        }
        screen.addPreference(xtreamUrlPref)

        val xtreamUsernamePref = EditTextPreference(screen.context).apply {
            key = "xtream_username"
            title = "Xtream Username"
            setDefaultValue("")
            summary = "Enter the username"
        }
        screen.addPreference(xtreamUsernamePref)

        val xtreamPasswordPref = EditTextPreference(screen.context).apply {
            key = "xtream_password"
            title = "Xtream Password"
            setDefaultValue("")
            summary = "Enter the password"
        }
        screen.addPreference(xtreamPasswordPref)
    }
}
